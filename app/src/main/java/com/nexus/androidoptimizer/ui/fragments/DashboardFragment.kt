package com.nexus.androidoptimizer.ui.fragments

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.nexus.androidoptimizer.R
import com.nexus.androidoptimizer.databinding.FragmentDashboardBinding
import com.nexus.androidoptimizer.system.PerformanceMode
import com.nexus.androidoptimizer.ui.OptimizerUiState
import com.nexus.androidoptimizer.ui.OptimizerViewModel
import kotlinx.coroutines.launch
import java.util.Locale

class DashboardFragment : Fragment() {

    private var _binding: FragmentDashboardBinding? = null
    private val binding get() = _binding!!
    private val viewModel: OptimizerViewModel by activityViewModels()

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Service starts cleanly regardless of notification grant on Android 13+
        viewModel.setAutoBoostEnabled(true)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentDashboardBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.switchAutoBoost.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked == viewModel.uiState.value.autoBoostEnabled) return@setOnCheckedChangeListener
            if (isChecked) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(
                        requireContext(),
                        Manifest.permission.POST_NOTIFICATIONS
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    viewModel.setAutoBoostEnabled(true)
                }
            } else {
                viewModel.setAutoBoostEnabled(false)
            }
        }

        binding.switchContinuousLock.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked != viewModel.uiState.value.continuousGameOcLock) {
                viewModel.setContinuousGameOcLock(isChecked)
            }
        }

        binding.switchAutoBoot.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked != viewModel.uiState.value.autoStartOnBoot) {
                viewModel.setAutoStartOnBoot(isChecked)
            }
        }

        binding.btnSmartBoost.setOnClickListener {
            viewModel.runSmartBoost()
        }

        binding.btnFixBatterySaver.setOnClickListener {
            viewModel.disableBatterySaver {
                try {
                    startActivity(android.content.Intent(android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS))
                } catch (_: Throwable) {
                    try {
                        startActivity(android.content.Intent(android.provider.Settings.ACTION_SETTINGS))
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        binding.chipModeSmooth.setOnClickListener { viewModel.selectMode(PerformanceMode.SMOOTH) }
        binding.chipModeBalanced.setOnClickListener { viewModel.selectMode(PerformanceMode.BALANCED) }
        binding.chipModeGame.setOnClickListener { viewModel.selectMode(PerformanceMode.GAME) }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                kotlinx.coroutines.flow.combine(
                    viewModel.uiState,
                    com.nexus.androidoptimizer.ui.NexusLocale.langFlow
                ) { s, _ -> s }.collect { render(it) }
            }
        }
    }

    private fun render(state: OptimizerUiState) {
        val t = com.nexus.androidoptimizer.ui.NexusLocale::t
        // Master Auto-Boost ON/OFF Toggle Card
        if (binding.switchAutoBoost.isChecked != state.autoBoostEnabled) {
            binding.switchAutoBoost.isChecked = state.autoBoostEnabled
        }
        if (binding.switchContinuousLock.isChecked != state.continuousGameOcLock) {
            binding.switchContinuousLock.isChecked = state.continuousGameOcLock
        }
        if (binding.switchAutoBoot.isChecked != state.autoStartOnBoot) {
            binding.switchAutoBoot.isChecked = state.autoStartOnBoot
        }
        val live = state.autoBoostLive
        if (state.autoBoostEnabled) {
            val modeTag = when {
                state.shizukuStatus.isReady && state.continuousGameOcLock -> t("Shizuku Real OC ต่อเนื่อง", "Shizuku Real OC Active")
                state.continuousGameOcLock -> t("Continuous OC ต่อเนื่อง", "Continuous OC Active")
                else -> "Auto-Boost"
            }
            val activeGame = live.activeGamePkg?.let { " • $it" } ?: ""
            binding.tvAutoBoostBadge.text = t(
                "● $modeTag (รอบ: ${live.boostCyclesCompleted} • คืน RAM +${live.totalRamFreedMb}MB)$activeGame",
                "● $modeTag (Cycles: ${live.boostCyclesCompleted} • Freed +${live.totalRamFreedMb}MB)$activeGame"
            )
            binding.tvAutoBoostBadge.setTextColor(ContextCompat.getColor(requireContext(), R.color.nexus_emerald))
            binding.tvAutoBoostLiveLog.text = live.lastActionTh
        } else {
            binding.tvAutoBoostBadge.text = t(
                "● ปิดอยู่ — เปิดสวิตช์เพื่อให้ระบบคุม RAM และเร่งเกมอัตโนมัติ",
                "● Off — Turn ON for continuous RAM guard & game boost"
            )
            binding.tvAutoBoostBadge.setTextColor(ContextCompat.getColor(requireContext(), R.color.nexus_text_secondary))
            binding.tvAutoBoostLiveLog.text = t(
                "เมื่อเปิดสวิตช์ ระบบจะรัน Nexus v3.5 NX3 Daemon ในเบื้องหลังเพื่อคุม RAM, PowerHAL และความร้อนอัตโนมัติ",
                "When ON, Nexus v3.5 NX3 Daemon continuously guards RAM, PowerHAL, and thermals in the background."
            )
        }

        // Prominent 1-Tap Battery Saver Warning Banner
        val powerSave = state.telemetry?.isPowerSaveMode == true
        binding.cardBatterySaverAlert.visibility = if (powerSave) View.VISIBLE else View.GONE
        if (powerSave) {
            val instantCapable = state.shizukuStatus.isReady || state.privilegeStatus?.hasRootAccess == true
            binding.btnFixBatterySaver.text = if (instantCapable) {
                t("ปิดประหยัดแบตเตอรี่ทันทีผ่าน Shizuku (1 แตะ)", "Disable Battery Saver via Shizuku (1-Tap)")
            } else {
                t("เปิดหน้าตั้งค่าเพื่อปิดประหยัดแบตเตอรี่ทันที", "Open Settings to Disable Battery Saver")
            }
        }

        val health = state.healthPlan
        val score = health.overallSmoothness
        val label = when {
            score >= 88 -> t("ลื่นไหลยอดเยี่ยม", "Ultra Smooth")
            score >= 72 -> t("ทำงานราบรื่น", "Running Smooth")
            score >= 52 -> t("ควรปรับแต่งระบบ", "Optimize Suggested")
            else -> t("ระบบกำลังทำงานหนัก", "Heavy Load")
        }
        binding.smoothnessGauge.setScore(score, label)
        binding.tvScoreSubtitle.text = t(
            "วิเคราะห์เรียลไทม์ด้วย Nexus v3.5 (NX3 Always-On + Shizuku Direct)",
            "Real-time telemetry powered by Nexus v3.5 (NX3 Always-On + Shizuku Direct)"
        )

        binding.btnSmartBoost.isEnabled = !state.isBoosting
        binding.btnSmartBoost.text = if (state.isBoosting) {
            t("กำลังวิเคราะห์และปรับแต่งระบบด้วย Nexus...", "Optimizing system with Nexus NX3...")
        } else {
            t("เพิ่มประสิทธิภาพทันที (Smart Boost)", "Optimize Now (Smart Boost)")
        }

        val report = state.lastBoostReport
        if (report != null) {
            binding.tvBoostReport.visibility = View.VISIBLE
            binding.tvBoostReport.text = buildString {
                append(
                    t(
                        "✓ ปรับแต่งเสร็จสิ้น (${report.durationMs} ms) — โหมด ${report.mode.labelTh}\n",
                        "✓ Boost Complete (${report.durationMs} ms) — ${report.mode.name} Mode\n"
                    )
                )
                append(report.summaryTh)
                append(
                    t(
                        "\nRAM ว่าง: ${report.ramBeforeAvailMb} MB → ${report.ramAfterAvailMb} MB | แรงดัน: ${report.pressureBefore}% → ${report.pressureAfter}%",
                        "\nFree RAM: ${report.ramBeforeAvailMb} MB → ${report.ramAfterAvailMb} MB | Pressure: ${report.pressureBefore}% → ${report.pressureAfter}%"
                    )
                )
            }
        } else {
            binding.tvBoostReport.visibility = View.GONE
        }

        binding.chipModeSmooth.text = t("ลื่นไหล", "Smooth")
        binding.chipModeBalanced.text = t("สมดุล", "Balanced")
        binding.chipModeGame.text = t("เกม / แรงสุด", "Game / Max")
        binding.chipModeSmooth.isSelected = state.selectedMode == PerformanceMode.SMOOTH
        binding.chipModeBalanced.isSelected = state.selectedMode == PerformanceMode.BALANCED
        binding.chipModeGame.isSelected = state.selectedMode == PerformanceMode.GAME
        binding.tvModeDesc.text = when (state.selectedMode) {
            PerformanceMode.SMOOTH -> t(state.selectedMode.descTh, "Low-jank UI pacing & gentle background trimming")
            PerformanceMode.BALANCED -> t(state.selectedMode.descTh, "Balanced battery life, keeps key apps resident")
            PerformanceMode.GAME -> t(state.selectedMode.descTh, "Sustained Performance + Max Hz + background cleanup for games")
        }

        val frame = state.frameAnalysis
        val realSf = state.realGameFps
        val budgetUs = state.telemetry?.frameBudgetUs ?: 16_667L
        val refreshHz = state.telemetry?.displayRefreshHz ?: 60f
        val maxHz = state.telemetry?.maxSupportedRefreshHz ?: refreshHz
        val hzLabel = if (maxHz > refreshHz + 1f) {
            String.format(Locale.US, "%.0f / Max %.0f Hz", refreshHz, maxHz)
        } else {
            String.format(Locale.US, "%.0f Hz", refreshHz)
        }

        if (realSf != null && realSf.validIntervals >= 2L) {
            binding.tvFpsTitle.text = t("FPS เกมจริง (SurfaceFlinger + Nexus NX3)", "Real Game FPS (SurfaceFlinger + Nexus NX3)")
            binding.tvFpsValue.text = String.format(Locale.US, "%.1f FPS", realSf.realFps)
            binding.tvFpsValue.setTextColor(
                ContextCompat.getColor(
                    requireContext(),
                    when {
                        realSf.realFps >= 45f -> R.color.nexus_emerald
                        realSf.realFps >= 25f -> R.color.nexus_amber
                        else -> R.color.nexus_coral
                    }
                )
            )
            val shortLayer = (state.realGameFpsLayer ?: "Game Layer").take(42)
            binding.tvFpsSourceNote.text = t(
                "✓ วัดจริงจาก Android SurfaceFlinger • Layer: $shortLayer",
                "✓ Live Android SurfaceFlinger • Layer: $shortLayer"
            )
            binding.tvFpsSourceNote.setTextColor(ContextCompat.getColor(requireContext(), R.color.nexus_emerald))
            binding.tvFrameMetrics.text = String.format(
                Locale.US,
                "Game Avg: %.1f ms • Worst Spike: %.1f ms • Jank: %d/%d • %s",
                realSf.avgFrameUs / 1000f,
                realSf.worstSpikeUs / 1000f,
                realSf.jankFrames,
                realSf.validIntervals,
                hzLabel
            )
        } else {
            binding.tvFpsTitle.text = t("UI Refresh Rate (หน้าต่างแอป — ไม่ใช่ FPS ในเกม)", "UI Refresh Rate (App Window — Not In-Game FPS)")
            binding.tvFpsValue.text = String.format(Locale.US, "%.1f Hz", frame.effectiveFps)
            binding.tvFpsValue.setTextColor(ContextCompat.getColor(requireContext(), R.color.nexus_cyan))
            binding.tvFpsSourceNote.text = if (state.shizukuStatus.isReady) {
                t(
                    "✓ Shizuku เชื่อมต่อแล้ว — เข้าเกมเพื่ออ่าน FPS จริงจาก SurfaceFlinger",
                    "✓ Shizuku connected — enter a game to read real SurfaceFlinger FPS"
                )
            } else {
                t(
                    "⚠ ค่านี้คือความลื่นหน้าต่างแอป • เชื่อม Shizuku ในแท็บ 'เร่งเกม' เพื่อวัด FPS จริง",
                    "⚠ App UI rate only • Connect Shizuku in 'Game Boost' tab to measure real game FPS"
                )
            }
            binding.tvFpsSourceNote.setTextColor(
                ContextCompat.getColor(
                    requireContext(),
                    if (state.shizukuStatus.isReady) R.color.nexus_emerald else R.color.nexus_amber
                )
            )
            binding.tvFrameMetrics.text = String.format(
                Locale.US,
                "UI Avg: %.1f ms • Jank: %d • Jitter: %.1f ms • %s",
                frame.avgFrameUs / 1000f,
                frame.jankCount,
                frame.avgJitterUs / 1000f,
                hzLabel
            )
        }
        binding.frameGraphView.updateFrames(state.frameHistoryUs, budgetUs)

        val tel = state.telemetry ?: return
        val mem = state.memoryPressure
        val usedGb = (tel.totalRamKb - tel.availRamKb) / (1024f * 1024f)
        val totalGb = tel.totalRamKb / (1024f * 1024f)
        binding.tvRamMain.text = String.format(Locale.US, "%.1f / %.1f GB", usedGb, totalGb)
        binding.pbRam.progress = mem.ramUsedPct
        val swapSuffix = if (tel.swapTotalKb > 0L) " • ZRAM ${mem.swapPressurePct}%" else ""
        binding.tvRamSub.text = t("แรงดัน ${mem.compositePressure}%$swapSuffix", "Pressure ${mem.compositePressure}%$swapSuffix")

        binding.tvCpuMain.text = "${tel.cpuLoadPct}% (${tel.cpuCores} Cores)"
        binding.pbCpu.progress = tel.cpuLoadPct
        val freqStr = if (tel.cpuAvgFreqMhz > 0) "${tel.cpuAvgFreqMhz} MHz" else "Adaptive"
        binding.tvCpuSub.text = "Gov: ${tel.cpuGovernor} • $freqStr"

        binding.tvThermalMain.text = String.format(Locale.US, "%.1f °C", tel.tempCelsius)
        val chargeStr = if (tel.isCharging) t(" (ชาร์จอยู่)", " (Charging)") else ""
        binding.tvThermalSub.text = "${tel.thermalStatusLabel} • ${t("แบต", "Bat")} ${tel.batteryPct}%$chargeStr"

        val freeGb = tel.storageFreeBytes / (1024f * 1024f * 1024f)
        binding.tvStorageMain.text = String.format(Locale.US, t("ว่าง %.1f GB", "Free %.1f GB"), freeGb)
        binding.tvStorageSub.text = String.format(
            Locale.US,
            t("เหลือ %d%% • Anim %.2fx", "%d%% free • Anim %.2fx"),
            tel.storageFreePct,
            tel.maxAnimScaleX100 / 100f
        )

        val tips = mutableListOf<String>()
        if (tel.isPowerSaveMode) {
            tips.add(t(
                "• ⚠ เปิดโหมดประหยัดแบตเตอรี่อยู่! แนะนำกดปุ่มสีส้มด้านบนเพื่อปิดทันที จะช่วยลดอาการเกมแลคได้ชัดเจน",
                "• ⚠ Battery Saver is ON! Disable it above to restore full CPU/GPU clocks."
            ))
        }
        if (!state.shizukuStatus.isReady && state.privilegeStatus?.hasRootAccess != true) {
            tips.add(t(
                "• แนะนำเชื่อมต่อ Shizuku (ฟรี ไม่ต้อง Root) ในแท็บ 'เร่งเกม' เพื่อปลดล็อก 90Hz + PowerHAL + ART Speed",
                "• Connect Shizuku (free, no Root) in 'Game Boost' tab to unlock 90Hz + PowerHAL + ART Speed."
            ))
        }
        if (!state.autoBoostEnabled) {
            tips.add(t(
                "• เปิดสวิตช์ 'ทำงานอัตโนมัติ' ด้านบน เพื่อให้ระบบคอยคุม RAM และเปิด Game OC อัตโนมัติ",
                "• Turn ON 'Auto-Boost' above for continuous RAM & thermal protection."
            ))
        }
        if (health.shouldCooldown) {
            tips.add(t(
                "• อุณหภูมิเครื่องสูง (${String.format(Locale.US, "%.1f", tel.tempCelsius)}°C) ควรพักเครื่องสั้นๆ กัน CPU Throttling",
                "• High temperature (${String.format(Locale.US, "%.1f", tel.tempCelsius)}°C) — allow brief cooldown to prevent throttling."
            ))
        }
        if (health.shouldTrimRam) {
            tips.add(t(
                "• แรงดัน RAM อยู่ที่ ${mem.compositePressure}% แนะนำกด Smart Boost เพื่อเพิ่ม RAM ว่าง",
                "• RAM pressure is ${mem.compositePressure}% — tap Smart Boost to free background memory."
            ))
        }
        if (tips.isEmpty()) {
            tips.add(t(
                "✓ ระบบลื่นไหลพร้อมเล่น! แตะปุ่ม '📖 คู่มือ' มุมขวาบนเพื่อดูวิธีตั้งค่า Always-On FrameGen v3.5 ให้คมชัด 100%",
                "✓ System healthy! Tap '📖 Guide' at top-right for 100% sharp Always-On FrameGen v3.5 setup."
            ))
        }
        binding.tvAdvisorTips.text = tips.joinToString("\n")
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
