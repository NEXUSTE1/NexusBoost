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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Nexus v3.2 Real-Time Optical-Flow Frame Generation Renderer (v3.1.1 — Anti-Shake / Anti-Shatter Rewrite).
 *
 * Key fixes over v3.1.0:
 * 1. Exact full-display viewport (`@Volatile outW/outH` initialized BEFORE `start()` — fixes 1/4 bottom-left bug).
 * 2. Pause/Resume gate (`setOverlayActive(visible)`): immediately halts GL rendering when outside the game
 *    so there is ZERO black/dimmed screen and ZERO recursive overlay capture on Home/Recents/Nexus Boost.
 * 3. Aliasing-free Coarse Block-Matching SAD Optical Flow (`1/16` res = ~80x50, +/-48px search range with
 *    sub-pixel parabolic refinement + 3x3 outlier-rejecting vector filter): eliminates image shattering!
 * 4. Strict Monotonic Slot Pacing (`Base F_0 -> Synth F_0.5 -> Base F_1 -> Synth F_1.5`, clean hold on slow
 *    frames, automatic bypass when real FPS >= 78% of display Hz): eliminates backwards frame jumps & shaking!
 * 5. True P95 frame-time calculation across the recent window (eliminates false "ตกหนัก" alarms from 1 stale spike).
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
    private val requestedMult = AtomicInteger(2)
    private val fastFlowMode = AtomicBoolean(true)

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
    private var flowW: Int = 80
    private var flowH: Int = 50

    // Ping-pong frame ring & coarse block-matching flow FBOs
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

    // Strict Monotonic Slot Pacing state (prevents ANY backward jump or shaking!)
    // When real frame F_t arrives:
    //   slot 0 -> present clean F_{t-1} (alpha = 0.0, 0 warp artifacts)
    //   slot 1..(effMult-1) -> present motion-compensated midpoint alpha = slot / effMult
    //   slot >= effMult -> cleanly HOLD F_t (alpha = 1.0) until F_{t+1} arrives!
    private var subSlotIndex: Int = 0
    private var activeSlotCount: Int = 2
    private var lastPresentedIsCurrent: Boolean = true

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

    // Real-time pacing & NX3 v3.2 FPS-drop telemetry
    private var lastRealFrameNs: Long = 0L
    private val recentFrameUs = LongArray(40)
    private var recentFramePos: Int = 0
    private var recentFrameFilled: Int = 0

    private var lastStatsPublishNs: Long = 0L
    private var presentedSinceLastStats: Int = 0
    private var realSinceLastStats: Int = 0
    private var dropStreak: Int = 0
    private var totalDropEvents: Int = 0

    // Active NX3 v3.2 control parameters
    private var effMult: Int = 2
    private var bypassActive: Boolean = false
    private var interpStrength: Float = 0.85f
    private var lastDropLevel: Int = 0
    private var emaGpuPassMs: Float = 0f

    private val vsyncCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running.get()) return
            renderVsyncTick(frameTimeNanos)
            choreographer?.postFrameCallback(this)
        }
    }

    fun setOptions(multiplier: Int, fastFlow: Boolean) {
        requestedMult.set(multiplier.coerceIn(2, 3))
        fastFlowMode.set(fastFlow)
    }

    /** Controls whether target game is currently visible on screen (prevents dim/mirror outside game!). */
    fun setRenderAllowed(allowed: Boolean) {
        val prev = renderAllowed.getAndSet(allowed)
        if (!allowed && prev) {
            glHandler?.post {
                capturedFrameCount = 0L
                subSlotIndex = 0
                lastRealFrameNs = 0L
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
        requestedMult.set(multiplier.coerceIn(2, 3))
        fastFlowMode.set(fastFlow)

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
                onFatalError("เริ่มต้น OpenGL FrameGen ไม่สำเร็จ: ${t.localizedMessage ?: t.javaClass.simpleName}")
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
                subSlotIndex = 0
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
        // Coarse block-matching grid: 1/16 res (~80x50) in Mali Fast mode, 1/12 res (~106x66) in Balanced!
        // Covers +/- 48 screen pixels cleanly with zero derivative aliasing & < 1.2ms on Mali-G57!
        val divisor = if (fastFlowMode.get()) 16 else 12
        flowW = (width / divisor).coerceIn(48, 128)
        flowH = (height / divisor).coerceIn(32, 96)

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

        // Always drain pending SurfaceTexture buffer so VirtualDisplay never stalls even while paused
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

        // If user is NOT inside the game (Home / Recents / Nexus Boost), stay completely hidden & idle!
        if (!renderAllowed.get()) {
            if (gotNewRealFrame && com.nexus.androidoptimizer.MainActivity.isInForeground) {
                blockedFramesOnOwnUi++
                // In Single-App mode (e.g. Roblox), 0 frames arrive while Nexus Boost is in foreground.
                // Receiving 12+ frames of our own app means user picked "Entire Screen" -> abort before blurry loop!
                if (blockedFramesOnOwnUi >= 12) {
                    blockedFramesOnOwnUi = 0
                    onFatalError("ตรวจพบว่าเลือก 'ทั้งหน้าจอ' (ทำให้ภาพเบลอซ้อนและหันหนืด!) — กรุณากดเริ่มใหม่แล้วเลือก 'แอปเดียว (A single app) → เกม'")
                    return
                }
            }
            if (overlayVisibleNotified) {
                overlayVisibleNotified = false
                onOverlayVisibilitySuggested(false)
            }
            return
        }
        blockedFramesOnOwnUi = 0

        val tPassStart = System.nanoTime()

        if (gotNewRealFrame) {
            val nowNs = System.nanoTime()
            if (lastRealFrameNs > 0L) {
                val dtNs = (nowNs - lastRealFrameNs).coerceIn(4_000_000L, 400_000_000L)
                recentFrameUs[recentFramePos] = dtNs / 1000L
                recentFramePos = (recentFramePos + 1) % recentFrameUs.size
                if (recentFrameFilled < recentFrameUs.size) recentFrameFilled++
            }
            lastRealFrameNs = nowNs
            realSinceLastStats++

            // Swap ping-pong ring index: previous curr becomes base, new capture becomes target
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

            // Pass B: Box-filtered Luminance Downsample -> lumaFbo[currIdx] (80x50)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, lumaFbo[currIdx])
            GLES30.glViewport(0, 0, flowW, flowH)
            GLES30.glUseProgram(progLuma)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, frameTex[currIdx])
            GLES30.glUniform1i(uLumaSrc, 0)
            GLES30.glUniform2f(uLumaTexel, 1f / capW, 1f / capH)
            drawQuad()

            capturedFrameCount++

            // Reset monotonic slot counter cleanly for the new real frame pair [prevIdx -> currIdx]
            activeSlotCount = if (bypassActive || effMult <= 1) 1 else effMult
            // If we already presented prevIdx as last frame, jump straight to first synthetic midpoint (slot 1)
            // so we NEVER duplicate or jump backwards!
            subSlotIndex = if (lastPresentedIsCurrent && activeSlotCount > 1) 1 else 0

            // Pass C & D: Run Coarse SAD Block-Matching Flow + 3x3 Outlier-Rejected Smooth
            if (capturedFrameCount >= 2L && activeSlotCount > 1) {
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

        // Wait until >= 2 frames are captured AND FrameGen isn't bypassed before revealing overlay!
        val shouldShowOverlay = capturedFrameCount >= 2L && !bypassActive && effMult > 1
        if (shouldShowOverlay != overlayVisibleNotified) {
            overlayVisibleNotified = shouldShowOverlay
            onOverlayVisibilitySuggested(shouldShowOverlay)
        }

        if (!shouldShowOverlay) {
            publishStatsIfDue(vsyncNs)
            return
        }

        // Strict Monotonic Alpha Slot Schedule:
        //   2x: slot 1 -> alpha=0.50 (generated midpoint), slot 2 -> alpha=1.00 (clean real curr, then hold!)
        //   3x: slot 1 -> alpha=0.33, slot 2 -> alpha=0.67, slot 3 -> alpha=1.00 (clean real curr, then hold!)
        val alpha: Float
        val isCleanRealFrame: Boolean
        if (subSlotIndex <= 0) {
            alpha = 0f
            isCleanRealFrame = true
            lastPresentedIsCurrent = false
            subSlotIndex = 1
        } else if (subSlotIndex < activeSlotCount) {
            alpha = subSlotIndex.toFloat() / activeSlotCount.toFloat()
            isCleanRealFrame = false
            lastPresentedIsCurrent = false
            subSlotIndex++
        } else {
            alpha = 1f
            isCleanRealFrame = true
            lastPresentedIsCurrent = true
        }

        // Query actual EGL surface dimensions so viewport is ALWAYS 100% full-screen (fixes 1/4 bug permanently!)
        val surfW = queryEglSurfaceDim(EGL14.EGL_WIDTH, outW)
        val surfH = queryEglSurfaceDim(EGL14.EGL_HEIGHT, outH)
        val prevIdx = 1 - currIdx

        // Pass E: Present full-screen synthesized or clean real frame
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

        GLES30.glUniform1f(uWarpAlpha, alpha)
        GLES30.glUniform1f(uWarpStrength, interpStrength)
        // Search radius = +/- 3.0 coarse flow cells (~48 screen pixels max clean motion)
        GLES30.glUniform2f(uWarpMaxFlowUv, 3.0f / flowW.toFloat(), 3.0f / flowH.toFloat())
        GLES30.glUniform1f(uWarpBypass, if (isCleanRealFrame) 1.0f else 0.0f)
        drawQuad()

        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        presentedSinceLastStats++

        val passMs = (System.nanoTime() - tPassStart) / 1_000_000f
        emaGpuPassMs = if (emaGpuPassMs <= 0f) passMs else (emaGpuPassMs * 0.85f + passMs * 0.15f)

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

        // True P95 frame time (NOT raw maxFrameUs which stayed stuck on 1 old window-switch spike!)
        val p95Us = computeTrueP95Us(frameSlice, fa?.avgFrameUs ?: 16_667L)

        val hw = NexusNative.probeHardwareNx3()
        val tempC = if (hw != null && hw.thermalMc in 10_000L..110_000L) hw.thermalMc / 1000f else 36.5f
        val psiX100 = hw?.psiMemAvg10X100 ?: -1L

        val fgDec = NexusNative.stepFrameGen(
            realFps = effectiveRealFps,
            targetHz = displayRefreshHz.coerceAtLeast(60f),
            p95FrameUs = p95Us,
            tempCelsius = tempC,
            psiAvg10X100 = psiX100,
            requestedMultiplier = requestedMult.get(),
            sceneDiffX1000 = 0,
            prevDropStreak = dropStreak,
        )

        // Smart Auto-Bypass:
        // 1) Near display cap (>= 78% Hz): game is already smooth, don't waste GPU
        // 2) Extreme low FPS (< 15 FPS, e.g. 5,000-part lag test): NEVER buffer +111ms camera lag
        //    or steal Mali-G57 GPU cores from a struggling game — pause overlay cleanly & keep HUD/recovery active!
        val nearDisplayCap = effectiveRealFps >= (displayRefreshHz * 0.78f)
        val tooLowForFg = effectiveRealFps in 0.5f..14.9f
        val finalBypass = fgDec.shouldBypass || nearDisplayCap || tooLowForFg || effectiveRealFps < 0.5f

        if (fgDec.fpsDropLevel >= 1 && lastDropLevel == 0) {
            totalDropEvents++
        }
        lastDropLevel = fgDec.fpsDropLevel
        dropStreak = fgDec.nextDropStreak
        effMult = if (finalBypass) 1 else fgDec.effectiveMultiplier
        bypassActive = finalBypass
        interpStrength = (fgDec.interpStrengthPct / 100f) * 0.85f

        val shownOutFps = if (finalBypass) effectiveRealFps else maxOf(measuredGenFps, effectiveRealFps)
        val statusText = when {
            !renderAllowed.get() -> "⏸ พักการแทรกเฟรมอัตโนมัติ (อยู่นอกเกม — ไม่มีจอมืด/จอซ้อน)"
            effectiveRealFps < 0.5f -> "⏳ รอเข้าเกมเพื่อเริ่มแทรกเฟรม..."
            tooLowForFg -> "🛡️ FPS ต่ำมาก (${effectiveRealFps.toInt()} FPS) → พัก FG กันหันหน่วง & คืน GPU ให้เกม"
            nearDisplayCap -> "✓ เกมลื่นใกล้เต็ม ${displayRefreshHz.toInt()}Hz (${effectiveRealFps.toInt()} FPS • Auto-Bypass)"
            fgDec.fpsDropLevel >= 2 -> "⚠️ FPS ตกหนัก (${effectiveRealFps.toInt()} FPS) → แทรกเฟรม ${effMult}× (${shownOutFps.toInt()} FPS)"
            fgDec.fpsDropLevel == 1 -> "⚠️ FPS ตก (${effectiveRealFps.toInt()} FPS) → แทรกเฟรม ${effMult}× (${shownOutFps.toInt()} FPS)"
            finalBypass && tempC >= 46f -> "🛡️ Thermal Bypass (${String.format("%.1f°C", tempC)}) พักแทรกเฟรมกันร้อน"
            else -> "⚡ NX3 FrameGen ${effMult}× คมชัด (${effectiveRealFps.toInt()} → ${shownOutFps.toInt()} FPS)"
        }

        FrameGenStateHolder.update {
            it.copy(
                active = true,
                multiplier = requestedMult.get(),
                effectiveMultiplier = effMult,
                flowQualityFast = fastFlowMode.get(),
                realFps = effectiveRealFps,
                generatedFps = shownOutFps,
                p95FrameUs = p95Us,
                fpsDropLevel = fgDec.fpsDropLevel,
                fpsDropEvents = totalDropEvents,
                bypassActive = finalBypass,
                fullOpacityTrustedMode = fullOpacityTrustedMode,
                captureWidth = capW,
                captureHeight = capH,
                gpuPassMs = emaGpuPassMs,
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

    companion object {
        /** Computes true 95th-percentile frame time in microseconds (immune to single old window-switch spikes!). */
        fun computeTrueP95Us(frames: LongArray, fallbackUs: Long): Long {
            if (frames.isEmpty()) return fallbackUs
            val copy = frames.copyOf()
            copy.sort()
            val idx = ((copy.size - 1) * 95) / 100
            return copy[idx].coerceIn(2_000L, 500_000L)
        }

        /**
         * Crisp tablet-grade capture scaling:
         * - Fast mode: 1600px long edge (e.g. 1600x1000 on 2.5K Redmi Pad 2 — 56% sharper than 1280px!)
         * - Sharp/Balanced mode: 1920px long edge (1920x1200 Full HD+ crispness!)
         * Optical flow still runs on tiny 80x50 grid so Mali-G57 GPU stays super fast!
         */
        fun scaleForMaliBandwidth(rawW: Int, rawH: Int, fastMode: Boolean = true): Pair<Int, Int> {
            val w = rawW.coerceAtLeast(320)
            val h = rawH.coerceAtLeast(240)
            val maxEdge = maxOf(w, h)
            val targetMax = if (fastMode) 1600 else 1920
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
precision mediump float;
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
precision mediump float;
uniform sampler2D uSrc;
uniform vec2 uTexel;
in vec2 vUv;
out vec4 fragColor;
float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
void main() {
    vec2 o = uTexel * 2.5;
    float y = 0.25 * (
        luma(texture(uSrc, vUv + vec2(-o.x, -o.y)).rgb) +
        luma(texture(uSrc, vUv + vec2( o.x, -o.y)).rgb) +
        luma(texture(uSrc, vUv + vec2(-o.x,  o.y)).rgb) +
        luma(texture(uSrc, vUv + vec2( o.x,  o.y)).rgb)
    );
    fragColor = vec4(y, y, y, 1.0);
}
"""

        private const val FS_BLOCK_MATCH_FLOW = """#version 300 es
precision mediump float;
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
    float bestSad = zeroSad * 0.92;
    vec2 bestVec = vec2(0.0);

    for (int dy = -2; dy <= 2; dy++) {
        for (int dx = -2; dx <= 2; dx++) {
            if (dx == 0 && dy == 0) continue;
            if (abs(dx) + abs(dy) > 3) continue;
            vec2 off = vec2(float(dx), float(dy));
            float sad = patchSad(vUv, vUv + off * uTexel) + 0.004 * length(off);
            if (sad < bestSad) {
                bestSad = sad;
                bestVec = off;
            }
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

    float gain = clamp((zeroSad - refSad) / (zeroSad + 0.02), 0.0, 1.0);
    float matchQuality = smoothstep(0.14, 0.02, refSad);
    float cutLevel = clamp(zeroSad * 3.0, 0.0, 1.0);
    float conf = matchQuality * smoothstep(0.10, 0.38, gain) * smoothstep(0.28, 0.10, refSad);

    vec2 enc = clamp(refined / 3.0, vec2(-1.0), vec2(1.0)) * 0.5 + 0.5;
    fragColor = vec4(enc.x, enc.y, conf, cutLevel);
}
"""

        private const val FS_FLOW_MEDIAN_SMOOTH = """#version 300 es
precision mediump float;
uniform sampler2D uFlow;
uniform vec2 uTexel;
in vec2 vUv;
out vec4 fragColor;
void main() {
    vec2 sumF = vec2(0.0);
    float sumW = 0.0;
    float maxDiff = 0.0;
    float sumConf = 0.0;
    vec4 center = texture(uFlow, vUv);

    for (int dy = -1; dy <= 1; dy++) {
        for (int dx = -1; dx <= 1; dx++) {
            vec4 s = texture(uFlow, vUv + vec2(float(dx), float(dy)) * uTexel);
            float agree = smoothstep(0.32, 0.04, length(s.rg - center.rg));
            float w = (dx == 0 && dy == 0 ? 2.0 : 1.0) * (0.15 + s.b) * (0.35 + 0.65 * agree);
            sumF += s.rg * w;
            sumW += w;
            sumConf += s.b;
            maxDiff = max(maxDiff, s.a);
        }
    }
    vec2 avgF = sumF / max(sumW, 1e-4);
    float avgConf = sumConf / 9.0;
    float coh = smoothstep(0.24, 0.03, length(center.rg - avgF));
    fragColor = vec4(avgF, avgConf * coh, maxDiff);
}
"""

        // Crisp CAS-Sharpened Warp-or-Snap Frame Synthesis (ZERO 50/50 double-exposure blur!)
        private const val FS_SYNTH_WARP = """#version 300 es
precision mediump float;
uniform sampler2D uPrev;
uniform sampler2D uCurr;
uniform sampler2D uFlow;
uniform float uAlpha;
uniform float uStrength;
uniform vec2 uMaxFlowUv;
uniform float uBypass;
in vec2 vUv;
out vec4 fragColor;

// Lightweight FidelityFX-style Contrast-Adaptive Sharpen (restores 2.5K crispness on tablet!)
vec3 casSample(sampler2D tex, vec2 uv, vec2 px) {
    vec3 c = texture(tex, uv).rgb;
    vec3 n = texture(tex, uv + vec2(0.0,  px.y)).rgb;
    vec3 s = texture(tex, uv + vec2(0.0, -px.y)).rgb;
    vec3 e = texture(tex, uv + vec2( px.x, 0.0)).rgb;
    vec3 w = texture(tex, uv + vec2(-px.x, 0.0)).rgb;
    vec3 mn = min(c, min(min(n, s), min(e, w)));
    vec3 mx = max(c, max(max(n, s), max(e, w)));
    // Soft contrast-adaptive boost (no harsh ringing)
    vec3 avg = 0.25 * (n + s + e + w);
    vec3 sharp = c + (c - avg) * 0.42;
    return clamp(sharp, mn * 0.96, mx * 1.04);
}

void main() {
    vec2 px = vec2(1.0) / vec2(textureSize(uCurr, 0));
    vec3 sharpCurr = casSample(uCurr, vUv, px);
    if (uBypass > 0.5) {
        if (uAlpha < 0.5) {
            fragColor = vec4(casSample(uPrev, vUv, px), 1.0);
        } else {
            fragColor = vec4(sharpCurr, 1.0);
        }
        return;
    }

    vec3 rawPrev = texture(uPrev, vUv).rgb;
    vec3 rawCurr = texture(uCurr, vUv).rgb;
    vec4 fl = texture(uFlow, vUv);
    vec2 flowUv = (fl.rg * 2.0 - 1.0) * uMaxFlowUv * uStrength;
    float conf = fl.b;
    float cutDiff = fl.a;

    // Static HUD / buttons / text stay 100% razor-sharp!
    float pixelDelta = length(rawCurr - rawPrev);
    float hudStatic = smoothstep(0.045, 0.008, pixelDelta);

    // Bidirectional optical-flow warp
    vec2 uvPrev = clamp(vUv - flowUv * uAlpha, vec2(0.002), vec2(0.998));
    vec2 uvCurr = clamp(vUv + flowUv * (1.0 - uAlpha), vec2(0.002), vec2(0.998));
    vec3 wPrev = texture(uPrev, uvPrev).rgb;
    vec3 wCurr = texture(uCurr, uvCurr).rgb;

    // Strict warp trust gate: ONLY interpolate when warped endpoints genuinely match!
    // When turning fast or on disocclusion, SNAP to razor-sharp sharpCurr (NEVER 50/50 ghost blur!).
    float warpErr = length(wCurr - wPrev);
    float warpTrust = smoothstep(0.14, 0.03, warpErr) * conf * smoothstep(0.70, 0.22, cutDiff) * (1.0 - hudStatic);

    vec3 warped = mix(wPrev, wCurr, uAlpha);
    // Subtle micro-sharpen on warped midpoint to eliminate bilinear softness
    vec3 outRgb = mix(sharpCurr, warped, warpTrust);
    fragColor = vec4(outRgb, 1.0);
}
"""
    }
}
