package com.nexus.androidoptimizer.ui.fragments

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.nexus.androidoptimizer.MainActivity
import com.nexus.androidoptimizer.R
import com.nexus.androidoptimizer.databinding.FragmentGameTurboBinding
import com.nexus.androidoptimizer.databinding.ItemGameAppBinding
import com.nexus.androidoptimizer.framegen.NexusFrameGenAccessibilityService
import com.nexus.androidoptimizer.framegen.NexusFrameGenRenderer
import com.nexus.androidoptimizer.framegen.NexusFrameGenService
import com.nexus.androidoptimizer.system.NexusAutoBoostService
import com.nexus.androidoptimizer.system.OverclockTier
import com.nexus.androidoptimizer.system.ShizukuStatus
import com.nexus.androidoptimizer.ui.NexusLocale
import com.nexus.androidoptimizer.ui.NexusLocale.t
import com.nexus.androidoptimizer.ui.OptimizerUiState
import com.nexus.androidoptimizer.ui.OptimizerViewModel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.Locale

class GameTurboFragment : Fragment() {

    private var _binding: FragmentGameTurboBinding? = null
    private val binding get() = _binding!!
    private val viewModel: OptimizerViewModel by activityViewModels()

    private var renderedGameKey: String = ""

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val ctx = context ?: return@registerForActivityResult
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            val st = viewModel.uiState.value
            if (!NexusAutoBoostService.liveStatus.value.running) {
                try { NexusAutoBoostService.start(ctx) } catch (_: Throwable) {}
            }
            NexusFrameGenService.startFrameGen(
                context = ctx,
                resultCode = result.resultCode,
                data = data,
                multiplier = st.frameGenMultiplier,
                fastFlow = st.frameGenFastFlow,
            )
            val mStr = if (st.frameGenMultiplier == 0) "Auto 2–6×" else "${st.frameGenMultiplier}×"
            Toast.makeText(
                ctx,
                t(
                    "⚡ เปิด Ultra-Light FrameGen v3.6 ($mStr) แล้ว! สลับเข้าเกมได้เลย",
                    "⚡ Ultra-Light FrameGen v3.6 ($mStr) started! Switch into your game now."
                ),
                Toast.LENGTH_LONG
            ).show()
        } else {
            Toast.makeText(ctx, t("ยกเลิกการเริ่ม FrameGen", "FrameGen start canceled"), Toast.LENGTH_SHORT).show()
        }
    }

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

        // Card 1 (HERO TOP): Hardware Max FPS Boost + 4 Hardware Resolution Scale Chips + 1-Tap Reset
        binding.chipHwRes100.setOnClickListener { viewModel.selectHardwareResScale(100) }
        binding.chipHwRes75.setOnClickListener { viewModel.selectHardwareResScale(75) }
        binding.chipHwRes62.setOnClickListener { viewModel.selectHardwareResScale(62) }
        binding.chipHwRes50.setOnClickListener { viewModel.selectHardwareResScale(50) }

        binding.btnZeroLagBoost.setOnClickListener {
            val ctx = requireContext()
            val scalePct = viewModel.uiState.value.hardwareResScalePct
            viewModel.runZeroLagNativeBoost(enableFloatingHud = false)
            Toast.makeText(
                ctx,
                t(
                    "🚀 กำลังเร่งฮาร์ดแวร์เต็มสปีด (Scale ${scalePct}% + HyperOS Turbo)...",
                    "🚀 Applying Hardware Max FPS Boost (${scalePct}% Scale + HyperOS Turbo)..."
                ),
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnResetHwRes.setOnClickListener {
            viewModel.resetHardwareResolutionNow()
            Toast.makeText(
                requireContext(),
                t("🔄 กำลังคืนความละเอียดหน้าจอเดิม 100%...", "🔄 Restoring 100% native display resolution..."),
                Toast.LENGTH_SHORT
            ).show()
        }

        // Card 2: Ultra-Light FrameGen v3.6 Controls (2x Recommended, Auto 2-6x, 3x)
        binding.chipFgAuto.setOnClickListener { viewModel.selectFrameGenMultiplier(0) }
        binding.chipFg2x.setOnClickListener { viewModel.selectFrameGenMultiplier(2) }
        binding.chipFg3x.setOnClickListener { viewModel.selectFrameGenMultiplier(3) }
        binding.chipFlowBalanced.setOnClickListener { viewModel.selectFrameGenFastFlow(false) }
        binding.chipFlowFast.setOnClickListener { viewModel.selectFrameGenFastFlow(true) }

        binding.btnOpenGuideInCard.setOnClickListener {
            (activity as? MainActivity)?.openInteractiveGuide()
        }

        binding.btnToggleFrameGen.setOnClickListener {
            val ctx = requireContext()
            if (viewModel.uiState.value.frameGenLive.active) {
                NexusFrameGenService.stopAll(ctx)
                Toast.makeText(ctx, t("หยุด Nexus FrameGen แล้ว", "Nexus FrameGen stopped"), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!ensureOverlayPermission(ctx)) return@setOnClickListener

            val mpm = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
            if (mpm == null) {
                Toast.makeText(ctx, t("อุปกรณ์ไม่รองรับ MediaProjection", "MediaProjection not supported"), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val a11yOn = NexusFrameGenAccessibilityService.isConnected
            val hwScaled = viewModel.uiState.value.hardwareResApplied
            val msg = buildString {
                append(
                    t(
                        "⚡ Ultra-Light FrameGen v3.6 ใช้เชดเดอร์ FP16 + 1280p เบากว่าเดิม 4 เท่า!\n\n",
                        "⚡ Ultra-Light FrameGen v3.6 uses FP16 shaders + 1280p capture (4× lighter GPU load)!\n\n"
                    )
                )
                if (!hwScaled) {
                    append(
                        t(
                            "💡 เคล็ดลับสำคัญ: แนะนำกด '🚀 เร่งฮาร์ดแวร์เต็มสปีด' ที่ 75% หรือ 62% ด้านบนก่อน เพื่อให้การ์ดจอ Mali-G57 มีกำลังเหลือและไม่กระตุกซ้ำ!\n\n",
                            "💡 Pro Tip: Apply 75% or 62% Hardware Scale in Card 1 first so Mali-G57 has spare GPU headroom and zero stutter!\n\n"
                        )
                    )
                }
                append(
                    t(
                        "2 ขั้นตอนตอนจับภาพ:\n1) แตะเลือก 'แอปเดียว (A single app)' → เลือก Roblox หรือ Minecraft\n2) ห้ามเลือก 'ทั้งหน้าจอ' เพื่อป้องกันภาพซ้อนวนลูป!\n\n",
                        "2 capture steps:\n1) Select 'A single app' → choose Roblox or Minecraft\n2) NEVER choose 'Entire Screen' to avoid recursive blur!\n\n"
                    )
                )
                if (!a11yOn) {
                    append(
                        t(
                            "⚠️ แนะนำ: เปิด 'โหมดทึบ 100%' ก่อน เพื่อลบเงาซ้อน 22% ทำให้ภาพคมกริบไร้เบลอ!",
                            "⚠️ Recommended: Enable '100% Opacity Mode' first to remove Android's 22% translucent ghosting!"
                        )
                    )
                } else {
                    append(t("✓ โหมดภาพทึบ 100% เปิดอยู่แล้ว (พร้อมแสดงผลคมกริบ!)", "✓ 100% Opacity Mode is active (razor-sharp output ready!)"))
                }
            }
            val dlg = android.app.AlertDialog.Builder(ctx)
                .setTitle(t("เริ่ม Ultra-Light FrameGen v3.6", "Start Ultra-Light FrameGen v3.6"))
                .setMessage(msg)
                .setPositiveButton(t("เลือกแอปเกม → เริ่มเลย", "Pick Game App → Start")) { _, _ ->
                    val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice())
                    } else {
                        mpm.createScreenCaptureIntent()
                    }
                    try {
                        mediaProjectionLauncher.launch(captureIntent)
                    } catch (_: Throwable) {
                        Toast.makeText(ctx, t("เปิดหน้าต่างขอสิทธิ์จับภาพไม่สำเร็จ", "Could not open screen capture prompt"), Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton(t("ยกเลิก", "Cancel"), null)
            if (!a11yOn) {
                dlg.setNeutralButton(t("เปิดโหมดทึบ 100%", "Enable 100% Opacity")) { _, _ ->
                    try {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    } catch (_: Throwable) {
                    }
                }
            }
            dlg.show()
        }

        binding.btnToggleFloatingHud.setOnClickListener {
            val ctx = requireContext()
            val currentlyOn = viewModel.uiState.value.floatingHudEnabled
            if (currentlyOn) {
                viewModel.setFloatingHudEnabled(false)
                Toast.makeText(ctx, t("ปิดแถบลอยวัด FPS แล้ว (0% โหลดพื้นหลัง)", "Floating FPS HUD off (0% background polling)"), Toast.LENGTH_SHORT).show()
            } else {
                if (!ensureOverlayPermission(ctx)) return@setOnClickListener
                viewModel.setFloatingHudEnabled(true)
                Toast.makeText(ctx, t("📊 เปิดแถบลอยวัด FPS แล้ว (ลากย้ายตำแหน่งได้)", "📊 Floating FPS HUD enabled (drag to reposition)"), Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnEnableFullOpacityA11y.setOnClickListener {
            val ctx = requireContext()
            if (NexusFrameGenAccessibilityService.isConnected) {
                Toast.makeText(ctx, t("✓ เปิดโหมดทึบแสง 100% อยู่แล้ว!", "✓ 100% Opacity Mode is already active!"), Toast.LENGTH_SHORT).show()
            } else {
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    Toast.makeText(
                        ctx,
                        t(
                            "เลือก 'แอปที่ดาวน์โหลด' → เปิด 'Nexus FrameGen Touch Passthrough' เพื่อภาพคม 100%",
                            "Open 'Downloaded apps' → enable 'Nexus FrameGen Touch Passthrough' for 100% sharp overlay"
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                } catch (_: Throwable) {
                    Toast.makeText(ctx, t("ไม่สามารถเปิดหน้าการเข้าถึงได้", "Could not open Accessibility settings"), Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnConnectShizuku.setOnClickListener { viewModel.connectShizuku(requireContext()) }
        binding.btnRefreshShizuku.setOnClickListener {
            viewModel.refreshShizukuState()
            Toast.makeText(requireContext(), t("ตรวจสอบสถานะ Shizuku แล้ว", "Shizuku status refreshed"), Toast.LENGTH_SHORT).show()
        }
        binding.btnUnlockMaxHz.setOnClickListener { viewModel.unlockMaxRefreshRate() }
        binding.btnFixZoomedScreen.setOnClickListener { viewModel.fixZoomedGameScreens() }

        binding.chipOcOff.setOnClickListener { viewModel.selectOverclockTier(OverclockTier.OFF) }
        binding.chipOcTurbo.setOnClickListener { viewModel.selectOverclockTier(OverclockTier.TURBO) }
        binding.chipOcGame.setOnClickListener { viewModel.selectOverclockTier(OverclockTier.OVERCLOCK) }
        binding.chipOcExtreme.setOnClickListener { viewModel.selectOverclockTier(OverclockTier.EXTREME) }

        binding.chipDs100.setOnClickListener { viewModel.selectCustomDownscale(100) }
        binding.chipDs85.setOnClickListener { viewModel.selectCustomDownscale(85) }
        binding.chipDs75.setOnClickListener { viewModel.selectCustomDownscale(75) }

        binding.btnApplyGameOc.setOnClickListener {
            val firstGame = viewModel.uiState.value.installedGames
                .firstOrNull {
                    val p = it.packageName.lowercase(Locale.US)
                    p.contains("roblox") || p.contains("minecraft")
                }?.packageName
                ?: viewModel.uiState.value.installedGames.firstOrNull()?.packageName
            viewModel.applyGameOverclockNow(targetGamePkg = firstGame, launchAfter = false)
        }
        binding.btnResetOc.setOnClickListener { viewModel.restoreOverclockClocks() }

        binding.btnUnlockRestrictedSettings.setOnClickListener {
            try {
                startActivity(viewModel.ocEngine.createAppInfoSettingsIntent())
                Toast.makeText(
                    requireContext(),
                    t(
                        "แตะจุด 3 จุด (⋮) มุมขวาบน → เลือก 'อนุญาตการตั้งค่าที่จำกัด'",
                        "Tap top-right menu (⋮) → 'Allow restricted settings'"
                    ),
                    Toast.LENGTH_LONG
                ).show()
            } catch (_: Throwable) {
            }
        }
        binding.btnGrantUsageAccess.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            } catch (_: Throwable) {
                try { startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Throwable) {}
            }
        }
        binding.btnRefreshGames.setOnClickListener { viewModel.loadInstalledGames() }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.refreshShizukuState()
                combine(viewModel.uiState, NexusLocale.langFlow) { state, _ -> state }.collect { render(it) }
            }
        }
    }

    private fun ensureOverlayPermission(ctx: Context): Boolean {
        if (NexusFrameGenAccessibilityService.isConnected) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(ctx)) return true
        Toast.makeText(
            ctx,
            t(
                "กรุณาเปิดสิทธิ์ 'แสดงทับแอปอื่น' ให้ Nexus Boost แล้วกลับมาแตะอีกครั้งครับ",
                "Please enable 'Display over other apps' for Nexus Boost and tap again."
            ),
            Toast.LENGTH_LONG
        ).show()
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${ctx.packageName}")
            ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            startActivity(intent)
        } catch (_: Throwable) {
            try { startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Throwable) {}
        }
        return false
    }

    private fun render(state: OptimizerUiState) {
        val sz = state.shizukuStatus
        val curHz = state.telemetry?.displayRefreshHz?.toInt() ?: 60
        val maxHz = state.telemetry?.maxSupportedRefreshHz?.toInt() ?: curHz
        val fg = state.frameGenLive
        val auto = state.autoBoostLive
        val a11yReady = NexusFrameGenAccessibilityService.isConnected
        val lang = NexusLocale.current()
        val hwPct = state.hardwareResScalePct
        val hwGpuSave = (100 - (hwPct * hwPct) / 100).coerceAtLeast(0)

        // 1. HERO TOP CARD: Hardware Max FPS Boost (Real 1.5x-2.5x FPS Lift, 0ms Latency!)
        binding.tvZeroLagTitle.text = t("🚀 Hardware Max FPS Boost (แนะนำอันดับ 1)", "🚀 Hardware Max FPS Boost (#1 Best)")
        binding.tvHwBoostBadge.text = t("ลื่นจริง 0ms", "0ms REAL FPS")
        binding.tvZeroLagDesc.text = t(
            "ลดภาระการ์ดจอ Mali-G57 จริงสูงสุด -75% ด้วย Hardware Display Scale (เต็มจอ 100% ไร้บั๊กจอเล็ก!) + HyperOS Performance Mode + ล็อก ${maxHz}Hz + PowerHAL + ปิดโหลดพื้นหลัง 0%!",
            "Cuts real Mali-G57 GPU pixel load up to -75% via Hardware Display Scale (100% fullscreen, zero Roblox viewport bug!) + HyperOS Performance Mode + ${maxHz}Hz + PowerHAL + 0% background polling!"
        )
        binding.tvHwResLabel.text = if (hwPct < 100) {
            t(
                "ความละเอียดฮาร์ดแวร์ที่เลือก: ${hwPct}% (ลดภาระ Mali GPU -${hwGpuSave}%) → กดปุ่มเขียวเพื่อเริ่ม!",
                "Selected Hardware Scale: ${hwPct}% (-${hwGpuSave}% Mali GPU load) → Tap green button to apply!"
            )
        } else {
            t(
                "ความละเอียดฮาร์ดแวร์ที่เลือก: 100% เดิม (แนะนำเลือก 75% หรือ 62% เพื่อเพิ่ม FPS แท้ 1.5–2.5×!)",
                "Selected Hardware Scale: 100% Native (Pick 75% or 62% for a 1.5–2.5× real FPS jump!)"
            )
        }
        binding.chipHwRes100.text = t("100% 2.5K เดิม", "100% Native")
        binding.chipHwRes75.text = t("75% คมชัด (-44% GPU)", "75% FHD+ (-44%)")
        binding.chipHwRes62.text = t("62% แรงสุด (-61% GPU)", "62% HD+ (-61%)")
        binding.chipHwRes50.text = t("50% ลื่นสุด (-75% GPU)", "50% 720p (-75%)")
        binding.chipHwRes100.isSelected = hwPct == 100
        binding.chipHwRes75.isSelected = hwPct == 75
        binding.chipHwRes62.isSelected = hwPct == 62
        binding.chipHwRes50.isSelected = hwPct == 50

        binding.tvZeroLagStatus.text = when {
            state.hardwareResApplied && sz.isReady -> t(
                "✓ เปิด Hardware Boost อยู่ (${hwPct}% • -${hwGpuSave}% GPU) • จอ ${curHz}/${maxHz}Hz • 0% พื้นหลัง",
                "✓ Hardware Boost Active (${hwPct}% • -${hwGpuSave}% GPU) • ${curHz}/${maxHz}Hz • 0% Polling"
            )
            sz.isReady -> t(
                "● Shizuku พร้อม (${curHz}/${maxHz}Hz) • เลือก 75% หรือ 62% แล้วกดปุ่มเขียวด้านล่าง!",
                "● Shizuku ready (${curHz}/${maxHz}Hz) • Pick 75% or 62% and tap the green button!"
            )
            else -> t(
                "● เชื่อม Shizuku ด้านล่างเพื่อเปิด Hardware Scale (-44% ถึง -75% GPU) + HyperOS Turbo",
                "● Connect Shizuku below to unlock Hardware Scale (-44% to -75% GPU) + HyperOS Turbo"
            )
        }
        binding.btnZeroLagBoost.isEnabled = !state.isApplyingOc
        binding.btnZeroLagBoost.text = if (state.isApplyingOc) {
            t("กำลังเร่งฮาร์ดแวร์ + HyperOS Turbo...", "Applying Hardware Boost + HyperOS Turbo...")
        } else if (hwPct < 100) {
            t("🚀 เร่งฮาร์ดแวร์เต็มสปีด (${hwPct}% • -${hwGpuSave}% GPU + ${maxHz}Hz)", "🚀 Hardware Max Boost (${hwPct}% • -${hwGpuSave}% GPU + ${maxHz}Hz)")
        } else {
            t("🚀 เร่งฮาร์ดแวร์เต็มสปีด (HyperOS Turbo + ${maxHz}Hz)", "🚀 Hardware Max Boost (HyperOS Turbo + ${maxHz}Hz)")
        }
        binding.btnResetHwRes.isEnabled = !state.isApplyingOc
        binding.btnResetHwRes.text = if (state.hardwareResApplied) {
            t("🔄 คืนจอเดิม 100% ตอนนี้ (Reset 2.5K)", "🔄 Restore 100% Native Screen Now")
        } else {
            t("🔄 คืนจอเดิม 100% (Reset Native 2.5K)", "🔄 Reset 100% Native Resolution")
        }
        binding.btnToggleFloatingHud.text = if (state.floatingHudEnabled || fg.active) {
            t("✓ แถบวัด FPS เปิดอยู่", "✓ FPS HUD Active")
        } else {
            t("📊 แถบลอยวัด FPS", "📊 Floating FPS HUD")
        }
        binding.btnUnlockMaxHz.text = if (curHz >= maxHz && maxHz > 60) {
            t("✓ จอ ${curHz}Hz ล็อกแล้ว", "✓ ${curHz}Hz Locked")
        } else {
            t("⚡ ล็อกจอ ${maxHz}Hz", "⚡ Lock ${maxHz}Hz")
        }
        binding.btnFixZoomedScreen.text = t(
            "🔧 ล้างค่า Game Downscale เก่า (แก้บั๊กจอเกมเล็ก)",
            "🔧 Clear Legacy Game Downscale (Fix Small Viewport)"
        )
        if (state.shizukuFeedbackMsg.isNotBlank()) {
            binding.tvShizukuFeedback.visibility = View.VISIBLE
            binding.tvShizukuFeedback.text = state.shizukuFeedbackMsg
        } else {
            binding.tvShizukuFeedback.visibility = View.GONE
        }

        // 2. Ultra-Light FrameGen v3.6 Card (4x Lighter FP16 • Optional After Hardware Scale)
        binding.tvFgTitle.text = t("⚡ FrameGen v3.6 (เบากว่าเดิม 4× • เสริม)", "⚡ FrameGen v3.6 (4× Lighter • Optional)")
        binding.tvFgBadge.text = t("FP16 เบา 4×", "4× LIGHTER")
        binding.tvFgDesc.text = t(
            "เชดเดอร์ FP16 + จับภาพ 1280p/960p เบากว่า v3.5 ถึง 4 เท่า!\n*แนะนำ: เปิด Hardware Scale 75% หรือ 62% ด้านบนก่อนเสมอ เพื่อให้ Mali-G57 เหลือแรงพอและไม่กระตุก + เปิด 'ทึบ 100%' และเลือก 'แอปเดียว'",
            "Mixed-precision FP16 + 1280p/960p capture — 4× lighter GPU load than v3.5!\n*Tip: Apply 75% or 62% Hardware Scale above first so Mali-G57 has spare GPU headroom + enable '100% Opacity' & pick 'A single app'."
        )
        binding.chipFg2x.text = t("2× เบาสุด (แนะนำ)", "2× Light (Best)")
        binding.chipFgAuto.text = "Auto 2–6×"
        binding.chipFg3x.text = "3×"
        binding.chipFlowBalanced.text = t("✨ 1280p คมชัด", "✨ 1280p Crisp")
        binding.chipFlowFast.text = t("⚡ 960p เบาสุด", "⚡ 960p Ultra-Fast")

        binding.chipFgAuto.isSelected = state.frameGenMultiplier == 0
        binding.chipFg2x.isSelected = state.frameGenMultiplier == 2
        binding.chipFg3x.isSelected = state.frameGenMultiplier == 3
        binding.chipFlowBalanced.isSelected = !state.frameGenFastFlow
        binding.chipFlowFast.isSelected = state.frameGenFastFlow

        binding.tvFrameGenStatus.text = if (fg.lastErrorTh != null) {
            "⚠ ${fg.statusTh}: ${fg.lastErrorTh}"
        } else {
            "● ${fg.statusTh}"
        }
        binding.tvFrameGenStatus.setTextColor(
            ContextCompat.getColor(
                requireContext(),
                when {
                    fg.lastErrorTh != null -> R.color.nexus_coral
                    fg.active -> R.color.nexus_emerald
                    else -> R.color.nexus_cyan
                }
            )
        )

        val liveRealFps = when {
            fg.active && fg.realFps > 0.5f -> fg.realFps
            auto.realGameFps != null && auto.realGameFps > 0.5f -> auto.realGameFps
            state.realGameFps != null && state.realGameFps.realFps > 0.5f -> state.realGameFps.realFps
            else -> null
        }
        val realStr = liveRealFps?.let { String.format(Locale.US, "%.1f FPS", it) } ?: t("-- (รอเข้าเกม)", "-- (Enter game)")
        val genStr = when {
            !fg.active -> t("-- (ปิดอยู่)", "-- (Off)")
            fg.bypassReason == NexusFrameGenRenderer.BYPASS_SMOOTH -> t("เต็มจอ ${maxHz}Hz แล้ว", "Maxed ${maxHz}Hz")
            fg.bypassReason == NexusFrameGenRenderer.BYPASS_THERMAL -> t("พักกันร้อนจัด", "Thermal Guard")
            fg.generatedFps > 0.5f -> String.format(Locale.US, "%.1f FPS (%d×)", fg.generatedFps, fg.effectiveMultiplier)
            else -> t("รอเฟรมเกม...", "Waiting...")
        }
        val totalDrops = maxOf(fg.fpsDropEvents, auto.fpsDropCount)
        val dropStr = when (maxOf(fg.fpsDropLevel, auto.fpsDropLevel)) {
            2 -> t("⚠ ตกหนัก (สะสม $totalDrops ครั้ง)", "⚠ Heavy Dip ($totalDrops total)")
            1 -> t("⚠ เฟรมตก (สะสม $totalDrops ครั้ง)", "⚠ Minor Dip ($totalDrops total)")
            else -> t("✓ ปกติ (สะสม $totalDrops ครั้ง)", "✓ Smooth ($totalDrops total)")
        }
        val overlayStr = if (a11yReady) {
            t("100% Opacity (คมกริบไร้เงาซ้อน!)", "100% Opacity (Zero Ghost Blur!)")
        } else {
            t("78% Safe Touch (แนะนำกดเปิด 'ทึบ 100%')", "78% Safe Touch (Enable 100% Opacity!)")
        }
        val gpuStr = when {
            fg.active && fg.bypassActive -> "0.00 ms (Idle)"
            fg.active && fg.gpuPassMs > 0f -> String.format(Locale.US, "%.2f ms (%dx%d FP16)", fg.gpuPassMs, fg.captureWidth, fg.captureHeight)
            else -> "NX3 v3.6 FP16 Ultra-Light (4× Lighter)"
        }

        binding.tvFrameGenMetrics.text = buildString {
            append("Real FPS:  $realStr  |  Output: $genStr\n")
            append("FPS Watch: $dropStr\n")
            append("GPU Pipe:  $gpuStr\n")
            append("Sharpness: $overlayStr")
        }

        val reqLabel = if (state.frameGenMultiplier == 0) "Auto 2–6×" else "${state.frameGenMultiplier}×"
        binding.btnToggleFrameGen.text = if (fg.active) {
            t("■ หยุด FrameGen v3.6 (${fg.effectiveMultiplier}×)", "■ Stop FrameGen v3.6 (${fg.effectiveMultiplier}×)")
        } else {
            t("⚡ เปิด Ultra-Light FrameGen v3.6 ($reqLabel)", "⚡ Start Ultra-Light FrameGen v3.6 ($reqLabel)")
        }
        binding.btnEnableFullOpacityA11y.text = if (a11yReady) {
            t("✓ ทึบ 100% เปิดแล้ว", "✓ 100% Opacity Active")
        } else {
            t("🔓 ทึบ 100% (ลดเบลอ)", "🔓 100% Opacity (Sharp)")
        }
        binding.btnOpenGuideInCard.text = t("📖 วิธีใช้งาน & ตั้งค่า", "📖 Usage & Setup Guide")

        // 3. Shizuku Connection Card
        binding.tvShizukuTitle.text = t(
            "🔌 Shizuku Direct Shell (Android 14–16 ไม่ต้อง Root)",
            "🔌 Shizuku Direct Shell (Android 14–16 Non-Root)"
        )
        binding.tvShizukuDesc.text = t(
            "เชื่อม Shizuku เพื่อปลดล็อก ${maxHz}Hz, PowerHAL Fixed-Performance, Game Mode Performance, คอมไพล์เกม ART Speed (-m speed) และวัด FPS เกมจริงจาก SurfaceFlinger!",
            "Connect Shizuku to unlock ${maxHz}Hz, PowerHAL Fixed-Performance, Game Mode Performance, ART Speed compile (-m speed), and live SurfaceFlinger FPS!"
        )
        val szLabel = when (sz) {
            ShizukuStatus.NOT_INSTALLED -> t("ยังไม่ติดตั้ง Shizuku", "Shizuku not installed")
            ShizukuStatus.STOPPED -> t("Shizuku ยังไม่เปิดทำงาน", "Shizuku service stopped")
            ShizukuStatus.NEED_PERMISSION -> t("รอผู้ใช้กดอนุญาตสิทธิ์ Shizuku", "Waiting for Shizuku permission")
            ShizukuStatus.CONNECTING -> t("กำลังเชื่อม Shizuku...", "Connecting to Shizuku...")
            ShizukuStatus.READY_SHELL -> t("✓ เชื่อมต่อ Shizuku แล้ว (UID 2000 พร้อมทันที!)", "✓ Shizuku Connected (UID 2000 Direct Shell Ready!)")
            ShizukuStatus.READY_ROOT -> t("✓ เชื่อมต่อ Shizuku แล้ว (UID 0 Root พร้อมทันที!)", "✓ Shizuku Connected (UID 0 Root Ready!)")
        }
        binding.tvShizukuStatus.text = "● $szLabel"
        binding.tvShizukuStatus.setTextColor(
            ContextCompat.getColor(
                requireContext(),
                when {
                    sz.isReady -> R.color.nexus_emerald
                    sz == ShizukuStatus.CONNECTING -> R.color.nexus_cyan
                    else -> R.color.nexus_amber
                }
            )
        )
        binding.btnConnectShizuku.text = when (sz) {
            ShizukuStatus.NOT_INSTALLED -> t("ติดตั้งแอป Shizuku (ฟรี)", "Install Shizuku (Free)")
            ShizukuStatus.STOPPED -> t("เปิดแอป Shizuku (กดเริ่ม)", "Open Shizuku App")
            ShizukuStatus.NEED_PERMISSION -> t("กดอนุญาต Shizuku (1 แตะ)", "Grant Shizuku Permission")
            ShizukuStatus.CONNECTING -> t("กำลังเชื่อมต่อ...", "Connecting...")
            ShizukuStatus.READY_SHELL, ShizukuStatus.READY_ROOT -> t("✓ Shizuku พร้อมใช้งานแล้ว!", "✓ Shizuku Connected!")
        }
        binding.btnRefreshShizuku.text = t("เช็กสถานะ", "Check")

        // 4. OC Tiers & Safe Screen Scale Pills
        val tier = state.selectedOcTier
        binding.tvOcCardTitle.text = t("⚙️ Nexus NX3 Game Overclock Governor", "⚙️ Nexus NX3 Game Overclock Governor")
        binding.chipOcOff.text = t("ปิด OC", "Off")
        binding.chipOcOff.isSelected = tier == OverclockTier.OFF
        binding.chipOcTurbo.isSelected = tier == OverclockTier.TURBO
        binding.chipOcGame.isSelected = tier == OverclockTier.OVERCLOCK
        binding.chipOcExtreme.isSelected = tier == OverclockTier.EXTREME
        binding.tvOcTierDesc.text = when (tier) {
            OverclockTier.OFF -> t("ปกติ (ปิด OC): ปล่อยระบบจัดการตามมาตรฐาน OS", "Off: Standard OS scheduling")
            OverclockTier.TURBO -> t("Smooth Turbo: ลดความหน่วงเฟรม + พื้น CPU 55% + Game Mode", "Smooth Turbo: 55% CPU floor + Game Mode")
            OverclockTier.OVERCLOCK -> t("Game Overclock: Performance Mode + พื้น CPU 78% + GPU High", "Game Overclock: Performance Mode + 78% CPU floor + GPU High")
            OverclockTier.EXTREME -> t("Extreme OC: พื้น CPU 92% + GPU Max + Fixed-Perf (กันร้อนอัตโนมัติ)", "Extreme OC: 92% CPU floor + GPU Max + Fixed-Perf (Thermal Guard)")
        }

        binding.tvDsLabel.text = t(
            "ความคมชัดจอเรนเดอร์ (แนะนำ 1.0x เต็มจอคมกริบสำหรับ Roblox & Minecraft)",
            "Render Resolution Scale (1.0x Native recommended for Roblox & Minecraft)"
        )
        binding.chipDs100.text = t("1.0x คมสุด", "1.0x Native")
        val ds = state.customDownscaleX100
        binding.chipDs100.isSelected = ds == 100 || ds == 0
        binding.chipDs85.isSelected = ds == 85
        binding.chipDs75.isSelected = ds == 75

        val plan = state.overclockPlan
        val gpuName = when (plan.targetGpuTier) {
            2 -> "MAX PERFORMANCE"
            1 -> "HIGH"
            else -> "AUTO"
        }
        val modeDesc = when {
            state.privilegeStatus?.hasRootAccess == true -> "ROOT KERNEL OC"
            sz.isReady -> "SHIZUKU ZERO-STUTTER OC (Android ${Build.VERSION.RELEASE})"
            else -> "NON-ROOT AUTO TURBO"
        }
        binding.tvOcModeBanner.text = t("โหมดอุปกรณ์: $modeDesc", "Device Mode: $modeDesc")
        val gpuPixelSave = (100 - (plan.targetDownscaleX100 * plan.targetDownscaleX100) / 100).coerceAtLeast(0)
        binding.tvOcTargets.text = buildString {
            append("Display Refresh Rate:  ${curHz} Hz / Max ${maxHz} Hz\n")
            append("NX3 CPU Min Floor:     ${plan.targetCpuMinPct}% | GPU: $gpuName\n")
            append("Render Sharpness:      ${plan.targetDownscaleX100}% (-${gpuPixelSave}% GPU px)\n")
            append("Android OS FPS Limit:  UNCAPPED\n")
            append("PowerHAL Fixed-Perf:   ${if (plan.fixedPerfMode) "ENABLED" else "OFF"}\n")
            append("Thermal Safety Guard:  ${if (plan.thermalGuardActive) "ACTIVE" else "SAFE"}")
        }

        binding.btnApplyGameOc.isEnabled = !state.isApplyingOc
        binding.btnApplyGameOc.text = if (state.isApplyingOc) {
            t("กำลังตั้งค่า...", "Applying...")
        } else {
            t("เปิดเร่งเกม + ล็อก ${maxHz}Hz", "Apply Game OC + ${maxHz}Hz")
        }
        binding.btnResetOc.text = t("คืนค่าปกติ", "Reset")

        val ocRes = state.lastOcResult
        if (ocRes != null) {
            binding.tvOcResult.visibility = View.VISIBLE
            binding.tvOcResult.text = ocRes.summaryTh
        } else {
            binding.tvOcResult.visibility = View.GONE
        }

        // 5. Usage Access Card
        binding.tvUsageAccessTitle.text = t(
            "ตรวจจับเกมอัตโนมัติ & สิทธิ์เสริม Android 13–16",
            "Auto Game Detection & Optional Android 13–16 Access"
        )
        if (state.hasUsageStatsAccess) {
            binding.tvUsageAccessStatus.text = t(
                "✓ อนุญาต Usage Access แล้ว — ตรวจจับเปิด/ปิดเกมอัตโนมัติได้ทันที",
                "✓ Usage Access granted — instant automatic game detection active"
            )
            binding.tvUsageAccessStatus.setTextColor(ContextCompat.getColor(requireContext(), R.color.nexus_emerald))
            binding.btnUnlockRestrictedSettings.visibility = View.GONE
            binding.btnGrantUsageAccess.visibility = View.GONE
        } else {
            binding.tvUsageAccessStatus.text = t(
                "✓ Shizuku และ Boost ทำงานใน Roblox & Minecraft ได้ทันทีโดยไม่ต้องเปิดสิทธิ์นี้ (เสริมเท่านั้น)",
                "✓ Shizuku & Boost work in Roblox & Minecraft without this permission (optional)."
            )
            binding.tvUsageAccessStatus.setTextColor(ContextCompat.getColor(requireContext(), R.color.nexus_emerald))
            binding.btnUnlockRestrictedSettings.visibility = View.VISIBLE
            binding.btnGrantUsageAccess.visibility = View.VISIBLE
            binding.btnUnlockRestrictedSettings.text = t(
                "1. เปิดหน้าข้อมูลแอป (⋮ → อนุญาตการตั้งค่าที่จำกัด)",
                "1. Open App Info (⋮ → Allow restricted settings)"
            )
            binding.btnGrantUsageAccess.text = t(
                "2. เปิดสิทธิ์ Usage Access (ตัวเลือกเสริม)",
                "2. Grant Usage Access (Optional)"
            )
        }

        // 6. Installed Games List
        val games = state.installedGames
        binding.tvGamesHeader.text = t("🎮 เกมที่พบในเครื่อง (${games.size} เกม)", "🎮 Installed Games (${games.size})")
        binding.btnRefreshGames.text = t("รีเฟรช", "Refresh")
        val canDirectExec = sz.isReady || state.privilegeStatus?.hasRootAccess == true
        val renderSig = "$lang|${games.joinToString(",") { it.packageName }}|$canDirectExec|${state.isOptimizingGamePkg ?: ""}|$maxHz"
        if (renderSig != renderedGameKey) {
            renderedGameKey = renderSig
            binding.gamesListContainer.removeAllViews()
            if (games.isEmpty()) {
                val emptyTv = TextView(requireContext()).apply {
                    text = t(
                        "ยังไม่พบเกมที่จัดหมวดหมู่ไว้ในเครื่อง — สามารถกดปุ่ม '🚀 เร่ง Roblox & Minecraft เต็มสปีด' ด้านบนได้เลยครับ",
                        "No categorized games detected yet — you can use '🚀 Max Boost Roblox & Minecraft' above directly."
                    )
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
                    itemB.btnLaunchGameTurbo.text = t("เปิดเกม Turbo", "Launch Turbo")
                    itemB.btnLaunchGameTurbo.setOnClickListener {
                        Toast.makeText(
                            requireContext(),
                            t("กำลังเร่ง + เปิด ${game.appName}...", "Boosting & launching ${game.appName}..."),
                            Toast.LENGTH_SHORT
                        ).show()
                        viewModel.applyGameOverclockNow(targetGamePkg = game.packageName, launchAfter = true)
                    }

                    val isThisOptimizing = state.isOptimizingGamePkg == game.packageName
                    if (canDirectExec) {
                        itemB.btnCopyGameOcCmd.isEnabled = state.isOptimizingGamePkg == null
                        itemB.btnCopyGameOcCmd.text = if (isThisOptimizing) {
                            t("กำลัง Speed Compile...", "Speed Compiling...")
                        } else {
                            t("⚡ คอมไพล์ Speed + เปิดเกม", "⚡ Speed Compile + Launch")
                        }
                        itemB.btnCopyGameOcCmd.setTextColor(ContextCompat.getColor(requireContext(), R.color.nexus_emerald))
                        itemB.btnCopyGameOcCmd.setOnClickListener {
                            viewModel.optimizeSpecificGameViaShizuku(game.packageName, game.appName)
                        }
                    } else {
                        itemB.btnCopyGameOcCmd.isEnabled = true
                        itemB.btnCopyGameOcCmd.text = t("คัดลอกคำสั่ง OC (ADB)", "Copy ADB OC Command")
                        itemB.btnCopyGameOcCmd.setTextColor(ContextCompat.getColor(requireContext(), R.color.nexus_cyan))
                        itemB.btnCopyGameOcCmd.setOnClickListener {
                            val curPlan = viewModel.uiState.value.overclockPlan
                            val cmd = viewModel.ocEngine.buildNonRootGameBoostAdbCommand(
                                gamePkg = game.packageName,
                                downscaleX100 = curPlan.targetDownscaleX100,
                                targetHz = maxHz
                            )
                            val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("Nexus Game OC", cmd))
                            Toast.makeText(
                                requireContext(),
                                t("คัดลอกคำสั่ง Game OC แล้ว!", "Copied Game OC ADB command!"),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    binding.gamesListContainer.addView(itemB.root)
                }
            }
        }
    }

    override fun onDestroyView() {
        _binding = null
        renderedGameKey = ""
        super.onDestroyView()
    }
}
