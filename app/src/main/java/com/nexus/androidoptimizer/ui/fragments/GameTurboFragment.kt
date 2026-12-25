package com.nexus.androidoptimizer.ui.fragments

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.nexus.androidoptimizer.R
import com.nexus.androidoptimizer.databinding.FragmentGameTurboBinding
import com.nexus.androidoptimizer.databinding.ItemGameAppBinding
import com.nexus.androidoptimizer.system.OverclockTier
import com.nexus.androidoptimizer.ui.OptimizerUiState
import com.nexus.androidoptimizer.ui.OptimizerViewModel
import kotlinx.coroutines.launch

class GameTurboFragment : Fragment() {

    private var _binding: FragmentGameTurboBinding? = null
    private val binding get() = _binding!!
    private val viewModel: OptimizerViewModel by activityViewModels()

    private var renderedGameKeys: List<String> = emptyList()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentGameTurboBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.chipOcOff.setOnClickListener { viewModel.selectOverclockTier(OverclockTier.OFF) }
        binding.chipOcTurbo.setOnClickListener { viewModel.selectOverclockTier(OverclockTier.TURBO) }
        binding.chipOcGame.setOnClickListener { viewModel.selectOverclockTier(OverclockTier.OVERCLOCK) }
        binding.chipOcExtreme.setOnClickListener { viewModel.selectOverclockTier(OverclockTier.EXTREME) }

        binding.btnApplyGameOc.setOnClickListener {
            val firstGame = viewModel.uiState.value.installedGames.firstOrNull()?.packageName
            viewModel.applyGameOverclockNow(targetGamePkg = firstGame, launchAfter = false)
        }

        binding.btnResetOc.setOnClickListener {
            viewModel.restoreOverclockClocks()
        }

        binding.btnUnlockRestrictedSettings.setOnClickListener {
            try {
                startActivity(viewModel.ocEngine.createAppInfoSettingsIntent())
                Toast.makeText(
                    requireContext(),
                    "แตะจุด 3 จุด (⋮) มุมขวาบน → เลือก 'อนุญาตการตั้งค่าที่จำกัด' แล้วกลับมาเปิด Usage Access",
                    Toast.LENGTH_LONG
                ).show()
            } catch (_: Throwable) {
                Toast.makeText(requireContext(), "ไม่สามารถเปิดหน้าข้อมูลแอปได้", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnGrantUsageAccess.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            } catch (_: Throwable) {
                try {
                    startActivity(Intent(Settings.ACTION_SETTINGS))
                } catch (_: Throwable) {
                    Toast.makeText(requireContext(), "ไม่สามารถเปิดหน้าตั้งค่า Usage Access ได้", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnRefreshGames.setOnClickListener {
            viewModel.loadInstalledGames()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.refreshPrivileges()
                viewModel.uiState.collect { render(it) }
            }
        }
    }

    private fun render(state: OptimizerUiState) {
        val tier = state.selectedOcTier
        binding.chipOcOff.isSelected = tier == OverclockTier.OFF
        binding.chipOcTurbo.isSelected = tier == OverclockTier.TURBO
        binding.chipOcGame.isSelected = tier == OverclockTier.OVERCLOCK
        binding.chipOcExtreme.isSelected = tier == OverclockTier.EXTREME
        binding.tvOcTierDesc.text = "${tier.labelTh}: ${tier.descTh}"

        val plan = state.overclockPlan
        val gpuName = when (plan.targetGpuTier) {
            2 -> "MAX PERFORMANCE"
            1 -> "HIGH"
            else -> "AUTO"
        }
        val rootMode = if (state.privilegeStatus?.hasRootAccess == true) {
            "ROOT KERNEL OC (ควบคุม CPU/GPU sysfs โดยตรง)"
        } else {
            "NON-ROOT CONTINUOUS TURBO + Android 12–16 ADB Game OC"
        }
        binding.tvOcModeBanner.text = "โหมดอุปกรณ์: $rootMode"
        binding.tvOcTargets.text = buildString {
            append("NX2 Target CPU Min Floor: ${plan.targetCpuMinPct}%\n")
            append("NX2 Target GPU Tier:      $gpuName\n")
            append("GPU Render Downscale:     ${plan.targetDownscaleX100}% (${plan.targetDownscaleX100 / 100f}x)\n")
            append("PowerHAL Fixed-Perf:      ${if (plan.fixedPerfMode) "ENABLED" else "OFF"}\n")
            append("Thermal Safety Guard:     ${if (plan.thermalGuardActive) "ACTIVE (กำลังคุมอุณหภูมิ)" else "SAFE (ปกติ)"}\n")
            append("Effective Boost Score:    ${plan.effectiveBoostScore}/100")
        }

        binding.btnApplyGameOc.isEnabled = !state.isApplyingOc
        binding.btnApplyGameOc.text = if (state.isApplyingOc) {
            "กำลังปรับแต่ง CPU/GPU & RAM..."
        } else {
            "เปิดเร่งเกมตอนนี้ (Apply OC)"
        }

        val ocRes = state.lastOcResult
        if (ocRes != null) {
            binding.tvOcResult.visibility = View.VISIBLE
            binding.tvOcResult.text = ocRes.summaryTh
        } else {
            binding.tvOcResult.visibility = View.GONE
        }

        if (state.hasUsageStatsAccess) {
            binding.tvUsageAccessStatus.text = "✓ อนุญาต Usage Access แล้ว — แอปตรวจจับการเปิด/ปิดเกมอัตโนมัติได้เต็มรูปแบบ"
            binding.tvUsageAccessStatus.setTextColor(ContextCompat.getColor(requireContext(), R.color.nexus_emerald))
            binding.btnUnlockRestrictedSettings.visibility = View.GONE
            binding.btnGrantUsageAccess.visibility = View.GONE
        } else {
            binding.tvUsageAccessStatus.text = "✓ โหมด 'ล็อก Overclock เกมต่อเนื่อง' ในแดชบอร์ดทำงานอัตโนมัติใน Roblox ได้เลยโดยไม่ต้องใช้สิทธิ์นี้!\n(หากต้องการเปิด Usage Access เพิ่มเติมบน Android 13–16 ให้กดปุ่ม 1 → แตะ ⋮ มุมขวาบน → อนุญาตการตั้งค่าที่จำกัด แล้วค่อยกดปุ่ม 2)"
            binding.tvUsageAccessStatus.setTextColor(ContextCompat.getColor(requireContext(), R.color.nexus_emerald))
            binding.btnUnlockRestrictedSettings.visibility = View.VISIBLE
            binding.btnGrantUsageAccess.visibility = View.VISIBLE
        }

        val games = state.installedGames
        binding.tvGamesHeader.text = "เกมที่พบในเครื่อง (${games.size} เกม)"
        val keys = games.map { it.packageName }
        if (keys != renderedGameKeys) {
            renderedGameKeys = keys
            binding.gamesListContainer.removeAllViews()
            if (games.isEmpty()) {
                val emptyTv = TextView(requireContext()).apply {
                    text = "ยังไม่พบเกมที่จัดหมวดหมู่ไว้ในเครื่อง — คุณยังสามารถกดปุ่ม 'เปิดเร่งเกมตอนนี้' ด้านบนก่อนเข้าเกมได้ตลอดครับ"
                    setTextColor(ContextCompat.getColor(requireContext(), R.color.nexus_text_secondary))
                    textSize = 12f
                    setPadding(8, 12, 8, 12)
                }
                binding.gamesListContainer.addView(emptyTv)
            } else {
                val inflater = LayoutInflater.from(requireContext())
                for (game in games) {
                    val itemB = ItemGameAppBinding.inflate(inflater, binding.gamesListContainer, false)
                    itemB.tvGameName.text = game.appName
                    itemB.tvGamePkg.text = game.packageName
                    itemB.btnLaunchGameTurbo.setOnClickListener {
                        Toast.makeText(requireContext(), "กำลังเร่งประสิทธิภาพและเปิด ${game.appName}...", Toast.LENGTH_SHORT).show()
                        viewModel.applyGameOverclockNow(targetGamePkg = game.packageName, launchAfter = true)
                    }
                    itemB.btnCopyGameOcCmd.setOnClickListener {
                        val curPlan = viewModel.uiState.value.overclockPlan
                        val maxHz = viewModel.uiState.value.telemetry?.displayRefreshHz?.toInt() ?: 60
                        val cmd = viewModel.ocEngine.buildNonRootGameBoostAdbCommand(
                            gamePkg = game.packageName,
                            downscaleX100 = curPlan.targetDownscaleX100,
                            targetFps = maxHz
                        )
                        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("Nexus Game OC", cmd))
                        Toast.makeText(
                            requireContext(),
                            "คัดลอกคำสั่ง Game OC สำหรับ ${game.appName} แล้ว! นำไปรันใน LADB / Wireless ADB ได้เลย",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    binding.gamesListContainer.addView(itemB.root)
                }
            }
        }
    }

    override fun onDestroyView() {
        _binding = null
        renderedGameKeys = emptyList()
        super.onDestroyView()
    }
}
