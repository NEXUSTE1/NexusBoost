package com.nexus.androidoptimizer.ui

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.nexus.androidoptimizer.framegen.FrameGenLiveState
import com.nexus.androidoptimizer.framegen.FrameGenStateHolder
import com.nexus.androidoptimizer.framegen.NexusFrameGenService
import com.nexus.androidoptimizer.nexus.FrameAnalysis
import com.nexus.androidoptimizer.nexus.GameOverclockPlan
import com.nexus.androidoptimizer.nexus.MemoryPressureResult
import com.nexus.androidoptimizer.nexus.NativeBenchmarkResult
import com.nexus.androidoptimizer.nexus.NexusNative
import com.nexus.androidoptimizer.nexus.SurfaceFlingerFpsResult
import com.nexus.androidoptimizer.nexus.SystemHealthPlan
import com.nexus.androidoptimizer.system.AndroidOptimizerEngine
import com.nexus.androidoptimizer.system.AppUpdater
import com.nexus.androidoptimizer.system.AutoBoostLiveStatus
import com.nexus.androidoptimizer.system.BoostReport
import com.nexus.androidoptimizer.system.DeviceTelemetry
import com.nexus.androidoptimizer.system.GameAppItem
import com.nexus.androidoptimizer.system.GameOverclockEngine
import com.nexus.androidoptimizer.system.ManagedAppInfo
import com.nexus.androidoptimizer.system.NexusAutoBoostService
import com.nexus.androidoptimizer.system.OverclockApplyResult
import com.nexus.androidoptimizer.system.OverclockTier
import com.nexus.androidoptimizer.system.PerformanceMode
import com.nexus.androidoptimizer.system.PrivilegeStatus
import com.nexus.androidoptimizer.system.ReleaseUpdateInfo
import com.nexus.androidoptimizer.system.ShizukuBridge
import com.nexus.androidoptimizer.system.ShizukuStatus
import com.nexus.androidoptimizer.system.SystemTelemetryReader
import com.nexus.androidoptimizer.system.TweakActionResult
import com.nexus.androidoptimizer.system.UpdateCheckOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class OptimizerUiState(
    val telemetry: DeviceTelemetry? = null,
    val frameAnalysis: FrameAnalysis = FrameAnalysis(0, 16667, 16667, 0, 0, 100, 60f, 0),
    val frameHistoryUs: LongArray = LongArray(0),
    val realGameFps: SurfaceFlingerFpsResult? = null,
    val realGameFpsLayer: String? = null,
    val memoryPressure: MemoryPressureResult = MemoryPressureResult(0, 100, 0, 0, 0),
    val healthPlan: SystemHealthPlan = SystemHealthPlan(100, 100, 0, 100, 50, 0L),
    val overclockPlan: GameOverclockPlan = GameOverclockPlan(78, 2, 85, false, true, false, 90),
    val selectedMode: PerformanceMode = PerformanceMode.SMOOTH,
    val autoBoostEnabled: Boolean = false,
    val continuousGameOcLock: Boolean = true,
    val autoStartOnBoot: Boolean = true,
    val autoBoostLive: AutoBoostLiveStatus = AutoBoostLiveStatus(),
    val frameGenLive: FrameGenLiveState = FrameGenLiveState(),
    val frameGenMultiplier: Int = 2,
    val frameGenFastFlow: Boolean = false,
    val floatingHudEnabled: Boolean = false,
    val hardwareResScalePct: Int = 75,
    val hardwareResApplied: Boolean = false,
    val selectedOcTier: OverclockTier = OverclockTier.OVERCLOCK,
    val customDownscaleX100: Int = 100,
    val shizukuStatus: ShizukuStatus = ShizukuStatus.NOT_INSTALLED,
    val shizukuFeedbackMsg: String = "",
    val isOptimizingGamePkg: String? = null,
    val hasUsageStatsAccess: Boolean = false,
    val installedGames: List<GameAppItem> = emptyList(),
    val lastOcResult: OverclockApplyResult? = null,
    val isApplyingOc: Boolean = false,
    val isBoosting: Boolean = false,
    val lastBoostReport: BoostReport? = null,
    val managedApps: List<ManagedAppInfo> = emptyList(),
    val isLoadingApps: Boolean = false,
    val privilegeStatus: PrivilegeStatus? = null,
    val lastTweakResult: TweakActionResult? = null,
    val isBenchmarking: Boolean = false,
    val benchmarkResult: NativeBenchmarkResult? = null,
    val engineInfo: String = NexusNative.engineInfo(),
    val verificationReportJson: String = "",
    val selectedSourceFile: String = "surfaceflinger_fps.nx2",
    val selectedSourceCode: String = "",
    // In-App OTA Updater state
    val isCheckingUpdate: Boolean = false,
    val updateInfo: ReleaseUpdateInfo? = null,
    val updateStatusMsg: String = "",
    val isDownloadingUpdate: Boolean = false,
    val downloadProgressPct: Int = 0,
    val downloadedApkFile: File? = null,
)

class OptimizerViewModel(application: Application) : AndroidViewModel(application) {

    private val telemetryReader = SystemTelemetryReader(application)
    val optimizerEngine = AndroidOptimizerEngine(application)
    val ocEngine = GameOverclockEngine(application)
    val appUpdater = AppUpdater(application)

    private val _uiState = MutableStateFlow(
        OptimizerUiState(
            selectedMode = optimizerEngine.getSelectedMode(),
            autoBoostEnabled = ocEngine.isAutoBoostEnabled(),
            continuousGameOcLock = ocEngine.isContinuousGameOcLock(),
            autoStartOnBoot = ocEngine.isAutoStartOnBoot(),
            frameGenMultiplier = FrameGenStateHolder.getPreferredMultiplier(application),
            frameGenFastFlow = FrameGenStateHolder.isFastFlowMode(application),
            floatingHudEnabled = FrameGenStateHolder.isFloatingHudEnabled(application),
            hardwareResScalePct = ocEngine.getHardwareResScalePct(),
            hardwareResApplied = ocEngine.isHardwareResApplied(),
            selectedOcTier = ocEngine.getOverclockTier(),
            customDownscaleX100 = ocEngine.getCustomDownscaleX100(),
            shizukuStatus = ShizukuBridge.status.value,
            hasUsageStatsAccess = ocEngine.hasUsageStatsPermission(),
        )
    )
    val uiState: StateFlow<OptimizerUiState> = _uiState.asStateFlow()

    private var telemetryJob: Job? = null
    private var prevTempCx10: Int = 330
    private var lastSurfaceFlingerPollMs: Long = 0L

    init {
        ShizukuBridge.init(application)
        viewModelScope.launch {
            NexusAutoBoostService.liveStatus.collect { live ->
                _uiState.update {
                    it.copy(
                        autoBoostLive = live,
                        autoBoostEnabled = ocEngine.isAutoBoostEnabled() || live.running,
                        hardwareResScalePct = ocEngine.getHardwareResScalePct(),
                        hardwareResApplied = ocEngine.isHardwareResApplied(),
                    )
                }
            }
        }
        viewModelScope.launch {
            FrameGenStateHolder.liveState.collect { fg ->
                _uiState.update {
                    it.copy(
                        frameGenLive = fg,
                        floatingHudEnabled = FrameGenStateHolder.isFloatingHudEnabled(getApplication()),
                    )
                }
            }
        }
        viewModelScope.launch {
            ShizukuBridge.status.collect { st ->
                _uiState.update { it.copy(shizukuStatus = st) }
                refreshPrivileges()
            }
        }
        refreshPrivileges()
        loadManagedApps()
        loadInstalledGames()
        loadNexusAssetMetadata()
        loadNexusSource("surfaceflinger_fps.nx2")
        // Sync running state if user left Auto-Boost ON
        if (ocEngine.isAutoBoostEnabled() && !NexusAutoBoostService.liveStatus.value.running) {
            try {
                NexusAutoBoostService.start(application)
            } catch (_: Throwable) {
            }
        }
    }

    fun selectFrameGenMultiplier(mult: Int) {
        val safe = when (mult) {
            0, 2, 3 -> mult
            else -> 2
        }
        val app = getApplication<Application>()
        FrameGenStateHolder.setPreferredMultiplier(app, safe)
        _uiState.update { it.copy(frameGenMultiplier = safe) }
        NexusFrameGenService.updateLiveOptions(app, safe, _uiState.value.frameGenFastFlow)
    }

    fun selectFrameGenFastFlow(fast: Boolean) {
        val app = getApplication<Application>()
        FrameGenStateHolder.setFastFlowMode(app, fast)
        _uiState.update { it.copy(frameGenFastFlow = fast) }
        NexusFrameGenService.updateLiveOptions(app, _uiState.value.frameGenMultiplier, fast)
    }

    fun selectHardwareResScale(pct: Int) {
        ocEngine.setHardwareResScalePct(pct)
        _uiState.update { it.copy(hardwareResScalePct = ocEngine.getHardwareResScalePct()) }
    }

    fun applyHardwareResScaleNow(pct: Int) {
        if (_uiState.value.isApplyingOc) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isApplyingOc = true,
                    shizukuFeedbackMsg = NexusLocale.t(
                        "กำลังปรับความละเอียดฮาร์ดแวร์เป็น ${pct}%...",
                        "Applying ${pct}% Hardware Display Scale..."
                    )
                )
            }
            val priv = optimizerEngine.checkPrivileges()
            val res = ocEngine.applyHardwareResolutionScale(pct, priv)
            withContext(Dispatchers.IO) { sampleOnce() }
            _uiState.update {
                it.copy(
                    isApplyingOc = false,
                    hardwareResScalePct = ocEngine.getHardwareResScalePct(),
                    hardwareResApplied = ocEngine.isHardwareResApplied(),
                    shizukuFeedbackMsg = res.messageTh,
                    lastTweakResult = res,
                )
            }
        }
    }

    fun resetHardwareResolutionNow() {
        if (_uiState.value.isApplyingOc) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isApplyingOc = true,
                    shizukuFeedbackMsg = NexusLocale.t(
                        "กำลังคืนความละเอียดหน้าจอเดิมแท้ 100% (Native 2.5K)...",
                        "Restoring 100% Native display resolution..."
                    )
                )
            }
            val priv = optimizerEngine.checkPrivileges()
            val res = ocEngine.resetHardwareResolutionNow(priv)
            withContext(Dispatchers.IO) { sampleOnce() }
            _uiState.update {
                it.copy(
                    isApplyingOc = false,
                    hardwareResScalePct = ocEngine.getHardwareResScalePct(),
                    hardwareResApplied = ocEngine.isHardwareResApplied(),
                    shizukuFeedbackMsg = res.messageTh,
                    lastTweakResult = res,
                )
            }
        }
    }

    fun setFloatingHudEnabled(enabled: Boolean) {
        val app = getApplication<Application>()
        FrameGenStateHolder.setFloatingHudEnabled(app, enabled)
        _uiState.update { it.copy(floatingHudEnabled = enabled) }
        if (enabled) {
            if (!NexusAutoBoostService.liveStatus.value.running) {
                try { NexusAutoBoostService.start(app) } catch (_: Throwable) {}
            }
            NexusFrameGenService.startFloatingHudOnly(app)
        } else {
            NexusFrameGenService.stopAll(app)
        }
    }

    /**
     * 1-Tap Hardware Max FPS Boost (RECOMMENDED #1 for Roblox & Minecraft on Mali-G57 MC2 / 2.5K):
     * 1. Stops any capture overlay so Mali GPU runs 100% for the game (0ms latency, 0% overlay load!)
     * 2. Applies selected Hardware Resolution Scale (75%=-44% GPU, 62%=-61% GPU, 50%=-75% GPU) via Shizuku
     * 3. Enables HyperOS Performance Mode (`speed_mode 1`), locks 90/120Hz, PowerHAL Fixed-Perf, Game Mode Performance
     * 4. Starts Zero-Poll Auto-Boost daemon (0% dumpsys polling unless Floating HUD is explicitly toggled ON!)
     */
    fun runZeroLagNativeBoost(enableFloatingHud: Boolean = false) {
        if (_uiState.value.isApplyingOc) return
        viewModelScope.launch {
            val app = getApplication<Application>()
            val hwScale = _uiState.value.hardwareResScalePct
            _uiState.update {
                it.copy(
                    isApplyingOc = true,
                    shizukuFeedbackMsg = NexusLocale.t(
                        "กำลังเร่งฮาร์ดแวร์เต็มสปีด (Scale ${hwScale}% + HyperOS Turbo + ล็อกจอสูงสุด)...",
                        "Applying Hardware Max FPS Boost (${hwScale}% Scale + HyperOS Turbo + Max Hz)..."
                    )
                )
            }
            // Stop FrameGen capture overlay if active so GPU is 100% free!
            if (FrameGenStateHolder.liveState.value.active) {
                try {
                    val stopFg = android.content.Intent(app, NexusFrameGenService::class.java).apply {
                        action = NexusFrameGenService.ACTION_STOP_FRAMEGEN
                    }
                    app.startService(stopFg)
                } catch (_: Throwable) {
                }
            }
            val priv = optimizerEngine.checkPrivileges()
            val snap = withContext(Dispatchers.IO) { telemetryReader.readSnapshot() }
            val boostRep = optimizerEngine.runSmartBoost(PerformanceMode.GAME)
            val nativeRes = ocEngine.applyZeroLagNativeBoostAll(
                maxDisplayHz = snap.maxSupportedRefreshHz,
                priv = priv,
                hwScalePct = hwScale,
            )

            ocEngine.setAutoBoostEnabled(true)
            if (!NexusAutoBoostService.liveStatus.value.running) {
                try { NexusAutoBoostService.start(app) } catch (_: Throwable) {}
            }
            if (enableFloatingHud) {
                FrameGenStateHolder.setFloatingHudEnabled(app, true)
                try { NexusFrameGenService.startFloatingHudOnly(app) } catch (_: Throwable) {}
            }

            withContext(Dispatchers.IO) { sampleOnce() }
            val fullMsg = buildString {
                append(nativeRes.messageTh)
                append(
                    NexusLocale.t(
                        "\n• RAM ว่างพร้อมเล่น: ${boostRep.ramAfterAvailMb} MB (+${boostRep.ramFreedMb} MB)",
                        "\n• Available RAM: ${boostRep.ramAfterAvailMb} MB (+${boostRep.ramFreedMb} MB)"
                    )
                )
            }
            _uiState.update {
                it.copy(
                    isApplyingOc = false,
                    autoBoostEnabled = true,
                    customDownscaleX100 = 100,
                    hardwareResScalePct = ocEngine.getHardwareResScalePct(),
                    hardwareResApplied = ocEngine.isHardwareResApplied(),
                    floatingHudEnabled = FrameGenStateHolder.isFloatingHudEnabled(app),
                    lastBoostReport = boostRep,
                    shizukuFeedbackMsg = fullMsg,
                    lastTweakResult = nativeRes.copy(messageTh = fullMsg),
                )
            }
        }
    }

    fun startTelemetryLoop() {
        if (telemetryJob?.isActive == true) return
        telemetryJob = viewModelScope.launch(Dispatchers.IO) {
            while (isActive) {
                sampleOnce()
                delay(1000L)
            }
        }
    }

    fun stopTelemetryLoop() {
        telemetryJob?.cancel()
        telemetryJob = null
    }

    private suspend fun sampleOnce() {
        val snap = telemetryReader.readSnapshot()
        val frameAnalysis = NexusNative.drainAndAnalyzeFrames(snap.frameBudgetUs)
        val frameHist = NexusNative.snapshotFrames(90)

        val memPressure = NexusNative.classifyMemory(
            totalKb = snap.totalRamKb,
            availKb = snap.availRamKb,
            cachedKb = snap.cachedRamKb,
            swapTotalKb = snap.swapTotalKb,
            swapFreeKb = snap.swapFreeKb,
            lowMemThreshKb = snap.lowMemThresholdKb,
        )

        // Poll SurfaceFlinger gently every 5s ONLY while app UI is open (zero gameplay lag)
        var realSf = _uiState.value.realGameFps
        var realSfLayer = _uiState.value.realGameFpsLayer
        val nowMs = System.currentTimeMillis()
        if (ShizukuBridge.isReady() && (nowMs - lastSurfaceFlingerPollMs) >= 5000L) {
            lastSurfaceFlingerPollMs = nowMs
            val targetPkg = _uiState.value.autoBoostLive.activeGamePkg
                ?: _uiState.value.installedGames.firstOrNull { it.packageName.contains("roblox", ignoreCase = true) }?.packageName
                ?: _uiState.value.installedGames.firstOrNull()?.packageName
            val sample = ShizukuBridge.sampleRealSurfaceFlingerTimestamps(targetPkg)
            if (sample != null && sample.timestampsNs.size >= 3) {
                val analyzed = NexusNative.analyzeSurfaceFlingerFps(sample.timestampsNs, snap.frameBudgetUs)
                if (analyzed.validIntervals >= 2L) {
                    realSf = analyzed
                    realSfLayer = sample.layerName
                } else {
                    realSf = null
                    realSfLayer = null
                }
            } else {
                realSf = null
                realSfLayer = null
            }
        } else if (!ShizukuBridge.isReady()) {
            realSf = null
            realSfLayer = null
        }

        val currTempCx10 = (snap.tempCelsius * 10f).toInt()
        val effectiveFrameScore = realSf?.gameSmoothnessScore ?: frameAnalysis.smoothnessScore
        val health = NexusNative.evaluateHealth(
            frameScore = effectiveFrameScore,
            memPressure = memPressure.compositePressure,
            cpuLoadPct = snap.cpuLoadPct,
            tempCx10 = currTempCx10,
            prevTempCx10 = prevTempCx10,
            storageFreePct = snap.storageFreePct,
            animScaleX100 = snap.maxAnimScaleX100,
        )
        prevTempCx10 = currTempCx10

        val ocTier = _uiState.value.selectedOcTier
        val rawOcPlan = NexusNative.computeGameOverclock(
            ocLevel = ocTier.level,
            inGame = true,
            frameScore = effectiveFrameScore,
            memPressure = memPressure.compositePressure,
            tempCx10 = currTempCx10,
            batteryPct = snap.batteryPct,
        )
        val resolvedDownscale = ocEngine.resolveDownscaleX100(rawOcPlan)
        val ocPlan = rawOcPlan.copy(targetDownscaleX100 = resolvedDownscale)

        _uiState.update {
            it.copy(
                telemetry = snap,
                frameAnalysis = frameAnalysis,
                frameHistoryUs = frameHist,
                realGameFps = realSf,
                realGameFpsLayer = realSfLayer,
                memoryPressure = memPressure,
                healthPlan = health,
                overclockPlan = ocPlan,
                hasUsageStatsAccess = ocEngine.hasUsageStatsPermission(),
            )
        }
    }

    fun connectShizuku(context: Context) {
        val msg = ShizukuBridge.requestPermissionOrOpenShizuku(context)
        _uiState.update { it.copy(shizukuFeedbackMsg = msg) }
        refreshShizukuState()
    }

    fun refreshShizukuState() {
        val st = ShizukuBridge.refreshState(autoBind = true, forceRetry = true)
        _uiState.update { it.copy(shizukuStatus = st) }
        refreshPrivileges()
        if (st.isReady) {
            viewModelScope.launch {
                val testMsg = ShizukuBridge.runSelfTest()
                _uiState.update { it.copy(shizukuFeedbackMsg = testMsg) }
            }
        }
    }

    fun selectCustomDownscale(x100: Int) {
        ocEngine.setCustomDownscaleX100(x100)
        _uiState.update { it.copy(customDownscaleX100 = ocEngine.getCustomDownscaleX100()) }
        viewModelScope.launch(Dispatchers.IO) { sampleOnce() }
    }

    fun fixZoomedGameScreens() {
        viewModelScope.launch {
            _uiState.update { it.copy(shizukuFeedbackMsg = "กำลังรีเซ็ตขนาดจอเกมทุกเกมกลับเป็น 100% เต็มจอ...") }
            val priv = optimizerEngine.checkPrivileges()
            val res = ocEngine.fixZoomedGameScreensNow(priv)
            withContext(Dispatchers.IO) { sampleOnce() }
            _uiState.update {
                it.copy(
                    customDownscaleX100 = 100,
                    shizukuFeedbackMsg = res.messageTh,
                    lastTweakResult = res,
                )
            }
        }
    }

    fun unlockMaxRefreshRate() {
        viewModelScope.launch {
            val priv = optimizerEngine.checkPrivileges()
            val snap = withContext(Dispatchers.IO) { telemetryReader.readSnapshot() }
            val res = ocEngine.unlockMaxRefreshRateNow(snap.maxSupportedRefreshHz, priv)
            withContext(Dispatchers.IO) { sampleOnce() }
            _uiState.update { it.copy(shizukuFeedbackMsg = res.messageTh, lastTweakResult = res) }
        }
    }

    fun disableBatterySaver(onNeedManualSettings: () -> Unit) {
        viewModelScope.launch {
            val res = optimizerEngine.disableBatterySaverNow()
            withContext(Dispatchers.IO) { sampleOnce() }
            _uiState.update { it.copy(lastTweakResult = res, shizukuFeedbackMsg = res.messageTh) }
            if (!res.success && res.requiresAdbOrRoot) {
                onNeedManualSettings()
            }
        }
    }

    fun optimizeSpecificGameViaShizuku(gamePkg: String, appName: String) {
        if (_uiState.value.isOptimizingGamePkg != null) return
        viewModelScope.launch {
            val snap = withContext(Dispatchers.IO) { telemetryReader.readSnapshot() }
            val downscale = _uiState.value.overclockPlan.targetDownscaleX100
            _uiState.update {
                it.copy(
                    isOptimizingGamePkg = gamePkg,
                    shizukuFeedbackMsg = "กำลังปลดล็อก ${snap.maxSupportedRefreshHz.toInt()}Hz + ตั้ง GPU ${downscale}% + Speed Compile และรีสตาร์ทเปิด $appName อัตโนมัติ..."
                )
            }
            val priv = optimizerEngine.checkPrivileges()
            val res = ocEngine.optimizeGameDeepNow(
                gamePkg = gamePkg,
                appName = appName,
                downscaleX100 = downscale,
                maxDisplayHz = snap.maxSupportedRefreshHz,
                priv = priv,
                restartAndLaunch = true,
            )
            withContext(Dispatchers.IO) { sampleOnce() }
            _uiState.update {
                it.copy(
                    isOptimizingGamePkg = null,
                    shizukuFeedbackMsg = res.messageTh,
                    lastOcResult = OverclockApplyResult(
                        appliedKernelLevel = priv.hasRootAccess && res.success,
                        appliedShizukuGameOc = priv.hasShizukuAccess && res.success,
                        appliedGameMode = res.success,
                        appliedRefreshRate = res.success,
                        activePlan = it.overclockPlan,
                        summaryTh = res.messageTh,
                    )
                )
            }
        }
    }

    fun setAutoBoostEnabled(enabled: Boolean) {
        val app = getApplication<Application>()
        ocEngine.setAutoBoostEnabled(enabled)
        if (enabled) {
            try {
                NexusAutoBoostService.start(app)
            } catch (_: Throwable) {
            }
        } else {
            NexusAutoBoostService.stop(app)
        }
        _uiState.update { it.copy(autoBoostEnabled = enabled) }
    }

    fun setAutoStartOnBoot(enabled: Boolean) {
        ocEngine.setAutoStartOnBoot(enabled)
        _uiState.update { it.copy(autoStartOnBoot = enabled) }
    }

    fun setContinuousGameOcLock(enabled: Boolean) {
        ocEngine.setContinuousGameOcLock(enabled)
        _uiState.update { it.copy(continuousGameOcLock = enabled) }
    }

    fun selectOverclockTier(tier: OverclockTier) {
        ocEngine.setOverclockTier(tier)
        _uiState.update { it.copy(selectedOcTier = tier) }
        viewModelScope.launch(Dispatchers.IO) { sampleOnce() }
    }

    fun loadInstalledGames() {
        viewModelScope.launch {
            val games = ocEngine.loadInstalledGames()
            _uiState.update { it.copy(installedGames = games, hasUsageStatsAccess = ocEngine.hasUsageStatsPermission()) }
        }
    }

    fun applyGameOverclockNow(targetGamePkg: String? = null, launchAfter: Boolean = false) {
        if (_uiState.value.isApplyingOc) return
        viewModelScope.launch {
            _uiState.update { it.copy(isApplyingOc = true) }
            val priv = optimizerEngine.checkPrivileges()
            val snap = withContext(Dispatchers.IO) { telemetryReader.readSnapshot() }
            val mem = NexusNative.classifyMemory(
                snap.totalRamKb, snap.availRamKb, snap.cachedRamKb,
                snap.swapTotalKb, snap.swapFreeKb, snap.lowMemThresholdKb
            )
            val tier = _uiState.value.selectedOcTier
            val plan = NexusNative.computeGameOverclock(
                ocLevel = tier.level,
                inGame = true,
                frameScore = _uiState.value.realGameFps?.gameSmoothnessScore ?: _uiState.value.frameAnalysis.smoothnessScore,
                memPressure = mem.compositePressure,
                tempCx10 = (snap.tempCelsius * 10f).toInt(),
                batteryPct = snap.batteryPct,
            )
            // Pre-sweep non-whitelisted background RAM hogs before game starts
            optimizerEngine.runSmartBoost(PerformanceMode.GAME, protectPkg = targetGamePkg)
            val res = ocEngine.applyOverclockPlan(plan, targetGamePkg, snap.maxSupportedRefreshHz, priv)
            withContext(Dispatchers.IO) { sampleOnce() }
            _uiState.update { it.copy(isApplyingOc = false, lastOcResult = res) }
            if (launchAfter && !targetGamePkg.isNullOrBlank()) {
                // Restart game cleanly via Shizuku/Root so Android 14-16 downscale & Max Hz take effect immediately!
                ocEngine.restartAndLaunchGame(targetGamePkg, priv)
            }
        }
    }

    fun restoreOverclockClocks() {
        viewModelScope.launch {
            val priv = optimizerEngine.checkPrivileges()
            ocEngine.restoreHardwareClocks(priv)
            ocEngine.setOverclockTier(OverclockTier.OFF)
            val plan = NexusNative.computeGameOverclock(0, false, 100, 30, 330, 80)
            _uiState.update {
                it.copy(
                    selectedOcTier = OverclockTier.OFF,
                    hardwareResScalePct = ocEngine.getHardwareResScalePct(),
                    hardwareResApplied = ocEngine.isHardwareResApplied(),
                    overclockPlan = plan,
                    lastOcResult = OverclockApplyResult(
                        appliedKernelLevel = false,
                        appliedShizukuGameOc = false,
                        appliedGameMode = false,
                        appliedRefreshRate = false,
                        activePlan = plan,
                        summaryTh = NexusLocale.t(
                            "คืนความละเอียดจอ 100% + ความเร็ว CPU/GPU และปิดโหมด Game Overclock เรียบร้อยแล้ว",
                            "Restored 100% native display, CPU/GPU clocks, and disabled Game Overclock."
                        )
                    )
                )
            }
        }
    }

    fun selectMode(mode: PerformanceMode) {
        optimizerEngine.setSelectedMode(mode)
        _uiState.update { it.copy(selectedMode = mode) }
    }

    fun runSmartBoost() {
        if (_uiState.value.isBoosting) return
        val mode = _uiState.value.selectedMode
        viewModelScope.launch {
            _uiState.update { it.copy(isBoosting = true) }
            val report = optimizerEngine.runSmartBoost(mode)
            withContext(Dispatchers.IO) { sampleOnce() }
            _uiState.update { it.copy(isBoosting = false, lastBoostReport = report) }
        }
    }

    fun loadManagedApps() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingApps = true) }
            val apps = optimizerEngine.loadManagedApps()
            _uiState.update { it.copy(managedApps = apps, isLoadingApps = false) }
        }
    }

    fun toggleAppProtection(packageName: String, protected: Boolean) {
        optimizerEngine.setAppProtected(packageName, protected)
        _uiState.update { state ->
            val updated = state.managedApps.map { app ->
                if (app.packageName == packageName) app.copy(isUserProtected = protected) else app
            }.sortedWith(compareByDescending<ManagedAppInfo> { it.isProtected }.thenBy { it.appName.lowercase() })
            state.copy(managedApps = updated)
        }
    }

    fun refreshPrivileges() {
        viewModelScope.launch {
            val priv = optimizerEngine.checkPrivileges()
            _uiState.update {
                it.copy(
                    privilegeStatus = priv,
                    hasUsageStatsAccess = ocEngine.hasUsageStatsPermission(),
                )
            }
        }
    }

    fun applyAnimationScale(scale: Float) {
        viewModelScope.launch {
            val res = optimizerEngine.setAnimationScales(scale)
            withContext(Dispatchers.IO) { sampleOnce() }
            _uiState.update { it.copy(lastTweakResult = res) }
        }
    }

    fun runRootCommand(cmd: String, labelTh: String) {
        viewModelScope.launch {
            val res = optimizerEngine.runRootMaintenanceCommand(cmd, labelTh)
            withContext(Dispatchers.IO) { sampleOnce() }
            _uiState.update { it.copy(lastTweakResult = res) }
        }
    }

    fun restoreDefaults() {
        viewModelScope.launch {
            val priv = optimizerEngine.checkPrivileges()
            ocEngine.restoreHardwareClocks(priv)
            val res = optimizerEngine.restoreSafeDefaults()
            withContext(Dispatchers.IO) { sampleOnce() }
            _uiState.update {
                it.copy(
                    selectedMode = PerformanceMode.BALANCED,
                    hardwareResScalePct = ocEngine.getHardwareResScalePct(),
                    hardwareResApplied = ocEngine.isHardwareResApplied(),
                    lastTweakResult = res,
                )
            }
        }
    }

    // --- Built-in In-App OTA Updater ---
    fun checkForAppUpdate() {
        if (_uiState.value.isCheckingUpdate) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isCheckingUpdate = true,
                    updateStatusMsg = "กำลังตรวจสอบเวอร์ชันล่าสุดจาก GitHub Releases..."
                )
            }
            when (val outcome = appUpdater.checkForUpdate()) {
                is UpdateCheckOutcome.Success -> {
                    val info = outcome.info
                    val msg = if (info.hasUpdate) {
                        "พบเวอร์ชันใหม่ v${info.latestVersion}! (ปัจจุบัน v${info.currentVersion}) กดปุ่มดาวน์โหลดและติดตั้งด้านล่างได้เลย"
                    } else {
                        "✓ คุณกำลังใช้เวอร์ชันล่าสุดแล้ว (v${info.currentVersion})"
                    }
                    _uiState.update {
                        it.copy(
                            isCheckingUpdate = false,
                            updateInfo = info,
                            updateStatusMsg = msg
                        )
                    }
                }
                is UpdateCheckOutcome.Error -> {
                    _uiState.update {
                        it.copy(
                            isCheckingUpdate = false,
                            updateStatusMsg = outcome.messageTh
                        )
                    }
                }
            }
        }
    }

    fun downloadAndInstallUpdate(onNeedInstallPermission: () -> Unit) {
        val info = _uiState.value.updateInfo ?: return
        val url = info.apkDownloadUrl ?: return
        if (_uiState.value.isDownloadingUpdate) return
        if (!appUpdater.canInstallPackages()) {
            _uiState.update {
                it.copy(updateStatusMsg = "กรุณาอนุญาตสิทธิ์ 'ติดตั้งแอปที่ไม่รู้จัก' ให้ Nexus Boost ก่อน จากนั้นกดอัปเดตอีกครั้ง")
            }
            onNeedInstallPermission()
            return
        }
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isDownloadingUpdate = true,
                    downloadProgressPct = 0,
                    updateStatusMsg = "กำลังดาวน์โหลดและตรวจสอบ SHA-256 ของ APK เวอร์ชันใหม่..."
                )
            }
            val result = appUpdater.downloadUpdateApk(url, info.expectedSha256) { pct ->
                _uiState.update { it.copy(downloadProgressPct = pct) }
            }
            result.onSuccess { file ->
                _uiState.update {
                    it.copy(
                        isDownloadingUpdate = false,
                        downloadProgressPct = 100,
                        downloadedApkFile = file,
                        updateStatusMsg = "ดาวน์โหลดเสร็จสิ้น! กำลังเปิดหน้าติดตั้งอัปเดต..."
                    )
                }
                val launched = appUpdater.launchApkInstaller(file)
                if (!launched) {
                    _uiState.update {
                        it.copy(updateStatusMsg = "ไม่สามารถเปิดตัวติดตั้งอัตโนมัติได้ กรุณาลองกดอีกครั้ง")
                    }
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isDownloadingUpdate = false,
                        updateStatusMsg = "ดาวน์โหลดไม่สำเร็จ: ${err.localizedMessage ?: "Network error"}"
                    )
                }
            }
        }
    }

    fun runNativeBenchmark() {
        if (_uiState.value.isBenchmarking) return
        viewModelScope.launch {
            _uiState.update { it.copy(isBenchmarking = true) }
            val result = withContext(Dispatchers.Default) {
                NexusNative.runNativeBenchmark(ringIters = 200_000, pmmIters = 50_000)
            }
            _uiState.update { it.copy(isBenchmarking = false, benchmarkResult = result) }
        }
    }

    fun loadNexusSource(fileName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val content = try {
                getApplication<Application>().assets.open("nexus/$fileName").bufferedReader().use { it.readText() }
            } catch (_: Throwable) {
                "// Unable to read asset nexus/$fileName"
            }
            _uiState.update {
                it.copy(selectedSourceFile = fileName, selectedSourceCode = content)
            }
        }
    }

    private fun loadNexusAssetMetadata() {
        viewModelScope.launch(Dispatchers.IO) {
            val json = try {
                getApplication<Application>().assets.open("nexus/nexus_verification_report.json")
                    .bufferedReader().use { it.readText() }
            } catch (_: Throwable) {
                "{}"
            }
            _uiState.update { it.copy(verificationReportJson = json) }
        }
    }
}
