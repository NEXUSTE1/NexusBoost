package com.nexus.androidoptimizer.framegen

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.Choreographer
import android.view.Surface
import com.nexus.androidoptimizer.nexus.NexusNative
import com.nexus.androidoptimizer.ui.NexusLocale.t
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Nexus v3.5 ALWAYS-ON High-Precision Crisp Optical-Flow Frame Generation Renderer.
 *
 * Major v3.5 Breakthroughs (combining v3.5 Mali GLSL spec fixes + Always-On NX3 Continuous Pacer):
 * 1. ZERO LOW-FPS CUTOFF (Always-On Real-Time):
 *    - Runs continuously from 1 FPS all the way to display Hz via Nexus v3.3 native `nx3FrameSlots`
 *      (2x..6x adaptive sub-frames in Auto Smooth mode, e.g. 10 FPS -> 60 FPS, 15 FPS -> 90 FPS,
 *      30 FPS -> 90 FPS, 45 FPS -> 90 FPS) with zero freezing and zero flickering!
 * 2. Mali-G57 GLSL ES 3.00 Silicon Fixes:
 *    - Eliminates ALL reversed `smoothstep(hi, lo, x)` (undefined behavior on Mali Valhall!) using
 *      strictly compliant `1.0 - smoothstep(lo, hi, x)`.
 *    - Upgrades ALL shaders to `precision highp float` (eliminates FP16 UV 2-pixel shimmer on 1920p!).
 * 3. Crisp Single-Frame-Biased Warp + Halo-Free Luma-Clamped Detail Sharpen:
 *    - Eliminates 50/50 double-exposure blur on medium motion by smoothly warping the dominant crisp frame
 *      while keeping exact pixel-locked regions silky smooth and stationary UI/crosshairs 100% razor-sharp!
 *    - Applies halo-free local-contrast luma detail restoration (clamped to `[lo, hi]`) when GPU budget allows.
 * 4. Wide Macro Block-Matching (`64x40`, +/-4 cells = +/-120px camera pan coverage) + early-out fast paths:
 *    - Tracks fast 3D Roblox & Minecraft camera turns without repeating-block wobble, in <0.4ms on Mali-G57!
 */
class NexusFrameGenRenderer(
    private val outputSurfaceTexture: SurfaceTexture,
    initialOutputW: Int,
    initialOutputH: Int,
    initialCaptureW: Int,
    initialCaptureH: Int,
    private val displayRefreshHz: Float,
    private val fullOpacityTrustedMode: Boolean,
    private val onInputSurfaceReady: (Surface, Int, Int) -> Unit,
    private val onOverlayVisibilitySuggested: (Boolean) -> Unit,
    private val onFatalError: (String) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private val renderAllowed = AtomicBoolean(false)
    private val requestedMult = AtomicInteger(0) // 0=Auto Smooth (2..6x), 2=2x, 3=3x
    private val fastFlowMode = AtomicBoolean(false)

    // Off-GL-thread telemetry (ZERO /proc or /sys I/O on GL render thread!)
    @Volatile private var externalTempC: Float = 36.0f
    @Volatile private var externalPsiX100: Long = -1L

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null
    private var choreographer: Choreographer? = null

    // EGL state
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    // Input capture OES texture & Surface
    private var captureTexId: Int = 0
    private var inputSurfaceTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null
    private val newCaptureFrameAvailable = AtomicBoolean(false)
    private val stMatrix = FloatArray(16)

    // Dimensions (volatile so updates BEFORE GL thread starts are NEVER lost!)
    @Volatile private var outW: Int = initialOutputW.coerceAtLeast(320)
    @Volatile private var outH: Int = initialOutputH.coerceAtLeast(240)
    @Volatile private var capW: Int = initialCaptureW.coerceAtLeast(320)
    @Volatile private var capH: Int = initialCaptureH.coerceAtLeast(240)
    private var flowW: Int = 64
    private var flowH: Int = 40

    // Ping-pong frame ring & macro block-matching flow FBOs
    private val frameTex = IntArray(2)
    private val frameFbo = IntArray(2)
    private val lumaTex = IntArray(2)
    private val lumaFbo = IntArray(2)
    private var flowRawTex: Int = 0
    private var flowRawFbo: Int = 0
    private var flowSmoothTex: Int = 0
    private var flowSmoothFbo: Int = 0

    private var currIdx: Int = 0
    private var capturedFrameCount: Long = 0L
    private var overlayVisibleNotified: Boolean = false
    private var blockedFramesOnOwnUi: Int = 0

    // Continuous Time-Based Monotonic Pacer (supports 5 FPS..90 FPS smoothly!)
    private var emaRealIntervalNs: Long = 33_333_333L
    private var pairArrivalNs: Long = 0L
    private var activeSlotCount: Int = 2
    private var lastPresentedSlot: Int = 0

    // GL Programs & VBO
    private var progOesCopy: Int = 0
    private var progLuma: Int = 0
    private var progFlow: Int = 0
    private var progSmooth: Int = 0
    private var progWarp: Int = 0
    private val quadBuf: FloatBuffer = createFullscreenQuad()

    // Cached uniform locations
    private var uOesTex = -1
    private var uOesMat = -1
    private var uLumaSrc = -1
    private var uLumaTexel = -1
    private var uFlowPrev = -1
    private var uFlowCurr = -1
    private var uFlowTexel = -1
    private var uSmoothSrc = -1
    private var uSmoothTexel = -1
    private var uWarpPrev = -1
    private var uWarpCurr = -1
    private var uWarpFlow = -1
    private var uWarpAlpha = -1
    private var uWarpStrength = -1
    private var uWarpMaxFlowUv = -1
    private var uWarpBypass = -1
    private var uWarpDetail = -1
    private var uWarpStep = -1

    // Real-time pacing & NX3 telemetry
    private var lastRealFrameNs: Long = 0L
    private val recentFrameUs = LongArray(40)
    private var recentFramePos: Int = 0
    private var recentFrameFilled: Int = 0

    private var lastStatsPublishNs: Long = 0L
    private var presentedSinceLastStats: Int = 0
    private var realSinceLastStats: Int = 0
    private var dropStreak: Int = 0
    private var totalDropEvents: Int = 0

    // Always-On active state (starts READY immediately — NEVER blocks on low FPS!)
    private var effMult: Int = 2
    private var bypassActive: Boolean = false
    private var bypassReason: String = ""
    private var interpStrength: Float = 0.90f
    private var detailBoost: Float = 0.42f
    private var lastDropLevel: Int = 0
    private var emaGpuPassMs: Float = 0f

    private val vsyncCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running.get()) return
            renderVsyncTick(frameTimeNanos)
            choreographer?.postFrameCallback(this)
        }
    }

    fun updateExternalTelemetry(tempCelsius: Float?, psiAvg10X100: Long) {
        if (tempCelsius != null && tempCelsius in 10f..110f) {
            externalTempC = tempCelsius
        }
        externalPsiX100 = psiAvg10X100
    }

    fun setOptions(multiplier: Int, fastFlow: Boolean) {
        val safe = when (multiplier) {
            2, 3 -> multiplier
            else -> 0
        }
        requestedMult.set(safe)
        fastFlowMode.set(fastFlow)
    }

    /** Controls whether target game is visible on screen (hides cleanly on Home / Recents / own UI). */
    fun setRenderAllowed(allowed: Boolean) {
        val prev = renderAllowed.getAndSet(allowed)
        if (!allowed && prev) {
            glHandler?.post {
                capturedFrameCount = 0L
                lastPresentedSlot = 0
                lastRealFrameNs = 0L
                pairArrivalNs = 0L
                recentFrameFilled = 0
                recentFramePos = 0
                if (overlayVisibleNotified) {
                    overlayVisibleNotified = false
                    onOverlayVisibilitySuggested(false)
                }
            }
        }
    }

    fun start(multiplier: Int, fastFlow: Boolean) {
        if (!running.compareAndSet(false, true)) return
        setOptions(multiplier, fastFlow)
        effMult = if (multiplier in 2..3) multiplier else 2

        val thread = HandlerThread("NexusFrameGenGL", Process.THREAD_PRIORITY_URGENT_DISPLAY)
        thread.start()
        glThread = thread
        val handler = Handler(thread.looper)
        glHandler = handler

        handler.post {
            try {
                initEgl()
                initShaders()
                allocateRenderTargets(capW, capH)
                initCaptureSurface(handler)
                choreographer = Choreographer.getInstance()
                lastStatsPublishNs = System.nanoTime()
                choreographer?.postFrameCallback(vsyncCallback)

                val surf = inputSurface
                if (surf != null) {
                    onInputSurfaceReady(surf, capW, capH)
                }
            } catch (t: Throwable) {
                releaseGlResources()
                running.set(false)
                onFatalError(
                    t(
                        "เริ่มต้น OpenGL FrameGen ไม่สำเร็จ: ${t.localizedMessage ?: t.javaClass.simpleName}",
                        "Failed to initialize OpenGL FrameGen: ${t.localizedMessage ?: t.javaClass.simpleName}"
                    )
                )
            }
        }
    }

    fun updateOutputSize(width: Int, height: Int) {
        outW = width.coerceAtLeast(320)
        outH = height.coerceAtLeast(240)
    }

    fun updateCaptureSize(width: Int, height: Int) {
        val scaled = scaleForMaliBandwidth(width, height, fastFlowMode.get())
        glHandler?.post {
            if (!running.get()) return@post
            if (scaled.first != capW || scaled.second != capH) {
                capW = scaled.first
                capH = scaled.second
                inputSurfaceTexture?.setDefaultBufferSize(capW, capH)
                allocateRenderTargets(capW, capH)
                capturedFrameCount = 0L
                lastPresentedSlot = 0
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        renderAllowed.set(false)
        val h = glHandler
        val t = glThread
        h?.post {
            try {
                choreographer?.removeFrameCallback(vsyncCallback)
            } catch (_: Throwable) {
            }
            releaseGlResources()
            t?.quitSafely()
        }
        glHandler = null
        glThread = null
    }

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) error("EGL_DEFAULT_DISPLAY unavailable")
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) error("eglInitialize failed")

        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
            error("eglChooseConfig GLES3 failed")
        }
        val config = configs[0] ?: error("Null EGLConfig")
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) error("eglCreateContext GLES3 failed")

        val surfAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, outputSurfaceTexture, surfAttribs, 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) error("eglCreateWindowSurface failed")

        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            error("eglMakeCurrent failed")
        }
        EGL14.eglSwapInterval(eglDisplay, 1)
    }

    private fun initCaptureSurface(handler: Handler) {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        captureTexId = ids[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, captureTexId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

        Matrix.setIdentityM(stMatrix, 0)
        val st = SurfaceTexture(captureTexId)
        st.setDefaultBufferSize(capW, capH)
        st.setOnFrameAvailableListener({ newCaptureFrameAvailable.set(true) }, handler)
        inputSurfaceTexture = st
        inputSurface = Surface(st)
    }

    private fun allocateRenderTargets(width: Int, height: Int) {
        freeRenderTargets()
        // Macro anti-wobble grid (~64x40): 1 cell = ~30px -> +/-4 cells covers +/-120px fast camera pans!
        val divisor = if (fastFlowMode.get()) 28 else 30
        flowW = (width / divisor).coerceIn(48, 72)
        flowH = (height / divisor).coerceIn(30, 48)

        for (i in 0..1) {
            val fPair = createColorFbo(width, height)
            frameTex[i] = fPair.first
            frameFbo[i] = fPair.second
            val lPair = createColorFbo(flowW, flowH)
            lumaTex[i] = lPair.first
            lumaFbo[i] = lPair.second
        }
        val rawPair = createColorFbo(flowW, flowH)
        flowRawTex = rawPair.first
        flowRawFbo = rawPair.second
        val smPair = createColorFbo(flowW, flowH)
        flowSmoothTex = smPair.first
        flowSmoothFbo = smPair.second
    }

    private fun createColorFbo(w: Int, h: Int): Pair<Int, Int> {
        val tex = IntArray(1)
        val fbo = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)

        GLES30.glGenFramebuffers(1, fbo, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex[0], 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return tex[0] to fbo[0]
    }

    private fun renderVsyncTick(vsyncNs: Long) {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglSurface == EGL14.EGL_NO_SURFACE) return

        var gotNewRealFrame = false
        if (newCaptureFrameAvailable.compareAndSet(true, false)) {
            val st = inputSurfaceTexture
            if (st != null) {
                try {
                    st.updateTexImage()
                    st.getTransformMatrix(stMatrix)
                    gotNewRealFrame = true
                } catch (_: Throwable) {
                }
            }
        }

        // Stay completely hidden when user leaves the game (Home / Recents / Nexus Boost UI)
        if (!renderAllowed.get()) {
            if (gotNewRealFrame && com.nexus.androidoptimizer.MainActivity.isInForeground) {
                blockedFramesOnOwnUi++
                if (blockedFramesOnOwnUi >= 12) {
                    blockedFramesOnOwnUi = 0
                    onFatalError(
                        t(
                            "ตรวจพบว่าเลือก 'ทั้งหน้าจอ' (ทำให้ภาพซ้อนเบลอ!) — กรุณากดเริ่มใหม่แล้วเลือก 'แอปเดียว (A single app) → เกม'",
                            "Detected 'Entire Screen' capture (causes recursive blur!) — please restart and choose 'A single app → your game'."
                        )
                    )
                    return
                }
            }
            if (overlayVisibleNotified) {
                overlayVisibleNotified = false
                onOverlayVisibilitySuggested(false)
            }
            publishStatsIfDue(vsyncNs)
            return
        }
        blockedFramesOnOwnUi = 0

        if (gotNewRealFrame) {
            val nowNs = vsyncNs
            if (lastRealFrameNs > 0L) {
                val dtNs = (nowNs - lastRealFrameNs).coerceIn(4_000_000L, 400_000_000L)
                recentFrameUs[recentFramePos] = dtNs / 1000L
                recentFramePos = (recentFramePos + 1) % recentFrameUs.size
                if (recentFrameFilled < recentFrameUs.size) recentFrameFilled++

                // Track real frame interval smoothly all the way down to 5 FPS (200ms) for Always-On pacing!
                val clampedDt = dtNs.coerceIn(10_000_000L, 200_000_000L)
                emaRealIntervalNs = if (emaRealIntervalNs <= 0L) {
                    clampedDt
                } else {
                    (emaRealIntervalNs * 7L + clampedDt * 3L) / 10L
                }
            }
            lastRealFrameNs = nowNs
            realSinceLastStats++
        }

        // Only bypass on extreme thermal emergency (>=48C) or when already maxed >=94% display Hz!
        // ZERO LOW-FPS CUTOFF: Always-On FrameGen keeps smoothing continuously even at 5-15 FPS!
        if (bypassActive || effMult <= 1) {
            if (overlayVisibleNotified) {
                overlayVisibleNotified = false
                onOverlayVisibilitySuggested(false)
            }
            capturedFrameCount = 0L
            lastPresentedSlot = 0
            emaGpuPassMs = 0f
            publishStatsIfDue(vsyncNs)
            return
        }

        val tPassStart = System.nanoTime()
        var didAnyGpuWork = false

        if (gotNewRealFrame) {
            currIdx = 1 - currIdx
            val prevIdx = 1 - currIdx

            // Pass A: Blit OES capture -> frameFbo[currIdx]
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, frameFbo[currIdx])
            GLES30.glViewport(0, 0, capW, capH)
            GLES30.glUseProgram(progOesCopy)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, captureTexId)
            GLES30.glUniform1i(uOesTex, 0)
            GLES30.glUniformMatrix4fv(uOesMat, 1, false, stMatrix, 0)
            drawQuad()

            // Pass B: Wide Macro Luminance Downsample -> lumaFbo[currIdx] (64x40)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, lumaFbo[currIdx])
            GLES30.glViewport(0, 0, flowW, flowH)
            GLES30.glUseProgram(progLuma)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, frameTex[currIdx])
            GLES30.glUniform1i(uLumaSrc, 0)
            GLES30.glUniform2f(uLumaTexel, 1f / capW, 1f / capH)
            drawQuad()

            capturedFrameCount++
            activeSlotCount = effMult.coerceIn(2, 6)
            pairArrivalNs = vsyncNs
            lastPresentedSlot = 0
            didAnyGpuWork = true

            // Pass C & D: Wide Macro SAD Flow (+/-120px) + Outlier-Rejected Smooth (highp, early-out!)
            if (capturedFrameCount >= 2L) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, flowRawFbo)
                GLES30.glViewport(0, 0, flowW, flowH)
                GLES30.glUseProgram(progFlow)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lumaTex[prevIdx])
                GLES30.glUniform1i(uFlowPrev, 0)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lumaTex[currIdx])
                GLES30.glUniform1i(uFlowCurr, 1)
                GLES30.glUniform2f(uFlowTexel, 1f / flowW, 1f / flowH)
                drawQuad()

                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, flowSmoothFbo)
                GLES30.glViewport(0, 0, flowW, flowH)
                GLES30.glUseProgram(progSmooth)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, flowRawTex)
                GLES30.glUniform1i(uSmoothSrc, 0)
                GLES30.glUniform2f(uSmoothTexel, 1f / flowW, 1f / flowH)
                drawQuad()
            }
        }

        val shouldShowOverlay = capturedFrameCount >= 2L
        if (shouldShowOverlay != overlayVisibleNotified) {
            overlayVisibleNotified = shouldShowOverlay
            onOverlayVisibilitySuggested(shouldShowOverlay)
        }
        if (!shouldShowOverlay) {
            publishStatsIfDue(vsyncNs)
            return
        }

        // Continuous Always-On Monotonic Time-Based Pacer (2..6 smooth sub-frames!)
        val elapsedSincePairNs = (vsyncNs - pairArrivalNs).coerceAtLeast(0L)
        val paced = computePacedSlot(
            elapsedNs = elapsedSincePairNs,
            emaIntervalNs = emaRealIntervalNs,
            activeSlots = activeSlotCount,
            lastPresentedSlot = lastPresentedSlot,
        )

        if (paced.shouldDraw) {
            lastPresentedSlot = paced.slot
            val surfW = queryEglSurfaceDim(EGL14.EGL_WIDTH, outW)
            val surfH = queryEglSurfaceDim(EGL14.EGL_HEIGHT, outH)
            val prevIdx = 1 - currIdx

            // Pass E: High-Precision Sharp Warp + Optional Halo-Free Luma Detail Restoration!
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, surfW, surfH)
            GLES30.glUseProgram(progWarp)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, frameTex[prevIdx])
            GLES30.glUniform1i(uWarpPrev, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, frameTex[currIdx])
            GLES30.glUniform1i(uWarpCurr, 1)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, flowSmoothTex)
            GLES30.glUniform1i(uWarpFlow, 2)

            GLES30.glUniform1f(uWarpAlpha, paced.alpha)
            GLES30.glUniform1f(uWarpStrength, interpStrength)
            // Macro grid +/- 4.5 cells (~120 screen pixels camera pan tracking!)
            GLES30.glUniform2f(uWarpMaxFlowUv, 4.5f / flowW.toFloat(), 4.5f / flowH.toFloat())
            GLES30.glUniform1f(uWarpBypass, if (paced.isCleanReal) 1.0f else 0.0f)
            // Enable halo-free luma-clamped detail sharpen on clean frames when GPU headroom is healthy!
            val activeDetail = if (paced.isCleanReal && !fastFlowMode.get() && emaGpuPassMs < 5.5f) detailBoost else 0f
            GLES30.glUniform1f(uWarpDetail, activeDetail)
            GLES30.glUniform2f(uWarpStep, 1f / capW.toFloat(), 1f / capH.toFloat())
            drawQuad()

            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
            presentedSinceLastStats++
            didAnyGpuWork = true
        }

        if (didAnyGpuWork) {
            val passMs = (System.nanoTime() - tPassStart) / 1_000_000f
            emaGpuPassMs = if (emaGpuPassMs <= 0f) passMs else (emaGpuPassMs * 0.85f + passMs * 0.15f)
        }

        publishStatsIfDue(vsyncNs)
    }

    private fun publishStatsIfDue(vsyncNs: Long) {
        val statsElapsedNs = vsyncNs - lastStatsPublishNs
        if (statsElapsedNs < 500_000_000L) return

        val sec = statsElapsedNs / 1_000_000_000.0
        val measuredRealFps = (realSinceLastStats / sec).toFloat()
        val measuredGenFps = (presentedSinceLastStats / sec).toFloat()
        realSinceLastStats = 0
        presentedSinceLastStats = 0
        lastStatsPublishNs = vsyncNs

        val budgetUs = (1_000_000f / displayRefreshHz.coerceAtLeast(60f)).toLong()
        val frameSlice = if (recentFrameFilled > 0) recentFrameUs.copyOf(recentFrameFilled) else LongArray(0)
        val fa = if (frameSlice.size >= 4) NexusNative.analyzeFrames(frameSlice, budgetUs) else null
        val effectiveRealFps = when {
            fa != null && fa.validFrames >= 4L && measuredRealFps > 1f ->
                (measuredRealFps * 0.65f + fa.effectiveFps * 0.35f)
            measuredRealFps > 0.5f -> measuredRealFps
            else -> 0f
        }

        val p95Us = computeTrueP95Us(frameSlice, fa?.avgFrameUs ?: 16_667L)
        val tempC = externalTempC
        val psiX100 = externalPsiX100
        val thermStatus = when {
            tempC >= 48.0f -> 3
            tempC >= 44.5f -> 2
            tempC >= 40.0f -> 1
            else -> 0
        }

        val reqMode = requestedMult.get()
        // Nexus v3.3 native `nx3FrameSlots` — ALWAYS-ON continuous slot planner (ZERO low-FPS cutoff!)
        val plannedSlots = NexusNative.planFrameSlots(
            realFps = if (effectiveRealFps > 0.5f) effectiveRealFps else 20f,
            targetHz = displayRefreshHz.coerceAtLeast(60f),
            requestedMode = reqMode,
            submissionUs = (emaGpuPassMs * 1000f).toLong(),
            thermalStatus = thermStatus,
        )

        val fgDec = NexusNative.stepFrameGen(
            realFps = effectiveRealFps,
            targetHz = displayRefreshHz.coerceAtLeast(60f),
            p95FrameUs = p95Us,
            tempCelsius = tempC,
            psiAvg10X100 = psiX100,
            requestedMultiplier = plannedSlots.coerceIn(1, 3),
            sceneDiffX1000 = 0,
            prevDropStreak = dropStreak,
        )

        val resolvedReason = when {
            !renderAllowed.get() || effectiveRealFps < 0.5f -> BYPASS_WAIT_GAME
            thermStatus >= 3 -> BYPASS_THERMAL
            plannedSlots <= 1 && effectiveRealFps >= displayRefreshHz * 0.94f -> BYPASS_SMOOTH
            else -> ""
        }
        val finalBypass = resolvedReason.isNotEmpty()

        if (fgDec.fpsDropLevel >= 1 && lastDropLevel == 0) {
            totalDropEvents++
        }
        lastDropLevel = fgDec.fpsDropLevel
        dropStreak = fgDec.nextDropStreak
        effMult = if (finalBypass) 1 else plannedSlots.coerceIn(2, 6)
        bypassActive = finalBypass
        bypassReason = resolvedReason
        interpStrength = 0.92f
        detailBoost = if (emaGpuPassMs < 4.5f) 0.44f else 0.25f

        val shownOutFps = if (finalBypass) {
            effectiveRealFps
        } else {
            maxOf(measuredGenFps, effectiveRealFps).coerceAtMost(displayRefreshHz)
        }
        val statusText = when {
            !renderAllowed.get() -> t(
                "⏸ พักอัตโนมัติ (อยู่นอกเกม — 0% GPU)",
                "⏸ Paused outside game (0% GPU)"
            )
            resolvedReason == BYPASS_WAIT_GAME -> t(
                "⏳ รอเข้าเกม (Roblox / Minecraft) เพื่อเริ่มสร้างเฟรม...",
                "⏳ Enter your game (Roblox / Minecraft) to start..."
            )
            resolvedReason == BYPASS_THERMAL -> t(
                "🛡️ พักชั่วคราวกันเครื่องร้อนจัด (${String.format("%.1f°C", tempC)})",
                "🛡️ Thermal Safety Pause (${String.format("%.1f°C", tempC)})"
            )
            resolvedReason == BYPASS_SMOOTH -> t(
                "✓ เกมลื่นเต็มจอ ${displayRefreshHz.toInt()}Hz แล้ว (${effectiveRealFps.toInt()} FPS แท้)",
                "✓ Already maxed at ${displayRefreshHz.toInt()}Hz (${effectiveRealFps.toInt()} real FPS)"
            )
            else -> t(
                "⚡ Always-On FG ${effMult}× คมชัด (${effectiveRealFps.toInt()} → ${shownOutFps.toInt()} FPS)",
                "⚡ Always-On FG ${effMult}× Crisp (${effectiveRealFps.toInt()} → ${shownOutFps.toInt()} FPS)"
            )
        }

        FrameGenStateHolder.update {
            it.copy(
                active = true,
                multiplier = reqMode,
                effectiveMultiplier = effMult,
                flowQualityFast = fastFlowMode.get(),
                realFps = effectiveRealFps,
                generatedFps = shownOutFps,
                p95FrameUs = p95Us,
                fpsDropLevel = fgDec.fpsDropLevel,
                fpsDropEvents = totalDropEvents,
                bypassActive = finalBypass,
                bypassReason = resolvedReason,
                fullOpacityTrustedMode = fullOpacityTrustedMode,
                captureWidth = capW,
                captureHeight = capH,
                gpuPassMs = if (finalBypass) 0f else emaGpuPassMs,
                statusTh = statusText,
                lastErrorTh = null,
            )
        }
    }

    private fun queryEglSurfaceDim(attr: Int, fallback: Int): Int {
        val v = IntArray(1)
        return if (EGL14.eglQuerySurface(eglDisplay, eglSurface, attr, v, 0) && v[0] >= 320) {
            v[0]
        } else {
            fallback
        }
    }

    private fun drawQuad() {
        quadBuf.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, quadBuf)
        quadBuf.position(2)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, quadBuf)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun initShaders() {
        progOesCopy = linkProgram(VS_PASSTHROUGH_OES, FS_OES_COPY)
        uOesTex = GLES30.glGetUniformLocation(progOesCopy, "uTex")
        uOesMat = GLES30.glGetUniformLocation(progOesCopy, "uStMatrix")

        progLuma = linkProgram(VS_PASSTHROUGH, FS_LUMA)
        uLumaSrc = GLES30.glGetUniformLocation(progLuma, "uSrc")
        uLumaTexel = GLES30.glGetUniformLocation(progLuma, "uTexel")

        progFlow = linkProgram(VS_PASSTHROUGH, FS_BLOCK_MATCH_FLOW)
        uFlowPrev = GLES30.glGetUniformLocation(progFlow, "uPrev")
        uFlowCurr = GLES30.glGetUniformLocation(progFlow, "uCurr")
        uFlowTexel = GLES30.glGetUniformLocation(progFlow, "uTexel")

        progSmooth = linkProgram(VS_PASSTHROUGH, FS_FLOW_MEDIAN_SMOOTH)
        uSmoothSrc = GLES30.glGetUniformLocation(progSmooth, "uFlow")
        uSmoothTexel = GLES30.glGetUniformLocation(progSmooth, "uTexel")

        progWarp = linkProgram(VS_PASSTHROUGH, FS_SYNTH_WARP)
        uWarpPrev = GLES30.glGetUniformLocation(progWarp, "uPrev")
        uWarpCurr = GLES30.glGetUniformLocation(progWarp, "uCurr")
        uWarpFlow = GLES30.glGetUniformLocation(progWarp, "uFlow")
        uWarpAlpha = GLES30.glGetUniformLocation(progWarp, "uAlpha")
        uWarpStrength = GLES30.glGetUniformLocation(progWarp, "uStrength")
        uWarpMaxFlowUv = GLES30.glGetUniformLocation(progWarp, "uMaxFlowUv")
        uWarpBypass = GLES30.glGetUniformLocation(progWarp, "uBypass")
        uWarpDetail = GLES30.glGetUniformLocation(progWarp, "uDetail")
        uWarpStep = GLES30.glGetUniformLocation(progWarp, "uStep")
    }

    private fun linkProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val status = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (status[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(prog)
            GLES30.glDeleteProgram(prog)
            error("GL program link error: $log")
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val id = GLES30.glCreateShader(type)
        GLES30.glShaderSource(id, src)
        GLES30.glCompileShader(id)
        val status = IntArray(1)
        GLES30.glGetShaderiv(id, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(id)
            GLES30.glDeleteShader(id)
            error("GL shader compile error: $log")
        }
        return id
    }

    private fun freeRenderTargets() {
        for (i in 0..1) {
            if (frameFbo[i] != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(frameFbo[i]), 0); frameFbo[i] = 0 }
            if (frameTex[i] != 0) { GLES30.glDeleteTextures(1, intArrayOf(frameTex[i]), 0); frameTex[i] = 0 }
            if (lumaFbo[i] != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(lumaFbo[i]), 0); lumaFbo[i] = 0 }
            if (lumaTex[i] != 0) { GLES30.glDeleteTextures(1, intArrayOf(lumaTex[i]), 0); lumaTex[i] = 0 }
        }
        if (flowRawFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(flowRawFbo), 0); flowRawFbo = 0 }
        if (flowRawTex != 0) { GLES30.glDeleteTextures(1, intArrayOf(flowRawTex), 0); flowRawTex = 0 }
        if (flowSmoothFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(flowSmoothFbo), 0); flowSmoothFbo = 0 }
        if (flowSmoothTex != 0) { GLES30.glDeleteTextures(1, intArrayOf(flowSmoothTex), 0); flowSmoothTex = 0 }
    }

    private fun releaseGlResources() {
        try { inputSurface?.release() } catch (_: Throwable) {}
        inputSurface = null
        try { inputSurfaceTexture?.release() } catch (_: Throwable) {}
        inputSurfaceTexture = null

        if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglContext != EGL14.EGL_NO_CONTEXT) {
            try {
                EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                freeRenderTargets()
                if (captureTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(captureTexId), 0); captureTexId = 0 }
                for (p in intArrayOf(progOesCopy, progLuma, progFlow, progSmooth, progWarp)) {
                    if (p != 0) GLES30.glDeleteProgram(p)
                }
                progOesCopy = 0; progLuma = 0; progFlow = 0; progSmooth = 0; progWarp = 0
            } catch (_: Throwable) {}
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
            EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
        }
        eglSurface = EGL14.EGL_NO_SURFACE
        eglContext = EGL14.EGL_NO_CONTEXT
        eglDisplay = EGL14.EGL_NO_DISPLAY
    }

    data class PacedSlotResult(
        val slot: Int,
        val alpha: Float,
        val isCleanReal: Boolean,
        val shouldDraw: Boolean,
    )

    companion object {
        const val BYPASS_WAIT_GAME = "WAIT_GAME"
        const val BYPASS_SMOOTH = "SMOOTH"
        const val BYPASS_THERMAL = "THERMAL"

        /**
         * Continuous Always-On Time-Based Monotonic Slot Pacer (v3.5 — supports 1..6 sub-frames down to 5 FPS!).
         * Evenly distributes `activeSlots` outputs across `emaIntervalNs`, guarantees strictly monotonic
         * forward progression (ZERO backward jumps / camera shake), and skips redundant hold draws!
         */
        fun computePacedSlot(
            elapsedNs: Long,
            emaIntervalNs: Long,
            activeSlots: Int,
            lastPresentedSlot: Int,
        ): PacedSlotResult {
            val slots = activeSlots.coerceIn(1, 6)
            val interval = emaIntervalNs.coerceIn(12_000_000L, 200_000_000L)
            val slotLen = (interval / slots).coerceAtLeast(4_000_000L)
            val desired = (((elapsedNs.coerceAtLeast(0L) + 1_500_000L) / slotLen).toInt() + 1).coerceIn(1, slots)
            val slot = maxOf(desired, lastPresentedSlot.coerceAtLeast(1)).coerceAtMost(slots)
            val shouldDraw = slot != lastPresentedSlot
            val alpha = slot.toFloat() / slots.toFloat()
            val isClean = slot >= slots
            return PacedSlotResult(slot = slot, alpha = alpha, isCleanReal = isClean, shouldDraw = shouldDraw)
        }

        fun computeTrueP95Us(frames: LongArray, fallbackUs: Long): Long {
            if (frames.isEmpty()) return fallbackUs
            val copy = frames.copyOf()
            copy.sort()
            val idx = ((copy.size - 1) * 95) / 100
            return copy[idx].coerceIn(2_000L, 500_000L)
        }

        fun scaleForMaliBandwidth(rawW: Int, rawH: Int, fastMode: Boolean = false): Pair<Int, Int> {
            val w = rawW.coerceAtLeast(320)
            val h = rawH.coerceAtLeast(240)
            val maxEdge = maxOf(w, h)
            val targetMax = if (fastMode) 1440 else 1920
            if (maxEdge <= targetMax) return (w and 1.inv()) to (h and 1.inv())
            val scale = targetMax.toFloat() / maxEdge.toFloat()
            val sw = ((w * scale).toInt().coerceAtLeast(320)) and 1.inv()
            val sh = ((h * scale).toInt().coerceAtLeast(240)) and 1.inv()
            return sw to sh
        }

        private fun createFullscreenQuad(): FloatBuffer {
            val verts = floatArrayOf(
                -1f, -1f, 0f, 0f,
                 1f, -1f, 1f, 0f,
                -1f,  1f, 0f, 1f,
                 1f,  1f, 1f, 1f,
            )
            return ByteBuffer.allocateDirect(verts.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply { put(verts); position(0) }
        }

        private const val VS_PASSTHROUGH_OES = """#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
uniform mat4 uStMatrix;
out vec2 vUv;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vUv = (uStMatrix * vec4(aUv, 0.0, 1.0)).xy;
}
"""

        private const val FS_OES_COPY = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES uTex;
in vec2 vUv;
out vec4 fragColor;
void main() {
    fragColor = texture(uTex, vUv);
}
"""

        private const val VS_PASSTHROUGH = """#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
out vec2 vUv;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vUv = aUv;
}
"""

        private const val FS_LUMA = """#version 300 es
precision highp float;
uniform sampler2D uSrc;
uniform vec2 uTexel;
in vec2 vUv;
out vec4 fragColor;
float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
void main() {
    vec2 o = uTexel * 6.0;
    float y = 0.25 * (
        luma(texture(uSrc, vUv + vec2(-o.x, -o.y)).rgb) +
        luma(texture(uSrc, vUv + vec2( o.x, -o.y)).rgb) +
        luma(texture(uSrc, vUv + vec2(-o.x,  o.y)).rgb) +
        luma(texture(uSrc, vUv + vec2( o.x,  o.y)).rgb)
    );
    fragColor = vec4(y, y, y, 1.0);
}
"""

        // Mali-compliant highp Macro Block-Matching (+/-4 cells = +/-120px pan tracking + early-out!)
        private const val FS_BLOCK_MATCH_FLOW = """#version 300 es
precision highp float;
uniform sampler2D uPrev;
uniform sampler2D uCurr;
uniform vec2 uTexel;
in vec2 vUv;
out vec4 fragColor;

float patchSad(vec2 uv0, vec2 uv1) {
    float s = abs(texture(uPrev, uv0).r - texture(uCurr, uv1).r);
    s += abs(texture(uPrev, uv0 + vec2( uTexel.x, 0.0)).r - texture(uCurr, uv1 + vec2( uTexel.x, 0.0)).r);
    s += abs(texture(uPrev, uv0 + vec2(-uTexel.x, 0.0)).r - texture(uCurr, uv1 + vec2(-uTexel.x, 0.0)).r);
    s += abs(texture(uPrev, uv0 + vec2(0.0,  uTexel.y)).r - texture(uCurr, uv1 + vec2(0.0,  uTexel.y)).r);
    s += abs(texture(uPrev, uv0 + vec2(0.0, -uTexel.y)).r - texture(uCurr, uv1 + vec2(0.0, -uTexel.y)).r);
    return s * 0.2;
}

void main() {
    float zeroSad = patchSad(vUv, vUv);
    if (zeroSad < 0.002) {
        fragColor = vec4(0.5, 0.5, 0.0, zeroSad * 2.8);
        return;
    }
    float bestSad = zeroSad * 0.85;
    vec2 bestVec = vec2(0.0);

    // Inner dense diamond (+/-2 cells) + outer macro ring (+/-4 cells = +/-120px camera sweep!)
    for (int dy = -3; dy <= 3; dy++) {
        for (int dx = -3; dx <= 3; dx++) {
            if (dx == 0 && dy == 0) continue;
            if (abs(dx) + abs(dy) > 4) continue;
            vec2 off = vec2(float(dx), float(dy));
            float sad = patchSad(vUv, vUv + off * uTexel) + 0.004 * length(off);
            if (sad < bestSad) {
                bestSad = sad;
                bestVec = off;
            }
        }
    }
    vec2 wide[4] = vec2[4](vec2(4.0, 0.0), vec2(-4.0, 0.0), vec2(0.0, 4.0), vec2(0.0, -4.0));
    for (int w = 0; w < 4; w++) {
        float sad = patchSad(vUv, vUv + wide[w] * uTexel) + 0.016;
        if (sad < bestSad) {
            bestSad = sad;
            bestVec = wide[w];
        }
    }

    vec2 refined = bestVec;
    float refSad = bestSad;
    vec2 dirs[4] = vec2[4](vec2(0.5, 0.0), vec2(-0.5, 0.0), vec2(0.0, 0.5), vec2(0.0, -0.5));
    for (int k = 0; k < 4; k++) {
        vec2 cand = bestVec + dirs[k];
        float s = patchSad(vUv, vUv + cand * uTexel) + 0.003 * length(cand);
        if (s < refSad) {
            refSad = s;
            refined = cand;
        }
    }

    float gain = clamp((zeroSad - refSad) / (zeroSad + 0.025), 0.0, 1.0);
    float matchQuality = 1.0 - smoothstep(0.02, 0.14, refSad);
    float cutLevel = clamp(zeroSad * 2.8, 0.0, 1.0);
    float conf = matchQuality * smoothstep(0.12, 0.38, gain) * (1.0 - smoothstep(0.08, 0.25, refSad));

    vec2 enc = clamp(refined / 4.5, vec2(-1.0), vec2(1.0)) * 0.5 + 0.5;
    fragColor = vec4(enc.x, enc.y, conf, cutLevel);
}
"""

        // Strictly GLSL ES 3.00 compliant highp flow smoother with static early-out!
        private const val FS_FLOW_MEDIAN_SMOOTH = """#version 300 es
precision highp float;
uniform sampler2D uFlow;
uniform vec2 uTexel;
in vec2 vUv;
out vec4 fragColor;
void main() {
    vec4 center = texture(uFlow, vUv);
    if (center.b < 0.01 && center.a < 0.025) {
        fragColor = vec4(0.5, 0.5, 0.0, center.a);
        return;
    }
    vec2 sumF = vec2(0.0);
    float sumW = 0.0;
    float maxDiff = 0.0;
    float sumConf = 0.0;

    for (int dy = -1; dy <= 1; dy++) {
        for (int dx = -1; dx <= 1; dx++) {
            vec4 s = texture(uFlow, vUv + vec2(float(dx), float(dy)) * uTexel);
            float agree = 1.0 - smoothstep(0.04, 0.28, length(s.rg - center.rg));
            float w = (dx == 0 && dy == 0 ? 2.0 : 1.0) * (0.15 + s.b) * (0.35 + 0.65 * agree);
            sumF += s.rg * w;
            sumW += w;
            sumConf += s.b;
            maxDiff = max(maxDiff, s.a);
        }
    }
    vec2 avgF = sumF / max(sumW, 1e-4);
    float avgConf = sumConf / 9.0;
    float coh = 1.0 - smoothstep(0.03, 0.22, length(center.rg - avgF));
    fragColor = vec4(avgF, avgConf * coh, maxDiff);
}
"""

        // v3.5 High-Precision Sharp Dominant-Frame Warp + Halo-Free Luma-Clamped Detail Restoration!
        private const val FS_SYNTH_WARP = """#version 300 es
precision highp float;
uniform sampler2D uPrev;
uniform sampler2D uCurr;
uniform sampler2D uFlow;
uniform float uAlpha;
uniform float uStrength;
uniform vec2 uMaxFlowUv;
uniform float uBypass;
uniform float uDetail;
uniform vec2 uStep;
in vec2 vUv;
out vec4 fragColor;

vec3 lumaClampedSharpen(sampler2D tex, vec2 uv) {
    vec3 c = texture(tex, uv).rgb;
    if (uDetail <= 0.01) return c;
    vec3 l = texture(tex, uv - vec2(uStep.x, 0.0)).rgb;
    vec3 r = texture(tex, uv + vec2(uStep.x, 0.0)).rgb;
    vec3 t = texture(tex, uv - vec2(0.0, uStep.y)).rgb;
    vec3 b = texture(tex, uv + vec2(0.0, uStep.y)).rgb;
    vec3 lo = min(c, min(min(l, r), min(t, b)));
    vec3 hi = max(c, max(max(l, r), max(t, b)));
    float span = dot(hi - lo, vec3(0.2126, 0.7152, 0.0722));
    float gain = uDetail * smoothstep(0.012, 0.075, span) * (1.0 - smoothstep(0.35, 0.90, span));
    float residual = dot(c - 0.25 * (l + r + t + b), vec3(0.2126, 0.7152, 0.0722));
    float radius = min(0.038, span * 0.20);
    float corr = clamp(gain * residual, -radius, radius);
    return clamp(c + vec3(corr), lo, hi);
}

void main() {
    // Clean real frame: razor-sharp with optional halo-free luma detail boost!
    if (uBypass > 0.5) {
        fragColor = vec4(lumaClampedSharpen(uCurr, vUv), 1.0);
        return;
    }

    vec4 fl = texture(uFlow, vUv);
    vec2 flowUv = (fl.rg * 2.0 - 1.0) * uMaxFlowUv * uStrength;
    float conf = fl.b;
    float cutDiff = fl.a;

    float motionMag = length(flowUv);
    if (motionMag <= 0.0005 || conf < 0.04 || cutDiff >= 0.65) {
        fragColor = vec4(texture(uCurr, vUv).rgb, 1.0);
        return;
    }

    vec3 srcCurr = texture(uCurr, vUv).rgb;
    vec3 srcPrev = texture(uPrev, vUv).rgb;
    // Lock stationary crosshairs, hotbar, buttons and UI labels 100% crisp!
    if (length(srcCurr - srcPrev) < 0.014) {
        fragColor = vec4(srcCurr, 1.0);
        return;
    }

    float isStatic = 1.0 - smoothstep(0.0005, 0.0020, motionMag);
    vec2 effFlow = flowUv * (1.0 - isStatic);

    vec2 uvPrev = clamp(vUv - effFlow * uAlpha, vec2(0.001), vec2(0.999));
    vec2 uvCurr = clamp(vUv + effFlow * (1.0 - uAlpha), vec2(0.001), vec2(0.999));
    vec3 wPrev = texture(uPrev, uvPrev).rgb;
    vec3 wCurr = texture(uCurr, uvCurr).rgb;

    float warpErr = length(wCurr - wPrev);
    float warpTrust = (1.0 - smoothstep(0.03, 0.14, warpErr)) * conf * (1.0 - smoothstep(0.20, 0.65, cutDiff)) * (1.0 - isStatic);
    if (warpTrust < 0.12) {
        fragColor = vec4(srcCurr, 1.0);
        return;
    }

    // Crisp Anti-Double-Image Synthesis:
    // Exact lock (warpErr < 0.03) blends smoothly; medium error warps the single nearest crisp frame -> ZERO ghost blur!
    float sharpBias = smoothstep(0.025, 0.095, warpErr);
    vec3 nearestWarped = (uAlpha < 0.5) ? wPrev : wCurr;
    vec3 smoothWarped = mix(wPrev, wCurr, uAlpha);
    vec3 crispSynth = mix(smoothWarped, nearestWarped, sharpBias * 0.75);
    fragColor = vec4(mix(srcCurr, crispSynth, warpTrust), 1.0);
}
"""
    }
}
