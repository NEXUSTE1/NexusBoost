package com.nexus.androidoptimizer.ui.fragments

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.nexus.androidoptimizer.BuildConfig
import com.nexus.androidoptimizer.databinding.FragmentNexusEngineBinding
import com.nexus.androidoptimizer.system.AppUpdater
import com.nexus.androidoptimizer.ui.OptimizerViewModel
import kotlinx.coroutines.launch
import java.util.Locale

class NexusEngineFragment : Fragment() {

    private var _binding: FragmentNexusEngineBinding? = null
    private val binding get() = _binding!!
    private val viewModel: OptimizerViewModel by activityViewModels()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentNexusEngineBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.tvCurrentVersion.text =
            "เวอร์ชันปัจจุบัน: v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE}) • ${AppUpdater.GITHUB_REPO}"

        binding.btnCheckUpdate.setOnClickListener {
            viewModel.checkForAppUpdate()
        }

        binding.btnInstallUpdate.setOnClickListener {
            viewModel.downloadAndInstallUpdate {
                try {
                    startActivity(viewModel.appUpdater.createInstallPermissionIntent())
                } catch (_: Throwable) {
                    Toast.makeText(
                        requireContext(),
                        "กรุณาเปิดสิทธิ์ติดตั้งแอปที่ไม่รู้จักในหน้าตั้งค่า",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        binding.btnRunBench.setOnClickListener {
            viewModel.runNativeBenchmark()
        }

        val sourceChips = listOf(
            "surfaceflinger_fps.nx2" to binding.chipSrcSf,
            "continuous_oc_daemon.nx2" to binding.chipSrcDaemon,
            "game_overclock_governor.nx2" to binding.chipSrcOc,
            "frame_analyzer.nx2" to binding.chipSrcFrame,
            "memory_pressure.nx2" to binding.chipSrcMem,
            "thermal_governor.nx2" to binding.chipSrcTherm,
            "cpu_telemetry_sum.nxi" to binding.chipSrcCpu,
            "score_mixer.nxi" to binding.chipSrcMixer,
            "nexus_verification_report.json" to binding.chipSrcReport,
        )
        for ((fname, chip) in sourceChips) {
            chip.setOnClickListener { viewModel.loadNexusSource(fname) }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                kotlinx.coroutines.flow.combine(viewModel.uiState, com.nexus.androidoptimizer.ui.NexusLocale.langFlow) { s, _ -> s }.collect { state ->
                    val t = com.nexus.androidoptimizer.ui.NexusLocale::t
                    binding.tvCurrentVersion.text = t(
                        "เวอร์ชันปัจจุบัน: v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE}) • ${AppUpdater.GITHUB_REPO}",
                        "Current Version: v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE}) • ${AppUpdater.GITHUB_REPO}"
                    )

                    // In-App OTA Updater UI
                    binding.btnCheckUpdate.isEnabled = !state.isCheckingUpdate && !state.isDownloadingUpdate
                    binding.btnCheckUpdate.text = if (state.isCheckingUpdate) {
                        t("กำลังเช็กอัปเดต...", "Checking updates...")
                    } else {
                        t("ตรวจสอบเวอร์ชันใหม่", "Check for Updates")
                    }

                    if (state.updateStatusMsg.isNotBlank()) {
                        val info = state.updateInfo
                        binding.tvUpdateStatus.text = buildString {
                            append(state.updateStatusMsg)
                            if (info != null && info.hasUpdate && info.releaseNotes.isNotBlank()) {
                                append(t("\n\nรายละเอียด v${info.latestVersion}:\n", "\n\nWhat's new in v${info.latestVersion}:\n"))
                                append(info.releaseNotes.take(400))
                            }
                        }
                    }

                    val canInstallNow = state.updateInfo?.hasUpdate == true && !state.updateInfo.apkDownloadUrl.isNullOrBlank()
                    binding.btnInstallUpdate.visibility = if (canInstallNow) View.VISIBLE else View.GONE
                    binding.btnInstallUpdate.isEnabled = !state.isDownloadingUpdate
                    binding.btnInstallUpdate.text = if (state.isDownloadingUpdate) {
                        t("กำลังโหลด ${state.downloadProgressPct}%...", "Downloading ${state.downloadProgressPct}%...")
                    } else {
                        t("ดาวน์โหลด & อัปเดต v${state.updateInfo?.latestVersion ?: ""}", "Download & Update v${state.updateInfo?.latestVersion ?: ""}")
                    }

                    binding.pbUpdateDownload.visibility = if (state.isDownloadingUpdate) View.VISIBLE else View.GONE
                    binding.pbUpdateDownload.progress = state.downloadProgressPct

                    // Nexus Native Engine & Source Viewer
                    binding.tvEngineBanner.text = state.engineInfo
                    binding.tvSourceCode.text = state.selectedSourceCode
                    for ((fname, chip) in sourceChips) {
                        chip.isSelected = (state.selectedSourceFile == fname)
                    }

                    binding.btnRunBench.isEnabled = !state.isBenchmarking
                    binding.btnRunBench.text = if (state.isBenchmarking) {
                        t("กำลังรันทดสอบบน Native SoC...", "Running Native SoC Self-Test...")
                    } else {
                        t("รันทดสอบ Native & ยืนยันผลคำนวณ (Self-Test)", "Run Native Benchmark & Verification (Self-Test)")
                    }

                    val res = state.benchmarkResult
                    if (res != null) {
                        val ringMops = res.ringKopsPerSec / 1000.0
                        val pmmMops = res.pmmKopsPerSec / 1000.0
                        val statusStr = if (res.allPassed) "PASS ✓ (Bit-Exact & Zero Leaks)" else "FAIL"
                        val nx3Block = if (res.nx3EngineActive) {
                            String.format(
                                Locale.US,
                                "\n--- Nexus v3.3 (NX3) Native Engine (libnexus_nx3.so) ---\n" +
                                    "Zero-Alloc Kernel Telemetry Probe: %.1f µs/call\n" +
                                    "NEON/AVX2 SIMD frame_stats (1,024f): %.2f µs/call\n" +
                                    "Closed-Loop PSI+Thermal Daemon: %d ns/tick\n" +
                                    "Hardware CRC32C Throughput: %d MB/s | RFC3720=%s",
                                res.nx3ProbeNs / 1000.0,
                                res.nx3SimdFrameNs / 1000.0,
                                res.nx3DaemonNs,
                                res.nx3CrcMbps,
                                if (res.nx3RfcPassed) "VERIFIED ✓" else "FAIL"
                            )
                        } else {
                            "\nNX3 Native Library: Fallback Mode"
                        }
                        binding.tvBenchOutput.text = String.format(
                            Locale.US,
                            "Status: %s\n" +
                                "Native JNI Loaded: %s\n" +
                                "Lock-Free SPSC NexusRing: %.2f M ops/sec\n" +
                                "O(1) TZCNT Bitmap PMM: %.2f M ops/sec\n" +
                                "NX2 frame_analyzer (120 frames): %d ns/call\n" +
                                "NXI ARM64 NEON sum([10..80]): %d (expected 360)\n" +
                                "Z3-Proved score_mixer: sum=%d | digest=%s\n" +
                                "Total Self-Test Wall Time: %.2f ms%s",
                            statusStr,
                            when {
                                res.nx3EngineActive && res.nativeEngineActive -> "YES (libnexus_nx3.so + libnexus_opt.so)"
                                res.nx3EngineActive -> "YES (libnexus_nx3.so)"
                                res.nativeEngineActive -> "YES (libnexus_opt.so)"
                                else -> "NO (JVM Fallback)"
                            },
                            ringMops,
                            pmmMops,
                            res.nx2LatencyNs,
                            res.nxiCpuSumValue,
                            res.nxiMixerScore,
                            if (res.nxiMixerHashPassed) "VERIFIED ✓" else "MISMATCH",
                            res.totalBenchUs / 1000.0,
                            nx3Block
                        )
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
