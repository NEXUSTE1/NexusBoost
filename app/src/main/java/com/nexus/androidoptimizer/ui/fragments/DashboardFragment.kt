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

        binding.chipModeSmooth.setOnClickListener { viewModel.selectMode(PerformanceMode.SMOOTH) }
        binding.chipModeBalanced.setOnClickListener { viewModel.selectMode(PerformanceMode.BALANCED) }
        binding.chipModeGame.setOnClickListener { viewModel.selectMode(PerformanceMode.GAME) }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { render(it) }
            }
        }
    }

    private fun render(state: OptimizerUiState) {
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
            val modeTag = if (state.continuousGameOcLock) "Continuous OC ต่อเนื่อง" else "Auto-Boost"
            val activeGame = live.activeGamePkg?.let { " • เกม: $it" } ?: ""
            binding.tvAutoBoostBadge.text =
                "● $modeTag (รอบ: ${live.boostCyclesCompleted} • คืน RAM สะสม +${live.totalRamFreedMb}MB)$activeGame"
            binding.tvAutoBoostBadge.setTextColor(ContextCompat.getColor(requireContext(), R.color.nexus_emerald))
            binding.tvAutoBoostLiveLog.text = live.lastActionTh
        } else {
            binding.tvAutoBoostBadge.text = "● ปิดอยู่ — เปิดสวิตช์เพื่อให้ระบบเร่งเกมและคุม RAM ต่อเนื่องอัตโนมัติ"
            binding.tvAutoBoostBadge.setTextColor(ContextCompat.getColor(requireContext(), R.color.nexus_text_secondary))
            binding.tvAutoBoostLiveLog.text = "เมื่อเปิดสวิตช์ ระบบจะรัน Nexus NX2 Continuous Daemon ในเบื้องหลังเพื่อเคลียร์ RAM และคุมความร้อนให้เกมลื่นต่อเนื่อง ไม่ต้องคอยกลับมากดมือซ้ำ"
        }

        val health = state.healthPlan
        val score = health.overallSmoothness
        val label = when {
            score >= 88 -> "ลื่นไหลยอดเยี่ยม"
            score >= 72 -> "ทำงานราบรื่น"
            score >= 52 -> "ควรปรับแต่งระบบ"
            else -> "ระบบกำลังทำงานหนัก"
        }
        binding.smoothnessGauge.setScore(score, label)

        binding.btnSmartBoost.isEnabled = !state.isBoosting
        binding.btnSmartBoost.text = if (state.isBoosting) {
            "กำลังวิเคราะห์และปรับแต่งระบบด้วย Nexus..."
        } else {
            "เพิ่มประสิทธิภาพทันที (Smart Boost)"
        }

        val report = state.lastBoostReport
        if (report != null) {
            binding.tvBoostReport.visibility = View.VISIBLE
            binding.tvBoostReport.text = buildString {
                append("✓ ปรับแต่งเสร็จสิ้น (${report.durationMs} ms) — โหมด ${report.mode.labelTh}\n")
                append(report.summaryTh)
                append("\nRAM ว่าง: ${report.ramBeforeAvailMb} MB → ${report.ramAfterAvailMb} MB ")
                append("| แรงดัน RAM: ${report.pressureBefore}% → ${report.pressureAfter}%")
            }
        } else {
            binding.tvBoostReport.visibility = View.GONE
        }

        binding.chipModeSmooth.isSelected = state.selectedMode == PerformanceMode.SMOOTH
        binding.chipModeBalanced.isSelected = state.selectedMode == PerformanceMode.BALANCED
        binding.chipModeGame.isSelected = state.selectedMode == PerformanceMode.GAME
        binding.tvModeDesc.text = state.selectedMode.descTh

        val frame = state.frameAnalysis
        val budgetUs = state.telemetry?.frameBudgetUs ?: 16_667L
        val refreshHz = state.telemetry?.displayRefreshHz ?: 60f
        binding.tvFpsValue.text = String.format(Locale.US, "%.1f FPS", frame.effectiveFps)
        binding.tvFpsValue.setTextColor(
            ContextCompat.getColor(
                requireContext(),
                when {
                    frame.smoothnessScore >= 85 -> R.color.nexus_emerald
                    frame.smoothnessScore >= 60 -> R.color.nexus_amber
                    else -> R.color.nexus_coral
                }
            )
        )
        binding.frameGraphView.updateFrames(state.frameHistoryUs, budgetUs)
        binding.tvFrameMetrics.text = String.format(
            Locale.US,
            "Avg: %.1f ms • Jank: %d • Jitter: %.1f ms • จอ: %.0f Hz",
            frame.avgFrameUs / 1000f,
            frame.jankCount,
            frame.avgJitterUs / 1000f,
            refreshHz
        )

        val t = state.telemetry ?: return
        val mem = state.memoryPressure
        val usedGb = (t.totalRamKb - t.availRamKb) / (1024f * 1024f)
        val totalGb = t.totalRamKb / (1024f * 1024f)
        binding.tvRamMain.text = String.format(Locale.US, "%.1f / %.1f GB", usedGb, totalGb)
        binding.pbRam.progress = mem.ramUsedPct
        val swapSuffix = if (t.swapTotalKb > 0L) " • ZRAM ${mem.swapPressurePct}%" else ""
        binding.tvRamSub.text = "แรงดัน ${mem.compositePressure}%$swapSuffix"

        binding.tvCpuMain.text = "${t.cpuLoadPct}% (${t.cpuCores} Cores)"
        binding.pbCpu.progress = t.cpuLoadPct
        val freqStr = if (t.cpuAvgFreqMhz > 0) "${t.cpuAvgFreqMhz} MHz" else "Adaptive"
        binding.tvCpuSub.text = "Gov: ${t.cpuGovernor} • $freqStr"

        binding.tvThermalMain.text = String.format(Locale.US, "%.1f °C", t.tempCelsius)
        val chargeStr = if (t.isCharging) " (ชาร์จอยู่)" else ""
        binding.tvThermalSub.text = "${t.thermalStatusLabel} • แบต ${t.batteryPct}%$chargeStr"

        val freeGb = t.storageFreeBytes / (1024f * 1024f * 1024f)
        binding.tvStorageMain.text = String.format(Locale.US, "ว่าง %.1f GB", freeGb)
        binding.tvStorageSub.text = String.format(
            Locale.US,
            "เหลือ %d%% • Anim %.2fx",
            t.storageFreePct,
            t.maxAnimScaleX100 / 100f
        )

        val tips = mutableListOf<String>()
        if (!state.autoBoostEnabled) {
            tips.add("• เปิดสวิตช์ 'ทำงานอัตโนมัติ' ด้านบน เพื่อให้ระบบคอยคุม RAM และเปิด Game OC อัตโนมัติเมื่อเข้าเกม")
        }
        if (health.shouldCooldown) {
            tips.add("• อุณหภูมิเครื่องสูง (${String.format(Locale.US, "%.1f", t.tempCelsius)}°C) ควรพักการเล่นเกมหนักชั่วคราวเพื่อป้องกัน CPU Throttling")
        }
        if (health.shouldTrimRam) {
            tips.add("• แรงดัน RAM อยู่ที่ ${mem.compositePressure}% แนะนำกด Smart Boost เพื่อลดภาระแอปเบื้องหลังอย่างปลอดภัย")
        }
        if (health.shouldTuneAnimation) {
            tips.add("• ค่า Animation Scale ปัจจุบันคือ ${String.format(Locale.US, "%.2fx", t.maxAnimScaleX100 / 100f)} — ปรับเป็น 0.5x ในแท็บ 'แอป & OS' เพื่อให้เครื่องตอบสนองไวขึ้น")
        }
        if (health.shouldCleanStorage) {
            tips.add("• พื้นที่ว่างต่ำกว่า 15% (${t.storageFreePct}%) อาจทำให้ระบบไฟล์ F2FS ทำงานช้าลง")
        }
        if (t.isPowerSaveMode) {
            tips.add("• เปิดโหมดประหยัดแบตเตอรี่อยู่ ซึ่งจะจำกัดความเร็ว CPU/GPU ในเกม")
        }
        if (tips.isEmpty()) {
            tips.add("✓ ระบบทำงานในเกณฑ์สมดุลและลื่นไหลดีมาก ไม่มีคอขวด RAM, ความร้อน หรือพื้นที่จัดเก็บ")
        }
        binding.tvAdvisorTips.text = tips.joinToString("\n")
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
