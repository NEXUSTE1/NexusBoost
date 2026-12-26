package com.nexus.androidoptimizer.nexus

import kotlin.math.abs

data class FrameAnalysis(
    val validFrames: Long,
    val avgFrameUs: Long,
    val maxFrameUs: Long,
    val jankCount: Long,
    val freezeCount: Long,
    val smoothnessScore: Int,
    val effectiveFps: Float,
    val avgJitterUs: Long,
)

data class MemoryPressureResult(
    val ramUsedPct: Int,
    val headroomPct: Int,
    val swapPressurePct: Int,
    val compositePressure: Int,
    val actionLevel: Int, // 0=Optimal, 1=LightTrim, 2=SmartBoost, 3=CriticalRelief
)

data class SystemHealthPlan(
    val overallSmoothness: Int,
    val thermalHeadroom: Int,
    val thermalState: Int, // 0=Cool, 1=Warm, 2=Hot, 3=Throttling
    val storageHealth: Int,
    val recommendedAnimScaleX100: Int,
    val actionBitmask: Long,
) {
    val shouldTrimRam: Boolean get() = (actionBitmask and 1L) != 0L
    val shouldCleanCache: Boolean get() = (actionBitmask and 2L) != 0L
    val shouldTuneAnimation: Boolean get() = (actionBitmask and 4L) != 0L
    val shouldCooldown: Boolean get() = (actionBitmask and 8L) != 0L
    val shouldCleanStorage: Boolean get() = (actionBitmask and 16L) != 0L
}

data class GameOverclockPlan(
    val targetCpuMinPct: Int,
    val targetGpuTier: Int,        // 0=Auto, 1=High, 2=MaxPerformance
    val targetDownscaleX100: Int,  // 75, 80, 85, 90, 100
    val shouldAutoTrimRam: Boolean,
    val fixedPerfMode: Boolean,
    val thermalGuardActive: Boolean,
    val effectiveBoostScore: Int,
)

data class ContinuousDaemonDecision(
    val nextTickMs: Long,
    val doRamSweep: Boolean,
    val doClockEnforce: Boolean,
    val targetCpuFloorPct: Int,
    val targetGpuTier: Int,
    val activeMode: Int, // 0=Idle, 1=AutoGuard, 2=ContinuousGameOC, 3=ThermalThrottleGuard
    val aggressivenessScore: Int,
)

data class SurfaceFlingerFpsResult(
    val validIntervals: Long,
    val realFps: Float,
    val avgFrameUs: Long,
    val worstSpikeUs: Long,
    val jankFrames: Long,
    val gameSmoothnessScore: Int,
)

data class Nx3HardwareProbe(
    val memOk: Boolean,
    val totalRamKb: Long,
    val availRamKb: Long,
    val cachedRamKb: Long,
    val buffersRamKb: Long,
    val swapTotalKb: Long,
    val swapFreeKb: Long,
    val psiMemAvg10X100: Long,
    val thermalMc: Long,
    val cpuCores: Int,
    val cpuAvgCurKhz: Long,
    val cpuAvgMaxKhz: Long,
    val cpuThrottleRatioX1000: Long,
)

data class FrameGenDecision(
    val effectiveMultiplier: Int,     // 1=bypass, 2=2x, 3=3x
    val targetOutputFps: Float,       // Expected smooth visual FPS clamped to display Hz
    val flowScaleX100: Int,           // 12 (1/8 res) or 16 (1/6 res) adaptive Mali-G57 flow scale
    val fpsDropLevel: Int,            // 0=smooth, 1=moderate drop, 2=severe drop
    val nextDropStreak: Int,          // Hysteresis consecutive drop counter
    val shouldBypass: Boolean,        // True on scene cut, thermal critical, or already at max Hz
    val autoRecoverTrigger: Boolean,  // True when sustained/severe FPS drop needs immediate recovery
    val interpStrengthPct: Int,       // 0..100 optical-flow warp weight (attenuates on fast cuts)
)

data class NativeBenchmarkResult(
    val allPassed: Boolean,
    val ringKopsPerSec: Long,
    val pmmKopsPerSec: Long,
    val nx2LatencyNs: Long,
    val nxiCpuSumValue: Long,
    val nxiMixerScore: Long,
    val nxiMixerHashPassed: Boolean,
    val totalBenchUs: Long,
    val nativeEngineActive: Boolean,
    val nx3EngineActive: Boolean = false,
    val nx3ProbeNs: Long = 0L,
    val nx3SimdFrameNs: Long = 0L,
    val nx3DaemonNs: Long = 0L,
    val nx3CrcMbps: Long = 0L,
    val nx3RfcPassed: Boolean = false,
)

/**
 * Thread-safe JNI bridge to libnexus_nx3.so (Nexus v3.1 machine-first NEON/AVX2 engine)
 * and libnexus_opt.so (Nexus v2.4.0 NX2/NXI companion kernels).
 * Includes exact Kotlin mirror fallbacks for JVM unit testing without Android Bionic.
 */
object NexusNative {
    @Volatile
    var isNativeLoaded: Boolean = false
        private set

    val isNx3Loaded: Boolean
        get() = Nx3Native.isLoaded

    init {
        isNativeLoaded = try {
            System.loadLibrary("nexus_opt")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    fun ensureInitialized() {
        if (isNativeLoaded) {
            nativeRingReset()
        }
    }

    /** Zero-alloc single-syscall hardware telemetry probe compiled from Nexus v3.1 (`nexus_boost_v3.nx3b`). */
    fun probeHardwareNx3(): Nx3HardwareProbe? {
        if (!Nx3Native.isLoaded) return null
        return try {
            val out = LongArray(12)
            val ok = Nx3Native.nx3ProbeHardware(out)
            Nx3HardwareProbe(
                memOk = ok == 1L && out[0] > 0L,
                totalRamKb = out[0],
                availRamKb = out[1],
                cachedRamKb = out[2],
                buffersRamKb = out[3],
                swapTotalKb = out[4],
                swapFreeKb = out[5],
                psiMemAvg10X100 = out[6],
                thermalMc = out[7],
                cpuCores = out[8].toInt().coerceAtLeast(1),
                cpuAvgCurKhz = out[9],
                cpuAvgMaxKhz = out[10],
                cpuThrottleRatioX1000 = out[11],
            )
        } catch (_: Throwable) {
            null
        }
    }

    // --- Native JNI entrypoints ---
    @JvmStatic external fun nativeGetEngineInfo(): String
    @JvmStatic external fun nativeAnalyzeFrames(frameUs: LongArray, budgetUs: Long, outStats: LongArray): Long
    @JvmStatic external fun nativeAnalyzeSurfaceFlingerFps(timestampsNs: LongArray, budgetUs: Long, outSf: LongArray): Long
    @JvmStatic external fun nativeClassifyMemory(
        totalKb: Long,
        availKb: Long,
        cachedKb: Long,
        swapTotalKb: Long,
        swapFreeKb: Long,
        lowMemThreshKb: Long,
        outMetrics: LongArray
    ): Long
    @JvmStatic external fun nativeEvaluateHealth(
        frameScore: Long,
        memPressure: Long,
        cpuLoadPct: Long,
        tempCx10: Long,
        prevTempCx10: Long,
        storageFreePct: Long,
        animScaleX100: Long,
        outPlan: LongArray
    ): Long
    @JvmStatic external fun nativeComputeGameOverclock(
        ocLevel: Long,
        inGame: Long,
        frameScore: Long,
        memPressure: Long,
        tempCx10: Long,
        batteryPct: Long,
        outCtrl: LongArray
    ): Long
    @JvmStatic external fun nativeStepContinuousDaemon(
        ocLevel: Long,
        continuousLock: Long,
        detectedGame: Long,
        memPressure: Long,
        availRamMb: Long,
        tempCx10: Long,
        elapsedSweepMs: Long,
        elapsedClockMs: Long,
        outCmd: LongArray
    ): Long
    @JvmStatic external fun nxiCpuSumRaw(lanes8: LongArray): LongArray?
    @JvmStatic external fun nxiScoreMixerRaw(metrics4: LongArray): LongArray?
    @JvmStatic external fun nativeRingReset()
    @JvmStatic external fun nativeRingPushFrame(frameUs: Long): Boolean
    @JvmStatic external fun nativeRingDrainAnalyze(budgetUs: Long, outStats: LongArray): Long
    @JvmStatic external fun nativeRingSnapshot(outFrames: LongArray): Int
    @JvmStatic external fun nativeRunBenchmark(ringIters: Int, pmmIters: Int, outBench: LongArray): Boolean
    @JvmStatic external fun nativeTrimHeap(): Boolean

    // Fallback ring history for host JVM tests
    private val jvmRingLock = Any()
    private val jvmRingFrames = ArrayDeque<Long>(128)

    fun engineInfo(): String {
        return when {
            Nx3Native.isLoaded && isNativeLoaded ->
                "${Nx3Native.nativeGetNx3EngineInfo()} • ${nativeGetEngineInfo()}"
            Nx3Native.isLoaded ->
                Nx3Native.nativeGetNx3EngineInfo()
            isNativeLoaded ->
                nativeGetEngineInfo()
            else ->
                "Nexus v3.1 (NX3) Reference Fallback (JVM Mode)"
        }
    }

    fun resetFrameRing() {
        if (isNativeLoaded) {
            nativeRingReset()
        } else {
            synchronized(jvmRingLock) { jvmRingFrames.clear() }
        }
    }

    fun pushFrameDurationUs(frameUs: Long): Boolean {
        if (frameUs <= 0L || frameUs > 5_000_000L) return false
        return if (isNativeLoaded) {
            nativeRingPushFrame(frameUs)
        } else {
            synchronized(jvmRingLock) {
                if (jvmRingFrames.size >= 120) jvmRingFrames.removeFirst()
                jvmRingFrames.addLast(frameUs)
            }
            true
        }
    }

    fun drainAndAnalyzeFrames(budgetUs: Long): FrameAnalysis {
        val out = LongArray(8)
        if (isNativeLoaded) {
            nativeRingDrainAnalyze(budgetUs, out)
        } else {
            val snap = synchronized(jvmRingLock) { jvmRingFrames.toLongArray() }
            fallbackAnalyzeFrames(snap, budgetUs, out)
        }
        return parseFrameStats(out)
    }

    fun snapshotFrames(maxCount: Int = 90): LongArray {
        val limit = maxCount.coerceIn(1, 120)
        return if (isNativeLoaded) {
            val buf = LongArray(limit)
            val n = nativeRingSnapshot(buf).coerceIn(0, limit)
            buf.copyOf(n)
        } else {
            synchronized(jvmRingLock) {
                val all = jvmRingFrames.toLongArray()
                if (all.size <= limit) all else all.copyOfRange(all.size - limit, all.size)
            }
        }
    }

    fun analyzeFrames(frameUs: LongArray, budgetUs: Long): FrameAnalysis {
        if (Nx3Native.isLoaded && frameUs.isNotEmpty()) {
            val out = LongArray(8)
            val valid = Nx3Native.nx3AnalyzeFrames(frameUs, budgetUs, out)
            if (valid > 0L) {
                return FrameAnalysis(
                    validFrames = out[0],
                    avgFrameUs = out[1],
                    maxFrameUs = out[2],
                    jankCount = out[3],
                    freezeCount = out[4],
                    smoothnessScore = out[7].toInt().coerceIn(0, 100),
                    effectiveFps = out[5] / 10f,
                    avgJitterUs = out[6],
                )
            }
        }
        val out = LongArray(8)
        if (isNativeLoaded) {
            nativeAnalyzeFrames(frameUs, budgetUs, out)
        } else {
            fallbackAnalyzeFrames(frameUs, budgetUs, out)
        }
        return parseFrameStats(out)
    }

    /** Calls compiled Nexus NX2 kernel `surfaceflinger_fps.nx2` (`nx_analyze_surfaceflinger_fps`). */
    fun analyzeSurfaceFlingerFps(timestampsNs: LongArray, budgetUs: Long): SurfaceFlingerFpsResult {
        val out = LongArray(6)
        if (isNativeLoaded) {
            nativeAnalyzeSurfaceFlingerFps(timestampsNs, budgetUs, out)
        } else {
            fallbackAnalyzeSurfaceFlingerFps(timestampsNs, budgetUs, out)
        }
        return SurfaceFlingerFpsResult(
            validIntervals = out[0],
            realFps = out[1] / 10f,
            avgFrameUs = out[2],
            worstSpikeUs = out[3],
            jankFrames = out[4],
            gameSmoothnessScore = out[5].toInt().coerceIn(0, 100),
        )
    }

    private fun fallbackAnalyzeSurfaceFlingerFps(timestampsNs: LongArray, budgetUs: Long, outSf: LongArray): Long {
        val safeBudget = if (budgetUs <= 1000L) 16_667L else budgetUs
        if (timestampsNs.size < 2 || outSf.size < 6) {
            if (outSf.size >= 6) {
                for (i in 0 until 6) outSf[i] = 0L
            }
            return 0L
        }
        val maxValidTs = 8_000_000_000_000_000_000L
        var prevTs = 0L
        var hasPrev = false
        var totalDtUs = 0L
        var intervals = 0L
        var worstUs = 0L
        var jankCnt = 0L
        val jankThresh = safeBudget + 4000L

        for (ts in timestampsNs) {
            if (ts > 0L && ts < maxValidTs) {
                if (hasPrev && ts > prevTs) {
                    val dtUs = (ts - prevTs) / 1000L
                    if (dtUs in 2000L..500_000L) {
                        totalDtUs += dtUs
                        intervals++
                        if (dtUs > worstUs) worstUs = dtUs
                        if (dtUs > jankThresh) jankCnt++
                    }
                }
                prevTs = ts
                hasPrev = true
            }
        }
        if (intervals <= 0L) {
            for (i in 0 until 6) outSf[i] = 0L
            return 0L
        }
        val avgUs = totalDtUs / intervals
        val safeAvg = if (avgUs <= 1000L) 1000L else avgUs
        val fpsX10 = clamp(10_000_000L / safeAvg, 10L, 2400L)
        val targetFpsX10 = clamp(10_000_000L / safeBudget, 240L, 2400L)
        val fpsRatioScore = clamp((fpsX10 * 100L) / targetFpsX10, 0L, 100L)
        val jankPen = clamp((jankCnt * 40L) / intervals, 0L, 40L)
        val score = clamp(fpsRatioScore - jankPen, 0L, 100L)

        outSf[0] = intervals
        outSf[1] = fpsX10
        outSf[2] = avgUs
        outSf[3] = worstUs
        outSf[4] = jankCnt
        outSf[5] = score
        return fpsX10
    }

    fun classifyMemory(
        totalKb: Long,
        availKb: Long,
        cachedKb: Long,
        swapTotalKb: Long,
        swapFreeKb: Long,
        lowMemThreshKb: Long,
        psiAvg10X100: Long = -1L
    ): MemoryPressureResult {
        val out = LongArray(5)
        if (Nx3Native.isLoaded) {
            Nx3Native.nx3ClassifyMemory(totalKb, availKb, cachedKb, swapTotalKb, swapFreeKb, psiAvg10X100, out)
        } else if (isNativeLoaded) {
            nativeClassifyMemory(totalKb, availKb, cachedKb, swapTotalKb, swapFreeKb, lowMemThreshKb, out)
        } else {
            fallbackClassifyMemory(totalKb, availKb, cachedKb, swapTotalKb, swapFreeKb, lowMemThreshKb, out)
        }
        return MemoryPressureResult(
            ramUsedPct = out[0].toInt().coerceIn(0, 100),
            headroomPct = out[1].toInt().coerceIn(0, 100),
            swapPressurePct = out[2].toInt().coerceIn(0, 100),
            compositePressure = out[3].toInt().coerceIn(0, 100),
            actionLevel = out[4].toInt().coerceIn(0, 3),
        )
    }

    fun evaluateHealth(
        frameScore: Int,
        memPressure: Int,
        cpuLoadPct: Int,
        tempCx10: Int,
        prevTempCx10: Int,
        storageFreePct: Int,
        animScaleX100: Int
    ): SystemHealthPlan {
        val out = LongArray(6)
        if (isNativeLoaded) {
            nativeEvaluateHealth(
                frameScore.toLong(),
                memPressure.toLong(),
                cpuLoadPct.toLong(),
                tempCx10.toLong(),
                prevTempCx10.toLong(),
                storageFreePct.toLong(),
                animScaleX100.toLong(),
                out
            )
        } else {
            fallbackEvaluateHealth(
                frameScore.toLong(),
                memPressure.toLong(),
                cpuLoadPct.toLong(),
                tempCx10.toLong(),
                prevTempCx10.toLong(),
                storageFreePct.toLong(),
                animScaleX100.toLong(),
                out
            )
        }
        return SystemHealthPlan(
            overallSmoothness = out[0].toInt().coerceIn(0, 100),
            thermalHeadroom = out[1].toInt().coerceIn(0, 100),
            thermalState = out[2].toInt().coerceIn(0, 3),
            storageHealth = out[3].toInt().coerceIn(0, 100),
            recommendedAnimScaleX100 = out[4].toInt().coerceIn(0, 100),
            actionBitmask = out[5],
        )
    }

    fun computeGameOverclock(
        ocLevel: Int,
        inGame: Boolean,
        frameScore: Int,
        memPressure: Int,
        tempCx10: Int,
        batteryPct: Int
    ): GameOverclockPlan {
        val out = LongArray(7)
        val inGameL = if (inGame) 1L else 0L
        if (isNativeLoaded) {
            nativeComputeGameOverclock(
                ocLevel.toLong(), inGameL, frameScore.toLong(),
                memPressure.toLong(), tempCx10.toLong(), batteryPct.toLong(), out
            )
        } else {
            fallbackComputeGameOverclock(
                ocLevel.toLong(), inGameL, frameScore.toLong(),
                memPressure.toLong(), tempCx10.toLong(), batteryPct.toLong(), out
            )
        }
        return GameOverclockPlan(
            targetCpuMinPct = out[0].toInt().coerceIn(25, 95),
            targetGpuTier = out[1].toInt().coerceIn(0, 2),
            targetDownscaleX100 = out[2].toInt().coerceIn(50, 100),
            shouldAutoTrimRam = out[3] == 1L,
            fixedPerfMode = out[4] == 1L,
            thermalGuardActive = out[5] == 1L,
            effectiveBoostScore = out[6].toInt().coerceIn(0, 100),
        )
    }

    private fun fallbackComputeGameOverclock(
        ocLevel: Long, inGame: Long, frameScore: Long,
        memPressure: Long, tempCx10: Long, batteryPct: Long, outCtrl: LongArray
    ): Long {
        if (outCtrl.size < 7) return 0L
        val lvl = clamp(ocLevel, 0L, 3L)
        val fs = clamp(frameScore, 0L, 100L)
        val mp = clamp(memPressure, 0L, 100L)
        val bat = clamp(batteryPct, 0L, 100L)

        var cpuFloor = 30L
        var gpuTier = 0L
        var fixedPerf = 0L
        when (lvl) {
            1L -> {
                cpuFloor = 55L; gpuTier = 1L; fixedPerf = if (inGame == 1L) 1L else 0L
            }
            2L -> {
                cpuFloor = if (inGame == 1L) 78L else 60L
                gpuTier = if (inGame == 1L) 2L else 1L
                fixedPerf = if (inGame == 1L) 1L else 0L
            }
            3L -> {
                cpuFloor = if (inGame == 1L) 92L else 70L
                gpuTier = 2L
                fixedPerf = 1L
            }
        }
        if (inGame == 1L && lvl > 0L && fs < 85L) {
            cpuFloor = clamp(cpuFloor + 8L, 30L, 95L)
        }
        var thermGuard = 0L
        when {
            tempCx10 >= 450L -> {
                cpuFloor = 40L; gpuTier = 0L; fixedPerf = 0L; thermGuard = 1L
            }
            tempCx10 >= 425L -> {
                cpuFloor = clamp(cpuFloor - 22L, 45L, 70L)
                if (gpuTier > 1L) gpuTier = 1L
                fixedPerf = 0L; thermGuard = 1L
            }
            tempCx10 >= 405L -> {
                cpuFloor = clamp(cpuFloor - 10L, 50L, 82L); thermGuard = 1L
            }
        }
        if (bat < 15L) {
            cpuFloor = clamp(cpuFloor, 25L, 60L)
            fixedPerf = 0L
        }
        val downscale = 100L
        val trimThresh = if (inGame == 1L) 50L else if (lvl >= 2L) 62L else 72L
        val shouldTrim = if (lvl > 0L && mp >= trimThresh) 1L else 0L
        val boostScore = if (lvl == 0L) 0L else clamp((cpuFloor * 65L) / 100L + gpuTier * 15L + fixedPerf * 10L, 0L, 100L)

        outCtrl[0] = cpuFloor; outCtrl[1] = gpuTier; outCtrl[2] = downscale
        outCtrl[3] = shouldTrim; outCtrl[4] = fixedPerf; outCtrl[5] = thermGuard
        outCtrl[6] = boostScore
        return boostScore
    }

    /**
     * Real-time FrameGen pacing, Mali-G57 adaptive flow scaling, scene-cut bypass,
     * and hysteresis FPS-drop detection powered by Nexus v3.2 (`nx3StepFrameGen`).
     */
    fun stepFrameGen(
        realFps: Float,
        targetHz: Float,
        p95FrameUs: Long,
        tempCelsius: Float,
        psiAvg10X100: Long,
        requestedMultiplier: Int,
        sceneDiffX1000: Int,
        prevDropStreak: Int,
    ): FrameGenDecision {
        val out = LongArray(8)
        val rfpsX10 = (realFps * 10f).toLong().coerceIn(0L, 1440L)
        val hzX10 = (targetHz * 10f).toLong().coerceIn(600L, 1440L)
        val tempX10 = (tempCelsius * 10f).toLong().coerceIn(0L, 1000L)
        val multReq = requestedMultiplier.toLong().coerceIn(1L, 3L)
        val sceneDiff = sceneDiffX1000.toLong().coerceIn(0L, 1000L)
        val prevStreak = prevDropStreak.toLong().coerceIn(0L, 20L)

        if (Nx3Native.isLoaded) {
            Nx3Native.nx3StepFrameGen(
                rfpsX10, hzX10, p95FrameUs.coerceAtLeast(0L), tempX10,
                psiAvg10X100, multReq, sceneDiff, prevStreak, out
            )
        } else {
            fallbackStepFrameGen(
                rfpsX10, hzX10, p95FrameUs.coerceAtLeast(0L), tempX10,
                psiAvg10X100, multReq, sceneDiff, prevStreak, out
            )
        }
        return FrameGenDecision(
            effectiveMultiplier = out[0].toInt().coerceIn(1, 3),
            targetOutputFps = (out[1].toFloat() / 10f).coerceIn(0f, 144f),
            flowScaleX100 = out[2].toInt().coerceIn(12, 25),
            fpsDropLevel = out[3].toInt().coerceIn(0, 2),
            nextDropStreak = out[4].toInt().coerceIn(0, 20),
            shouldBypass = out[5] == 1L,
            autoRecoverTrigger = out[6] == 1L,
            interpStrengthPct = out[7].toInt().coerceIn(0, 100),
        )
    }

    private fun fallbackStepFrameGen(
        realFpsX10: Long, targetHzX10: Long, p95FrameUs: Long, tempCx10: Long,
        psiX100: Long, multReq: Long, sceneDiffX1000: Long, prevDropStreak: Long, outFg: LongArray
    ): Long {
        if (outFg.size < 8) return 0L
        val hz = clamp(targetHzX10, 600L, 1440L)
        val rfps = clamp(realFpsX10, 0L, 1440L)
        val baseFps = if (hz < 600L) hz else 600L
        val dropThr = (baseFps * 82L) / 100L
        val sevThr = (baseFps * 58L) / 100L

        var dropFlag = 0L
        if (rfps > 0L && (rfps < dropThr || p95FrameUs >= 23000L)) dropFlag = 1L
        if (rfps > 0L && (rfps < sevThr || p95FrameUs >= 33000L)) dropFlag = 2L

        var streak = clamp(prevDropStreak, 0L, 20L)
        streak = if (dropFlag >= 1L) (streak + 1L).coerceAtMost(20L) else (streak - 1L).coerceAtLeast(0L)

        val recover = if (dropFlag == 2L || streak >= 2L || (dropFlag >= 1L && psiX100 >= 1200L)) 1L else 0L

        var effMult = clamp(multReq, 1L, 3L)
        var flowScale = 16L
        if (tempCx10 >= 400L) flowScale = 12L
        if (tempCx10 >= 445L && effMult > 2L) effMult = 2L

        var bypass = 0L
        var strength = 100L
        if (sceneDiffX1000 >= 260L) { bypass = 1L; strength = 0L }
        if (tempCx10 >= 465L) { bypass = 1L; effMult = 1L; strength = 0L }
        if (rfps >= hz - 30L) { bypass = 1L; effMult = 1L; strength = 0L }
        if (bypass == 0L && rfps in 1L..119L) strength = 45L
        if (bypass == 0L && sceneDiffX1000 in 140L..259L) strength = 75L

        val outFps = if (bypass == 1L) rfps else (rfps * effMult).coerceAtMost(hz)
        outFg[0] = effMult; outFg[1] = outFps; outFg[2] = flowScale; outFg[3] = dropFlag
        outFg[4] = streak; outFg[5] = bypass; outFg[6] = recover; outFg[7] = strength
        return dropFlag
    }

    fun stepContinuousDaemon(
        ocLevel: Int,
        continuousLock: Boolean,
        detectedGame: Boolean,
        memPressure: Int,
        availRamMb: Long,
        tempCx10: Int,
        elapsedSweepMs: Long,
        elapsedClockMs: Long,
        psiAvg10X100: Long = -1L,
        frameSmoothness: Int = 95
    ): ContinuousDaemonDecision {
        val out = LongArray(7)
        val cLock = if (continuousLock) 1L else 0L
        val dGame = if (detectedGame) 1L else 0L
        if (Nx3Native.isLoaded) {
            Nx3Native.nx3StepDaemon(
                ocLevel.toLong(), cLock, dGame, memPressure.toLong(),
                availRamMb, psiAvg10X100, tempCx10.toLong(), frameSmoothness.toLong(),
                elapsedSweepMs, elapsedClockMs, out
            )
        } else if (isNativeLoaded) {
            nativeStepContinuousDaemon(
                ocLevel.toLong(), cLock, dGame, memPressure.toLong(),
                availRamMb, tempCx10.toLong(), elapsedSweepMs, elapsedClockMs, out
            )
        } else {
            fallbackStepContinuousDaemon(
                ocLevel.toLong(), cLock, dGame, memPressure.toLong(),
                availRamMb, tempCx10.toLong(), elapsedSweepMs, elapsedClockMs, out
            )
        }
        return ContinuousDaemonDecision(
            nextTickMs = out[0].coerceIn(10_000L, 30_000L),
            doRamSweep = out[1] == 1L,
            doClockEnforce = out[2] == 1L,
            targetCpuFloorPct = out[3].toInt().coerceIn(30, 95),
            targetGpuTier = out[4].toInt().coerceIn(0, 2),
            activeMode = out[5].toInt().coerceIn(0, 3),
            aggressivenessScore = out[6].toInt().coerceIn(0, 100),
        )
    }

    private fun fallbackStepContinuousDaemon(
        ocLevel: Long, continuousLock: Long, detectedGame: Long,
        memPressure: Long, availRamMb: Long, tempCx10: Long,
        elapsedSweepMs: Long, elapsedClockMs: Long, outCmd: LongArray
    ): Long {
        if (outCmd.size < 7) return 0L
        val lvl = clamp(ocLevel, 0L, 3L)
        val mp = clamp(memPressure, 0L, 100L)
        val gameActive = if (continuousLock == 1L || detectedGame == 1L) 1L else 0L

        var sweepIntervalMs = 60_000L
        var memThresh = 82L
        var cpuFloor = 35L
        var gpuTier = 0L
        var nextTick = 25_000L

        if (gameActive == 1L && lvl > 0L) {
            when (lvl) {
                3L -> { sweepIntervalMs = 45_000L; memThresh = 78L; cpuFloor = 92L; gpuTier = 2L; nextTick = 20_000L }
                2L -> { sweepIntervalMs = 55_000L; memThresh = 80L; cpuFloor = 80L; gpuTier = 2L; nextTick = 22_000L }
                else -> { sweepIntervalMs = 60_000L; memThresh = 84L; cpuFloor = 60L; gpuTier = 1L; nextTick = 25_000L }
            }
        } else if (lvl > 0L) {
            sweepIntervalMs = 60_000L; memThresh = 85L; cpuFloor = 50L; gpuTier = 1L; nextTick = 30_000L
        }

        var mode = if (lvl == 0L) 0L else if (gameActive == 1L) 2L else 1L
        if (tempCx10 >= 445L) {
            cpuFloor = 40L; gpuTier = 0L; sweepIntervalMs = 90_000L; nextTick = 25_000L; mode = 3L
        } else if (tempCx10 >= 415L) {
            cpuFloor = clamp(cpuFloor - 18L, 45L, 72L)
            if (gpuTier > 1L) gpuTier = 1L
            mode = 3L
        }

        val lowRam = if (availRamMb > 0L && availRamMb < 650L) 1L else 0L
        val needSweep = if (mp >= memThresh || lowRam == 1L) 1L else 0L
        val doSweep = if (lvl > 0L && needSweep == 1L && elapsedSweepMs >= sweepIntervalMs) 1L else 0L
        val doClock = if (lvl > 0L && gameActive == 1L && elapsedClockMs >= 180_000L) 1L else 0L
        val aggr = if (lvl == 0L) 0L else clamp((cpuFloor * 60L) / 100L + gpuTier * 18L + if (gameActive == 1L) 14L else 0L, 0L, 100L)

        outCmd[0] = nextTick; outCmd[1] = doSweep; outCmd[2] = doClock
        outCmd[3] = cpuFloor; outCmd[4] = gpuTier; outCmd[5] = mode; outCmd[6] = aggr
        return aggr
    }

    /** Calls Nexus NXI 8-lane ARM64 NEON sum kernel (cpu_telemetry_sum.nxi). */
    fun nxiSum8(lanes: LongArray): Long {
        val padded = LongArray(8) { idx -> if (idx < lanes.size) lanes[idx] else 0L }
        if (isNativeLoaded) {
            val res = nxiCpuSumRaw(padded)
            if (res != null && res.isNotEmpty()) return res[0]
        }
        var sum = 0L
        for (v in padded) sum += v
        return sum
    }

    /** Calls Z3-formally-verified NXI weighted score & integrity mixer (score_mixer.nxi). */
    fun nxiScoreMix(frameScore: Long, memHealth: Long, thermHeadroom: Long, cpuStorageAvg: Long): Pair<Long, Long> {
        val input = longArrayOf(frameScore, memHealth, thermHeadroom, cpuStorageAvg)
        if (isNativeLoaded) {
            val res = nxiScoreMixerRaw(input)
            if (res != null && res.size >= 2) return res[0] to res[1]
        }
        val weighted = frameScore * 35L + memHealth * 25L + thermHeadroom * 20L + cpuStorageAvg * 20L
        val k = -7046029254386353131L // unsigned 11400714819323198485
        val digest = (weighted xor k) * k
        return weighted to digest
    }

    fun runNativeBenchmark(ringIters: Int = 200_000, pmmIters: Int = 50_000): NativeBenchmarkResult {
        var nx3Ok = false
        var nx3ProbeNs = 0L
        var nx3FrameNs = 0L
        var nx3DaemonNs = 0L
        var nx3CrcMbps = 0L
        var nx3Rfc = false
        if (Nx3Native.isLoaded) {
            try {
                val bn = LongArray(7)
                val r = Nx3Native.nx3SelfBenchmark(200L, bn)
                nx3Ok = (r == 1L && bn[4] == 1L)
                nx3ProbeNs = bn[0]
                nx3FrameNs = bn[1]
                nx3DaemonNs = bn[2]
                nx3CrcMbps = bn[3]
                nx3Rfc = (bn[4] == 1L)
            } catch (_: Throwable) {
                nx3Ok = false
            }
        }
        if (isNativeLoaded) {
            val out = LongArray(8)
            val ok = nativeRunBenchmark(ringIters, pmmIters, out)
            return NativeBenchmarkResult(
                allPassed = ok && out[0] == 1L && (!Nx3Native.isLoaded || nx3Ok),
                ringKopsPerSec = out[1],
                pmmKopsPerSec = out[2],
                nx2LatencyNs = out[3],
                nxiCpuSumValue = out[4],
                nxiMixerScore = out[5],
                nxiMixerHashPassed = out[6] == 1L,
                totalBenchUs = out[7],
                nativeEngineActive = true,
                nx3EngineActive = Nx3Native.isLoaded,
                nx3ProbeNs = nx3ProbeNs,
                nx3SimdFrameNs = nx3FrameNs,
                nx3DaemonNs = nx3DaemonNs,
                nx3CrcMbps = nx3CrcMbps,
                nx3RfcPassed = nx3Rfc,
            )
        }
        val t0 = System.nanoTime()
        val sum = nxiSum8(longArrayOf(10, 20, 30, 40, 50, 60, 70, 80))
        val (mixScore, mixDigest) = nxiScoreMix(95, 82, 90, 88)
        val k = 11400714819323198485UL
        val expectedDigest = ((8935UL xor k) * k).toLong()
        val dtUs = ((System.nanoTime() - t0) / 1000L).coerceAtLeast(1L)
        return NativeBenchmarkResult(
            allPassed = (sum == 360L && mixScore == 8935L && mixDigest == expectedDigest),
            ringKopsPerSec = 0L,
            pmmKopsPerSec = 0L,
            nx2LatencyNs = 0L,
            nxiCpuSumValue = sum,
            nxiMixerScore = mixScore,
            nxiMixerHashPassed = mixDigest == expectedDigest,
            totalBenchUs = dtUs,
            nativeEngineActive = false,
            nx3EngineActive = Nx3Native.isLoaded,
            nx3ProbeNs = nx3ProbeNs,
            nx3SimdFrameNs = nx3FrameNs,
            nx3DaemonNs = nx3DaemonNs,
            nx3CrcMbps = nx3CrcMbps,
            nx3RfcPassed = nx3Rfc,
        )
    }

    fun trimNativeHeap(): Boolean {
        return if (isNativeLoaded) nativeTrimHeap() else true
    }

    private fun parseFrameStats(out: LongArray): FrameAnalysis {
        return FrameAnalysis(
            validFrames = out[0],
            avgFrameUs = out[1],
            maxFrameUs = out[2],
            jankCount = out[3],
            freezeCount = out[4],
            smoothnessScore = out[5].toInt().coerceIn(0, 100),
            effectiveFps = out[6] / 10f,
            avgJitterUs = out[7],
        )
    }

    private fun clamp(v: Long, lo: Long, hi: Long): Long = v.coerceIn(lo, hi)

    private fun fallbackAnalyzeFrames(frameUs: LongArray, budgetUs: Long, outStats: LongArray): Long {
        val safeBudget = if (budgetUs <= 1000L) 16667L else budgetUs
        if (frameUs.isEmpty() || outStats.size < 8) {
            if (outStats.size >= 8) {
                outStats[0] = 0L
                outStats[1] = safeBudget
                outStats[2] = safeBudget
                outStats[3] = 0L
                outStats[4] = 0L
                outStats[5] = 100L
                outStats[6] = 10_000_000L / safeBudget
                outStats[7] = 0L
            }
            return 100L
        }
        var totalUs = 0L
        var validCnt = 0L
        var maxUs = 0L
        var jankCnt = 0L
        var freezeCnt = 0L
        var jitterSum = 0L
        var prevUs = 0L
        var hasPrev = false
        val jankThresh = safeBudget + 2500L
        val freezeThresh = safeBudget * 2L
        for (dt in frameUs) {
            if (dt > 0L) {
                val c = clamp(dt, 1000L, 500_000L)
                totalUs += c
                validCnt++
                if (c > maxUs) maxUs = c
                if (c > jankThresh) jankCnt++
                if (c > freezeThresh) freezeCnt++
                if (hasPrev) jitterSum += abs(c - prevUs)
                prevUs = c
                hasPrev = true
            }
        }
        if (validCnt <= 0L) {
            outStats[0] = 0L; outStats[1] = safeBudget; outStats[2] = safeBudget
            outStats[3] = 0L; outStats[4] = 0L; outStats[5] = 100L
            outStats[6] = 10_000_000L / safeBudget; outStats[7] = 0L
            return 100L
        }
        val avgUs = totalUs / validCnt
        val jitterDenom = if (validCnt > 1L) validCnt - 1L else 1L
        val avgJitter = jitterSum / jitterDenom
        val safeAvg = if (avgUs <= 1000L) 1000L else avgUs
        val maxFpsX10 = (10_000_000L / safeBudget) + 5L
        val effFpsX10 = clamp(10_000_000L / safeAvg, 10L, maxFpsX10)
        val jankPen = clamp((jankCnt * 90L) / validCnt, 0L, 45L)
        val freezePen = clamp((freezeCnt * 150L) / validCnt, 0L, 30L)
        val jitterPen = clamp((avgJitter * 25L) / safeBudget, 0L, 25L)
        val score = clamp(100L - (jankPen + freezePen + jitterPen), 0L, 100L)
        outStats[0] = validCnt; outStats[1] = avgUs; outStats[2] = maxUs
        outStats[3] = jankCnt; outStats[4] = freezeCnt; outStats[5] = score
        outStats[6] = effFpsX10; outStats[7] = avgJitter
        return score
    }

    private fun fallbackClassifyMemory(
        totalKb: Long, availKb: Long, cachedKb: Long,
        swapTotalKb: Long, swapFreeKb: Long, lowMemThreshKb: Long, outMetrics: LongArray
    ): Long {
        if (totalKb <= 0L || outMetrics.size < 5) return 0L
        val safeAvail = clamp(availKb, 0L, totalKb)
        val safeCached = clamp(cachedKb, 0L, totalKb)
        val usedKb = totalKb - safeAvail
        val ramUsedPct = clamp((usedKb * 100L) / totalKb, 0L, 100L)
        val effFreeKb = clamp(safeAvail + (safeCached * 40L) / 100L, 0L, totalKb)
        val headroomPct = clamp((effFreeKb * 100L) / totalKb, 0L, 100L)
        var swapPct = 0L
        if (swapTotalKb > 0L) {
            val safeSwapFree = clamp(swapFreeKb, 0L, swapTotalKb)
            swapPct = clamp(((swapTotalKb - safeSwapFree) * 100L) / swapTotalKb, 0L, 100L)
        }
        var lmkdPen = 0L
        if (lowMemThreshKb > 0L) {
            val warnZone = lowMemThreshKb * 2L
            if (safeAvail < warnZone) {
                lmkdPen = clamp(((warnZone - safeAvail) * 25L) / warnZone, 0L, 25L)
            }
        }
        val pressure = clamp((ramUsedPct * 65L) / 100L + (swapPct * 20L) / 100L + lmkdPen, 0L, 100L)
        val action = when {
            pressure >= 78L -> 3L
            pressure >= 60L -> 2L
            pressure >= 42L -> 1L
            else -> 0L
        }
        outMetrics[0] = ramUsedPct; outMetrics[1] = headroomPct
        outMetrics[2] = swapPct; outMetrics[3] = pressure; outMetrics[4] = action
        return pressure
    }

    private fun fallbackEvaluateHealth(
        frameScore: Long, memPressure: Long, cpuLoadPct: Long,
        tempCx10: Long, prevTempCx10: Long, storageFreePct: Long, animScaleX100: Long, outPlan: LongArray
    ): Long {
        if (outPlan.size < 6) return 0L
        val fs = clamp(frameScore, 0L, 100L)
        val mp = clamp(memPressure, 0L, 100L)
        val cpu = clamp(cpuLoadPct, 0L, 100L)
        val sf = clamp(storageFreePct, 0L, 100L)
        val deltaT = tempCx10 - prevTempCx10
        val risePen = if (deltaT > 5L) clamp((deltaT - 5L) * 2L, 0L, 15L) else 0L
        val overCool = if (tempCx10 > 300L) tempCx10 - 300L else 0L
        val thermHeadroom = clamp((100L - (overCool * 100L) / 180L) - risePen, 0L, 100L)
        val thermState = when {
            tempCx10 >= 430L -> 3L
            tempCx10 >= 395L -> 2L
            tempCx10 >= 360L -> 1L
            else -> 0L
        }
        val storageHealth = if (sf >= 25L) 100L else clamp(sf * 4L, 0L, 100L)
        val memHealth = 100L - mp
        val cpuHealth = 100L - (cpu * 85L) / 100L
        val overall = clamp((fs * 35L + memHealth * 25L + thermHeadroom * 20L + cpuHealth * 10L + storageHealth * 10L) / 100L, 0L, 100L)
        var mask = 0L
        if (mp >= 55L) mask = mask or 1L
        if (mp >= 40L || sf < 20L) mask = mask or 2L
        if (animScaleX100 > 50L) mask = mask or 4L
        if (thermState >= 2L) mask = mask or 8L
        if (sf < 15L) mask = mask or 16L
        outPlan[0] = overall; outPlan[1] = thermHeadroom; outPlan[2] = thermState
        outPlan[3] = storageHealth; outPlan[4] = 50L; outPlan[5] = mask
        return overall
    }

    /**
     * Pure Zero-Effect Always-On Adaptive Frame Slot Planner compiled from Nexus v3.3 (`nx3FrameSlots`).
     * Supports 0=Auto Smooth (2..6x continuous up to display Hz, ZERO low-FPS cutoff!), 2=2x, 3=3x.
     */
    fun planFrameSlots(
        realFps: Float,
        targetHz: Float,
        requestedMode: Int,
        submissionUs: Long,
        thermalStatus: Int,
    ): Int {
        val fps10 = (realFps * 10f).toLong().coerceIn(0L, 2400L)
        val hz10 = (targetHz * 10f).toLong().coerceIn(600L, 2400L)
        val req = requestedMode.toLong().coerceIn(0L, 6L)
        val cost = submissionUs.coerceIn(0L, 1_000_000L)
        val therm = thermalStatus.toLong().coerceIn(0L, 3L)

        if (Nx3Native.isLoaded) {
            try {
                return Nx3Native.nx3FrameSlots(fps10, hz10, req, cost, therm).toInt().coerceIn(1, 6)
            } catch (_: Throwable) {
            }
        }
        // Exact JVM mirror of nx3FrameSlots
        var slots = if (req == 0L || req >= 4L) {
            val safeFps = maxOf(fps10, 50L)
            val need = (hz10 + safeFps - 1L) / safeFps
            val cap = if (req == 4L) 4L else 6L
            minOf(clamp(need, 2L, 6L), cap)
        } else {
            clamp(req, 1L, 3L)
        }
        if (therm >= 2L || cost > 7500L) slots = minOf(slots, 3L)
        if (cost > 11000L) slots = minOf(slots, 2L)
        if (therm >= 3L || fps10 * 100L >= hz10 * 94L) slots = 1L
        return slots.toInt().coerceIn(1, 6)
    }
}
