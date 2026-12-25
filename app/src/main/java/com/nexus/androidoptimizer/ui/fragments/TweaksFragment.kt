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
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.nexus.androidoptimizer.R
import com.nexus.androidoptimizer.databinding.FragmentTweaksBinding
import com.nexus.androidoptimizer.system.AndroidOptimizerEngine
import com.nexus.androidoptimizer.ui.OptimizerViewModel
import kotlinx.coroutines.launch
import java.util.Locale

class TweaksFragment : Fragment() {

    private var _binding: FragmentTweaksBinding? = null
    private val binding get() = _binding!!
    private val viewModel: OptimizerViewModel by activityViewModels()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentTweaksBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.btnAnim10.setOnClickListener { viewModel.applyAnimationScale(1.0f) }
        binding.btnAnim05.setOnClickListener { viewModel.applyAnimationScale(0.5f) }
        binding.btnAnim025.setOnClickListener { viewModel.applyAnimationScale(0.25f) }
        binding.btnAnim00.setOnClickListener { viewModel.applyAnimationScale(0.0f) }

        binding.btnCopyAdb.setOnClickListener {
            val cmd = viewModel.uiState.value.privilegeStatus?.adbGrantCommand
                ?: "adb shell pm grant ${requireContext().packageName} android.permission.WRITE_SECURE_SETTINGS"
            copyToClipboard("Nexus ADB Grant", cmd)
        }

        binding.btnOpenDevOpts.setOnClickListener {
            openDeveloperOptions()
        }

        binding.btnArtDexopt.setOnClickListener {
            val priv = viewModel.uiState.value.privilegeStatus
            if (priv?.hasShizukuAccess == true || priv?.hasRootAccess == true) {
                viewModel.runRootCommand("cmd package bg-dexopt-job", "ART Speed Optimization")
            } else {
                copyToClipboard("ART Speed Optimization", AndroidOptimizerEngine.ADB_ART_SPEED_CMD)
            }
        }

        binding.btnTrimSystemCaches.setOnClickListener {
            val priv = viewModel.uiState.value.privilegeStatus
            if (priv?.hasShizukuAccess == true || priv?.hasRootAccess == true) {
                viewModel.runRootCommand("pm trim-caches 999999999999", "System Cache Trim")
            } else {
                copyToClipboard("System Cache Trim", AndroidOptimizerEngine.ADB_TRIM_CACHES_CMD)
            }
        }

        binding.btnRestoreDefaults.setOnClickListener {
            viewModel.restoreDefaults()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.refreshPrivileges()
                viewModel.uiState.collect { state ->
                    val priv = state.privilegeStatus
                    if (priv != null) {
                        val shizukuStr = if (priv.hasShizukuAccess) "✓ เชื่อมต่อแล้ว (สั่งงานระบบจริง 1 แตะ ไม่ต้อง Root!)" else "✗ ยังไม่เชื่อมต่อ (เปิดในแท็บ 'เร่งเกม')"
                        val secureStr = if (priv.hasWriteSecureSettings) "✓ อนุญาตแล้ว" else "✗ ยังไม่อนุญาต (หรือใช้ Shizuku แทนได้)"
                        val rootStr = if (priv.hasRootAccess) "✓ พร้อมใช้งาน (Root)" else "• ไม่ได้ Root (ใช้ Shizuku แทนได้)"
                        val sustainedStr = if (priv.supportsSustainedPerformance) "✓ รองรับ Hardware Sustained API" else "• ใช้ Dynamic Window Hints"
                        binding.tvPrivilegeDetails.text =
                            "• Shizuku (Non-Root Shell): $shizukuStr\n• WRITE_SECURE_SETTINGS: $secureStr\n• สิทธิ์ Root (su): $rootStr\n• Sustained Performance: $sustainedStr"
                        binding.tvAdbCommand.text = priv.adbGrantCommand
                    }

                    state.telemetry?.let { t ->
                        binding.tvCurrentAnimScale.text = String.format(
                            Locale.US,
                            "ค่าปัจจุบัน: Window %.2fx • Transition %.2fx • Animator %.2fx",
                            t.windowAnimScale,
                            t.transitionAnimScale,
                            t.animatorDurationScale
                        )
                    }

                    val feedback = state.lastTweakResult
                    if (feedback != null) {
                        binding.tvTweakFeedback.visibility = View.VISIBLE
                        binding.tvTweakFeedback.text = feedback.messageTh
                        binding.tvTweakFeedback.setTextColor(
                            ContextCompat.getColor(
                                requireContext(),
                                if (feedback.success) R.color.nexus_emerald else R.color.nexus_amber
                            )
                        )
                    }
                }
            }
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(requireContext(), "คัดลอกคำสั่งแล้ว: $text", Toast.LENGTH_SHORT).show()
    }

    private fun openDeveloperOptions() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))
                Toast.makeText(
                    requireContext(),
                    "แตะ Build Number 7 ครั้งเพื่อเปิด Developer Options",
                    Toast.LENGTH_LONG
                ).show()
            } catch (_: Throwable) {
                Toast.makeText(requireContext(), "ไม่สามารถเปิดหน้า Developer Options ได้", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
