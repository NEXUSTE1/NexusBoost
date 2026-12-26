package com.nexus.androidoptimizer

import com.nexus.androidoptimizer.nexus.NexusNative
import com.nexus.androidoptimizer.system.AppUpdater
import com.nexus.androidoptimizer.system.OverclockTier
import com.nexus.androidoptimizer.system.PerformanceMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NexusEngineUnitTest {

    @Test
    fun frameAnalyzerHandlesSmooth60Hz() {
        val smoothFrames = LongArray(60) { 16_600L }
        val res = NexusNative.analyzeFrames(smoothFrames, 16_667L)
        assertEquals(60L, res.validFrames)
        assertEquals(0L, res.jankCount)
        assertEquals(0L, res.freezeCount)
        assertEquals(100, res.smoothnessScore)
        assertTrue(res.effectiveFps in 59.0f..61.0f)
    }

    @Test
    fun frameAnalyzerDetectsJankAndFreezes() {
        val janky = longArrayOf(16_600, 38_000, 16_700, 45_000, 22_000, 16_600)
        val res = NexusNative.analyzeFrames(janky, 16_667L)
        assertEquals(6L, res.validFrames)
        assertEquals(3L, res.jankCount)
        assertEquals(2L, res.freezeCount)
        assertTrue(res.smoothnessScore < 70)
    }

    @Test
    fun frameAnalyzerGuardsEmptyAndZeroBudgetSafely() {
        val empty = NexusNative.analyzeFrames(LongArray(0), 0L)
        assertEquals(0L, empty.validFrames)
        assertEquals(100, empty.smoothnessScore)
    }

    @Test
    fun memoryPressureClassifiesOptimalVsCritical() {
        val opt = NexusNative.classifyMemory(
            totalKb = 8_000_000L,
            availKb = 5_200_000L,
            cachedKb = 1_400_000L,
            swapTotalKb = 2_000_000L,
            swapFreeKb = 1_900_000L,
            lowMemThreshKb = 250_000L
        )
        assertEquals(0, opt.actionLevel)
        assertTrue(opt.compositePressure < 40)

        val crit = NexusNative.classifyMemory(
            totalKb = 8_000_000L,
            availKb = 350_000L,
            cachedKb = 200_000L,
            swapTotalKb = 4_000_000L,
            swapFreeKb = 200_000L,
            lowMemThreshKb = 300_000L
        )
        assertEquals(3, crit.actionLevel)
        assertTrue(crit.compositePressure >= 78)
    }

    @Test
    fun memoryPressureHandlesZeroTotalRamWithoutDivisionByZero() {
        val zero = NexusNative.classifyMemory(0L, 0L, 0L, 0L, 0L, 0L)
        assertEquals(0, zero.compositePressure)
        assertEquals(0, zero.actionLevel)
    }

    @Test
    fun thermalGovernorProducesActionableBitmask() {
        val hotLowStorage = NexusNative.evaluateHealth(
            frameScore = 62,
            memPressure = 72,
            cpuLoadPct = 85,
            tempCx10 = 425,
            prevTempCx10 = 400,
            storageFreePct = 10,
            animScaleX100 = 100
        )
        assertTrue(hotLowStorage.shouldTrimRam)
        assertTrue(hotLowStorage.shouldCleanCache)
        assertTrue(hotLowStorage.shouldTuneAnimation)
        assertTrue(hotLowStorage.shouldCooldown)
        assertTrue(hotLowStorage.shouldCleanStorage)
        assertTrue(hotLowStorage.overallSmoothness < 60)

        val coolHealthy = NexusNative.evaluateHealth(
            frameScore = 98,
            memPressure = 22,
            cpuLoadPct = 15,
            tempCx10 = 310,
            prevTempCx10 = 310,
            storageFreePct = 60,
            animScaleX100 = 50
        )
        assertFalse(coolHealthy.shouldTrimRam)
        assertFalse(coolHealthy.shouldCooldown)
        assertFalse(coolHealthy.shouldCleanStorage)
        assertFalse(coolHealthy.shouldTuneAnimation)
        assertTrue(coolHealthy.overallSmoothness >= 85)
    }

    @Test
    fun gameOverclockGovernorBoostsInGameAndBacksOffWhenHot() {
        val coolGame = NexusNative.computeGameOverclock(
            ocLevel = OverclockTier.EXTREME.level,
            inGame = true,
            frameScore = 70,
            memPressure = 65,
            tempCx10 = 355,
            batteryPct = 85
        )
        assertTrue(coolGame.targetCpuMinPct >= 90)
        assertEquals(2, coolGame.targetGpuTier)
        assertEquals(100, coolGame.targetDownscaleX100)
        assertTrue(coolGame.fixedPerfMode)
        assertTrue(coolGame.shouldAutoTrimRam)
        assertFalse(coolGame.thermalGuardActive)

        val overheating = NexusNative.computeGameOverclock(
            ocLevel = OverclockTier.EXTREME.level,
            inGame = true,
            frameScore = 65,
            memPressure = 70,
            tempCx10 = 455,
            batteryPct = 85
        )
        assertTrue(overheating.thermalGuardActive)
        assertEquals(40, overheating.targetCpuMinPct)
        assertEquals(0, overheating.targetGpuTier)
        assertFalse(overheating.fixedPerfMode)

        val lowBat = NexusNative.computeGameOverclock(
            ocLevel = OverclockTier.EXTREME.level,
            inGame = true,
            frameScore = 70,
            memPressure = 40,
            tempCx10 = 340,
            batteryPct = 10
        )
        assertTrue(lowBat.targetCpuMinPct <= 60)
        assertFalse(lowBat.fixedPerfMode)
    }

    @Test
    fun continuousDaemonRunsZeroOverheadAndSweepsOnlyWhenRamTight() {
        // Zero-overhead during gameplay: normal RAM (2400MB, pressure 45%) does NOT trigger spam sweeps!
        val quiet = NexusNative.stepContinuousDaemon(
            ocLevel = OverclockTier.EXTREME.level,
            continuousLock = true,
            detectedGame = false,
            memPressure = 45,
            availRamMb = 2400L,
            tempCx10 = 360,
            elapsedSweepMs = 50_000L,
            elapsedClockMs = 20_000L
        )
        assertEquals(2, quiet.activeMode)
        assertFalse(quiet.doRamSweep)
        assertFalse(quiet.doClockEnforce)
        assertEquals(20_000L, quiet.nextTickMs)

        // When RAM is genuinely low (<650MB) & cooldown elapsed, sweep triggers + clock refreshes at >=180s
        val tight = NexusNative.stepContinuousDaemon(
            ocLevel = OverclockTier.EXTREME.level,
            continuousLock = true,
            detectedGame = false,
            memPressure = 82,
            availRamMb = 500L,
            tempCx10 = 360,
            elapsedSweepMs = 50_000L,
            elapsedClockMs = 190_000L
        )
        assertEquals(2, tight.activeMode)
        assertTrue(tight.doRamSweep)
        assertTrue(tight.doClockEnforce)

        // When overheating (>= 44.5C), Nexus NX2 backs off smoothly to ThermalThrottleGuard (mode 3)
        val hot = NexusNative.stepContinuousDaemon(
            ocLevel = OverclockTier.EXTREME.level,
            continuousLock = true,
            detectedGame = false,
            memPressure = 60,
            availRamMb = 2000L,
            tempCx10 = 450,
            elapsedSweepMs = 50_000L,
            elapsedClockMs = 12_000L
        )
        assertEquals(3, hot.activeMode)
        assertEquals(40, hot.targetCpuFloorPct)
        assertEquals(0, hot.targetGpuTier)
        assertFalse(hot.doRamSweep)
    }

    @Test
    fun appUpdaterComparesSemverCorrectly() {
        assertTrue(AppUpdater.compareVersions("2.3.0", "2.2.0") > 0)
        assertTrue(AppUpdater.compareVersions("v2.2.1", "2.2.0") > 0)
        assertEquals(0, AppUpdater.compareVersions("v2.2.0", "2.2.0"))
        assertTrue(AppUpdater.compareVersions("2.1.1", "2.2.0") < 0)
    }

    @Test
    fun nxiKernelsMatchZ3VerifiedReferenceVectors() {
        assertEquals(360L, NexusNative.nxiSum8(longArrayOf(10, 20, 30, 40, 50, 60, 70, 80)))
        val (weighted, _) = NexusNative.nxiScoreMix(95, 82, 90, 88)
        assertEquals(8935L, weighted)
        val bench = NexusNative.runNativeBenchmark(1000, 500)
        assertTrue(bench.allPassed)
        assertTrue(bench.nxiMixerHashPassed)
    }

    @Test
    fun ringBufferPushAndDrainNeverThrows() {
        NexusNative.resetFrameRing()
        assertFalse(NexusNative.pushFrameDurationUs(-100L))
        assertFalse(NexusNative.pushFrameDurationUs(0L))
        for (i in 0 until 45) {
            assertTrue(NexusNative.pushFrameDurationUs(16_600L))
        }
        val stats = NexusNative.drainAndAnalyzeFrames(16_667L)
        assertEquals(45L, stats.validFrames)
        assertEquals(100, stats.smoothnessScore)
        assertEquals(45, NexusNative.snapshotFrames(90).size)
    }

    @Test
    fun surfaceFlingerFpsAnalyzerMeasuresRealGameFpsAndFiltersSentinels() {
        // 1. Smooth 60 FPS timestamps (16.667 ms apart) + SurfaceFlinger INT64_MAX sentinel & zero noise
        val base = 10_000_000_000L
        val smoothTs = LongArray(22) { idx ->
            when (idx) {
                0 -> 0L
                21 -> Long.MAX_VALUE
                else -> base + (idx - 1) * 16_667_000L
            }
        }
        val smooth = NexusNative.analyzeSurfaceFlingerFps(smoothTs, 16_667L)
        assertEquals(19L, smooth.validIntervals)
        assertTrue(smooth.realFps in 59.0f..61.0f)
        assertEquals(0L, smooth.jankFrames)
        assertTrue(smooth.gameSmoothnessScore >= 95)

        // 2. Heavy Roblox physics lag (~13.0 FPS = ~76.9 ms per frame) with spikes
        val lagTs = LongArray(15) { i -> base + i * 76_900_000L }
        val lag = NexusNative.analyzeSurfaceFlingerFps(lagTs, 16_667L)
        assertEquals(14L, lag.validIntervals)
        assertTrue("Expected ~13 FPS, got ${lag.realFps}", lag.realFps in 12.5f..13.5f)
        assertEquals(14L, lag.jankFrames)
        assertTrue(lag.gameSmoothnessScore <= 25)

        // 3. Empty / single timestamp safety
        val empty = NexusNative.analyzeSurfaceFlingerFps(LongArray(0), 16_667L)
        assertEquals(0L, empty.validIntervals)
        assertEquals(0f, empty.realFps, 0.01f)
    }

    @Test
    fun performanceModeParsesUnknownIdSafely() {
        assertEquals(PerformanceMode.SMOOTH, PerformanceMode.fromId("unknown"))
        assertEquals(PerformanceMode.GAME, PerformanceMode.fromId("game"))
        assertEquals(PerformanceMode.BALANCED, PerformanceMode.fromId("balanced"))
    }

    @Test
    fun nx3BridgeAndPsiOverloadsWorkSafelyOnJvm() {
        assertTrue(NexusNative.engineInfo().contains("Nexus"))
        // On host JVM without Android Bionic .so, probeHardwareNx3 must fail closed (null) and never throw
        assertEquals(null, NexusNative.probeHardwareNx3())
        // PSI-aware overloads must execute cleanly in JVM fallback
        val mem = NexusNative.classifyMemory(
            totalKb = 8_000_000L, availKb = 2_000_000L, cachedKb = 500_000L,
            swapTotalKb = 2_000_000L, swapFreeKb = 1_000_000L, lowMemThreshKb = 250_000L,
            psiAvg10X100 = 1500L
        )
        assertTrue(mem.compositePressure in 1..100)
        val dec = NexusNative.stepContinuousDaemon(
            ocLevel = OverclockTier.EXTREME.level, continuousLock = true, detectedGame = true,
            memPressure = mem.compositePressure, availRamMb = 1900L, tempCx10 = 365,
            elapsedSweepMs = 10_000L, elapsedClockMs = 10_000L, psiAvg10X100 = 1500L, frameSmoothness = 90
        )
        assertEquals(2, dec.activeMode)
        assertTrue(AppUpdater.compareVersions("3.1.0", "3.0.0") > 0)
    }

    @Test
    fun frameGenPacerDetectsFpsDropsAndGuardsThermals() {
        // 1. Smooth 45 FPS on 90Hz with 2x FrameGen -> no drop, target 90 FPS, 1/6 flow when cool
        val smooth = NexusNative.stepFrameGen(
            realFps = 45.0f, targetHz = 90.0f, p95FrameUs = 22_000L, tempCelsius = 36.5f,
            psiAvg10X100 = 100L, requestedMultiplier = 2, sceneDiffX1000 = 35, prevDropStreak = 0
        )
        assertEquals(2, smooth.effectiveMultiplier)
        assertEquals(90.0f, smooth.targetOutputFps, 0.2f)
        assertEquals(16, smooth.flowScaleX100)
        assertFalse(smooth.shouldBypass)

        // 2. Severe FPS drop (28 FPS, p95 39ms) -> fpsDropLevel=2, autoRecoverTrigger=true!
        val drop = NexusNative.stepFrameGen(
            realFps = 28.0f, targetHz = 90.0f, p95FrameUs = 39_000L, tempCelsius = 39.5f,
            psiAvg10X100 = 900L, requestedMultiplier = 3, sceneDiffX1000 = 50, prevDropStreak = 0
        )
        assertEquals(2, drop.fpsDropLevel)
        assertTrue(drop.autoRecoverTrigger)
        assertEquals(1, drop.nextDropStreak)
        assertEquals(3, drop.effectiveMultiplier)

        // 3. Scene cut (>= 260) -> immediate bypass with strength=0 (no ghosting!)
        val cut = NexusNative.stepFrameGen(
            realFps = 38.0f, targetHz = 90.0f, p95FrameUs = 26_000L, tempCelsius = 38.0f,
            psiAvg10X100 = 200L, requestedMultiplier = 2, sceneDiffX1000 = 310, prevDropStreak = 1
        )
        assertTrue(cut.shouldBypass)
        assertEquals(0, cut.interpStrengthPct)

        // 4. Thermal critical (>= 46.5C) -> bypass=true, effMult=1, flowScale=12
        val hot = NexusNative.stepFrameGen(
            realFps = 35.0f, targetHz = 90.0f, p95FrameUs = 28_000L, tempCelsius = 47.0f,
            psiAvg10X100 = 400L, requestedMultiplier = 3, sceneDiffX1000 = 20, prevDropStreak = 0
        )
        assertTrue(hot.shouldBypass)
        assertEquals(1, hot.effectiveMultiplier)
        assertEquals(12, hot.flowScaleX100)
    }

    @Test
    fun maliBandwidthScalingPreservesEvenAspectRatio() {
        val (wFast, hFast) = com.nexus.androidoptimizer.framegen.NexusFrameGenRenderer.scaleForMaliBandwidth(2560, 1600, fastMode = true)
        assertEquals(960, wFast)
        assertEquals(600, hFast)
        assertEquals(0, wFast % 2)
        assertEquals(0, hFast % 2)

        val (wSharp, hSharp) = com.nexus.androidoptimizer.framegen.NexusFrameGenRenderer.scaleForMaliBandwidth(2560, 1600, fastMode = false)
        assertEquals(1280, wSharp)
        assertEquals(800, hSharp)
        assertEquals(0, wSharp % 2)
        assertEquals(0, hSharp % 2)

        val (wPort, hPort) = com.nexus.androidoptimizer.framegen.NexusFrameGenRenderer.scaleForMaliBandwidth(1080, 2400, fastMode = true)
        assertEquals(960, hPort)
        assertTrue(wPort in 430..434)
        assertEquals(0, wPort % 2)

        // True P95 must NOT trigger false "ตกหนัก" on 1 single stale spike out of 40 smooth frames!
        val frames = LongArray(40) { if (it == 0) 65_000L else 18_500L }
        val p95 = com.nexus.androidoptimizer.framegen.NexusFrameGenRenderer.computeTrueP95Us(frames, 16_667L)
        assertEquals(18_500L, p95)
        assertTrue(AppUpdater.compareVersions("3.6.0", "3.5.0") > 0)
    }

    @Test
    fun hardwareResolutionScalerComputesAlignedTileSizesAnd720pFloor() {
        val rawWm = """
            Physical size: 1600x2560
            Override size: 1200x1920
            Physical density: 280
            Override density: 210
        """.trimIndent()
        val parsed = com.nexus.androidoptimizer.system.GameOverclockEngine.parseWmPhysicalInfo(rawWm)
        assertEquals(Triple(1600, 2560, 280), parsed)

        // Redmi Pad 2 (1600x2560, 280 DPI): 75% -> 1200x1920, 62% -> 992x1584, 50% -> 800x1280
        val t75 = com.nexus.androidoptimizer.system.GameOverclockEngine.computeHardwareResolutionTarget(1600, 2560, 280, 75)
        assertEquals(1200, t75.width)
        assertEquals(1920, t75.height)
        assertEquals(210, t75.dpi)
        assertTrue(t75.gpuPixelReductionPct in 43..44)

        val t62 = com.nexus.androidoptimizer.system.GameOverclockEngine.computeHardwareResolutionTarget(1600, 2560, 280, 62)
        assertEquals(992, t62.width)
        assertEquals(1584, t62.height)
        assertEquals(0, t62.width % 8)
        assertEquals(0, t62.height % 8)
        assertTrue(t62.gpuPixelReductionPct in 60..62)

        val t50 = com.nexus.androidoptimizer.system.GameOverclockEngine.computeHardwareResolutionTarget(1600, 2560, 280, 50)
        assertEquals(800, t50.width)
        assertEquals(1280, t50.height)
        assertEquals(140, t50.dpi)
        assertEquals(75, t50.gpuPixelReductionPct)

        // Standard 1080x2400 phone at 50% MUST clamp safely to >= 720px short edge (never breaks SystemUI!)
        val tPhone = com.nexus.androidoptimizer.system.GameOverclockEngine.computeHardwareResolutionTarget(1080, 2400, 420, 50)
        assertTrue(minOf(tPhone.width, tPhone.height) >= 720)
        assertEquals(0, tPhone.width % 8)
        assertEquals(0, tPhone.height % 8)

        // 100% preserves exact native physical values with 0% pixel reduction
        val t100 = com.nexus.androidoptimizer.system.GameOverclockEngine.computeHardwareResolutionTarget(1600, 2560, 280, 100)
        assertEquals(1600, t100.width)
        assertEquals(2560, t100.height)
        assertEquals(280, t100.dpi)
        assertEquals(0, t100.gpuPixelReductionPct)
    }

    @Test
    fun timeBasedMonotonicPacerPreventsShakeAndRedundantDraws() {
        val intervalNs = 40_000_000L
        val t0 = com.nexus.androidoptimizer.framegen.NexusFrameGenRenderer.computePacedSlot(
            elapsedNs = 0L, emaIntervalNs = intervalNs, activeSlots = 2, lastPresentedSlot = 0
        )
        assertEquals(1, t0.slot)
        assertEquals(0.5f, t0.alpha, 0.01f)
        assertFalse(t0.isCleanReal)
        assertTrue(t0.shouldDraw)

        val t11 = com.nexus.androidoptimizer.framegen.NexusFrameGenRenderer.computePacedSlot(
            elapsedNs = 11_100_000L, emaIntervalNs = intervalNs, activeSlots = 2, lastPresentedSlot = t0.slot
        )
        assertEquals(1, t11.slot)
        assertFalse(t11.shouldDraw)

        val t22 = com.nexus.androidoptimizer.framegen.NexusFrameGenRenderer.computePacedSlot(
            elapsedNs = 22_200_000L, emaIntervalNs = intervalNs, activeSlots = 2, lastPresentedSlot = t11.slot
        )
        assertEquals(2, t22.slot)
        assertEquals(1.0f, t22.alpha, 0.01f)
        assertTrue(t22.isCleanReal)
        assertTrue(t22.shouldDraw)

        val t33 = com.nexus.androidoptimizer.framegen.NexusFrameGenRenderer.computePacedSlot(
            elapsedNs = 33_300_000L, emaIntervalNs = intervalNs, activeSlots = 2, lastPresentedSlot = t22.slot
        )
        assertEquals(2, t33.slot)
        assertFalse(t33.shouldDraw)

        // 30 FPS game (33.3ms) on 90Hz with 3x FrameGen -> clean 11.1ms / 11.1ms / 11.1ms progression!
        val iv30 = 33_333_333L
        val s1 = com.nexus.androidoptimizer.framegen.NexusFrameGenRenderer.computePacedSlot(0L, iv30, 3, 0)
        val s2 = com.nexus.androidoptimizer.framegen.NexusFrameGenRenderer.computePacedSlot(11_111_000L, iv30, 3, s1.slot)
        val s3 = com.nexus.androidoptimizer.framegen.NexusFrameGenRenderer.computePacedSlot(22_222_000L, iv30, 3, s2.slot)
        assertEquals(1, s1.slot); assertTrue(s1.shouldDraw)
        assertEquals(2, s2.slot); assertTrue(s2.shouldDraw)
        assertEquals(3, s3.slot); assertTrue(s3.shouldDraw); assertTrue(s3.isCleanReal)
    }

    @Test
    fun alwaysOnFrameSlotPlannerHasZeroLowFpsCutoffAndSmooths10Fps() {
        // 1. Always-On Auto (0): 5 FPS and 10 FPS on 90Hz MUST stay active at 6x (NEVER drop to 1!)
        assertEquals(6, NexusNative.planFrameSlots(5.0f, 90.0f, 0, 2500L, 0))
        assertEquals(6, NexusNative.planFrameSlots(10.0f, 90.0f, 0, 2500L, 0))
        // 2. Always-On Auto (0): 30 FPS on 90Hz -> 3x (90 FPS); 45 FPS -> 2x (90 FPS)
        assertEquals(3, NexusNative.planFrameSlots(30.0f, 90.0f, 0, 2500L, 0))
        assertEquals(2, NexusNative.planFrameSlots(45.0f, 90.0f, 0, 2500L, 0))
        // 3. Fixed 2x at 8 FPS -> STILL 2x (zero low-FPS cutoff!)
        assertEquals(2, NexusNative.planFrameSlots(8.0f, 90.0f, 2, 2000L, 0))
        // 4. Already maxed >=94% display Hz (86 FPS on 90Hz) -> 1
        assertEquals(1, NexusNative.planFrameSlots(86.0f, 90.0f, 0, 2000L, 0))
        // 5. Thermal emergency -> 1
        assertEquals(1, NexusNative.planFrameSlots(25.0f, 90.0f, 0, 2000L, 3))
        // 6. Continuous 6-slot pacer at 10 FPS (100ms interval) advances monotonically every ~16.7ms!
        var prev = 0
        for (k in 0 until 6) {
            val r = com.nexus.androidoptimizer.framegen.NexusFrameGenRenderer.computePacedSlot(
                elapsedNs = k * 16_666_667L,
                emaIntervalNs = 100_000_000L,
                activeSlots = 6,
                lastPresentedSlot = prev,
            )
            assertEquals(k + 1, r.slot)
            assertTrue(r.shouldDraw)
            prev = r.slot
        }
    }
}
