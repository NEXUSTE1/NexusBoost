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
import com.nexus.androidoptimizer.R
import com.nexus.androidoptimizer.databinding.FragmentGameTurboBinding
import com.nexus.androidoptimizer.databinding.ItemGameAppBinding
import com.nexus.androidoptimizer.framegen.NexusFrameGenAccessibilityService
import com.nexus.androidoptimizer.framegen.NexusFrameGenService
import com.nexus.androidoptimizer.system.NexusAutoBoostService
import com.nexus.androidoptimizer.system.OverclockTier
import com.nexus.androidoptimizer.system.ShizukuStatus
import com.nexus.androidoptimizer.ui.OptimizerUiState
import com.nexus.androidoptimizer.ui.OptimizerViewModel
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
            Toast.makeText(
                ctx,
                "⚡ เปิด Nexus FrameGen ${st.frameGenMultiplier}× แล้ว! สลับเข้าเกมได้เลย (กด ✕ บนแถบลอยเพื่อหยุดได้ทุกเมื่อ)",
                Toast.LENGTH_LONG
            ).show()
        } else {
            Toast.makeText(ctx, "ยกเลิกการเริ่ม FrameGen", Toast.LENGTH_SHORT).show()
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

        // Real-Time FrameGen + Floating FPS Drop Monitor controls
        binding.chipFg2x.setOnClickListener { viewModel.selectFrameGenMultiplier(2) }
        binding.chipFg3x.setOnClickListener { viewModel.selectFrameGenMultiplier(3) }
        binding.chipFlowFast.setOnClickListener { viewModel.selectFrameGenFastFlow(true) }
        binding.chipFlowBalanced.setOnClickListener { viewModel.selectFrameGenFastFlow(false) }

        binding.btnToggleFrameGen.setOnClickListener {
            val ctx = requireContext()
            if (viewModel.uiState.value.frameGenLive.active) {
                NexusFrameGenService.stopAll(ctx)
                Toast.makeText(ctx, "หยุด Nexus FrameGen แล้ว", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!ensureOverlayPermission(ctx)) return@setOnClickListener

            val mpm = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
            if (mpm == null) {
                Toast.makeText(ctx, "อุปกรณ์ไม่รองรับ MediaProjection", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val a11yOn = NexusFrameGenAccessibilityService.isConnected
            val msg = buildString {
                append("⚠️ สำคัญมาก — ห้ามเลือก 'ทั้งหน้าจอ' (Entire Screen) เพราะภาพจะเบลอซ้อนวนลูปและหันหนืด!\n\n")
                append("ในหน้าต่างถัดไป ให้ทำตาม 2 ขั้นตอนนี้:\n")
                append("1) แตะช่องด้านบน เปลี่ยนเป็น 'แอปเดียว (A single app)'\n")
                append("2) กดเลือกเกมที่จะเล่น (เช่น Roblox)\n\n")
                if (!a11yOn) {
                    append("💡 แนะนำ: เปิด 'โหมดทึบ 100%' ก่อนจะช่วยให้ภาพคมกริบไม่เห็นเงาซ้อน 22% และหันจอลื่นขึ้นมาก!")
                } else {
                    append("✓ โหมดภาพทึบ 100% เปิดอยู่แล้ว (พร้อมแทรกเฟรมคมชัดสูงสุด!)")
                }
            }
            val dlg = android.app.AlertDialog.Builder(ctx)
                .setTitle("ตั้งค่าก่อนเริ่ม Nexus FrameGen v3.2")
                .setMessage(msg)
                .setPositiveButton("เข้าใจแล้ว → เลือกแอปเกม") { _, _ ->
                    val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice())
                    } else {
                        mpm.createScreenCaptureIntent()
                    }
                    try {
                        mediaProjectionLauncher.launch(captureIntent)
                    } catch (_: Throwable) {
                        Toast.makeText(ctx, "เปิดหน้าต่างขอสิทธิ์จับภาพไม่สำเร็จ", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("ยกเลิก", null)
            if (!a11yOn) {
                dlg.setNeutralButton("เปิดโหมดทึบ 100%") { _, _ ->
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
                Toast.makeText(ctx, "ปิดแถบลอยวัด FPS แล้ว", Toast.LENGTH_SHORT).show()
            } else {
                if (!ensureOverlayPermission(ctx)) return@setOnClickListener
                viewModel.setFloatingHudEnabled(true)
                Toast.makeText(ctx, "📊 เปิดแถบลอยวัด FPS & แจ้งเตือนเฟรมตกแล้ว (ลากย้ายตำแหน่งได้)", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnEnableFullOpacityA11y.setOnClickListener {
            val ctx = requireContext()
            if (NexusFrameGenAccessibilityService.isConnected) {
                Toast.makeText(ctx, "✓ เปิดโหมดทึบแสง 100% (Accessibility Touch Passthrough) อยู่แล้ว!", Toast.LENGTH_SHORT).show()
            } else {
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    Toast.makeText(
                        ctx,
                        "เลือก 'แอปที่ดาวน์โหลด' → เปิด 'Nexus FrameGen Touch Passthrough' สำหรับโหมดภาพทึบ 100%",
                        Toast.LENGTH_LONG
                    ).show()
                } catch (_: Throwable) {
                    Toast.makeText(ctx, "ไม่สามารถเปิดหน้าการเข้าถึง (Accessibility) ได้", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnConnectShizuku.setOnClickListener {
            viewModel.connectShizuku(requireContext())
        }
        binding.btnRefreshShizuku.setOnClickListener {
            viewModel.refreshShizukuState()
            Toast.makeText(requireContext(), "ตรวจสอบสถานะ Shizuku แล้ว", Toast.LENGTH_SHORT).show()
        }
        binding.btnUnlockMaxHz.setOnClickListener {
            viewModel.unlockMaxRefreshRate()
        }
        binding.btnFixZoomedScreen.setOnClickListener {
            viewModel.fixZoomedGameScreens()
        }

        binding.chipOcOff.setOnClickListener { viewModel.selectOverclockTier(OverclockTier.OFF) }
        binding.chipOcTurbo.setOnClickListener { viewModel.selectOverclockTier(OverclockTier.TURBO) }
        binding.chipOcGame.setOnClickListener { viewModel.selectOverclockTier(OverclockTier.OVERCLOCK) }
        binding.chipOcExtreme.setOnClickListener { viewModel.selectOverclockTier(OverclockTier.EXTREME) }

        binding.chipDs100.setOnClickListener { viewModel.selectCustomDownscale(100) }
        binding.chipDs85.setOnClickListener { viewModel.selectCustomDownscale(85) }
        binding.chipDs75.setOnClickListener { viewModel.selectCustomDownscale(75) }

        binding.btnApplyGameOc.setOnClickListener {
            val firstGame = viewModel.uiState.value.installedGames
                .firstOrNull { it.packageName.contains("roblox", ignoreCase = true) }?.packageName
                ?: viewModel.uiState.value.installedGames.firstOrNull()?.packageName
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
                viewModel.refreshShizukuState()
                viewModel.uiState.collect { render(it) }
            }
        }
    }

    private fun ensureOverlayPermission(ctx: Context): Boolean {
        if (NexusFrameGenAccessibilityService.isConnected) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(ctx)) return true
        Toast.makeText(
            ctx,
            "กรุณาเปิดสิทธิ์ 'แสดงทับแอปอื่น' ให้ Nexus Boost แล้วกลับมาแตะปุ่มนี้อีกครั้งครับ",
            Toast.LENGTH_LONG
        ).show()
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${ctx.packageName}")
            ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            startActivity(intent)
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (_: Throwable) {
            }
        }
        return false
    }

    private fun render(state: OptimizerUiState) {
        // 0. Real-Time FrameGen & FPS Drop Monitor Card
        val fg = state.frameGenLive
        val auto = state.autoBoostLive
        val a11yReady = NexusFrameGenAccessibilityService.isConnected
        binding.chipFg2x.isSelected = state.frameGenMultiplier == 2
        binding.chipFg3x.isSelected = state.frameGenMultiplier == 3
        binding.chipFlowFast.isSelected = state.frameGenFastFlow
        binding.chipFlowBalanced.isSelected = !state.frameGenFastFlow

        binding.tvFrameGenStatus.text = if (fg.lastErrorTh != null) {
            "⚠ ${fg.statusTh}: ${fg.lastErrorTh}"
        } else {
            "● ${fg.statusTh}"
        }
        binding.tvFrameGenStatus.setTextColor(
            ContextCompat.getColor(
                requireContext(),
                when {
                    fg.lastErrorTh != null || fg.fpsDropLevel >= 2 -> R.color.nexus_coral
                    fg.fpsDropLevel == 1 -> R.color.nexus_amber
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
        val realStr = liveRealFps?.let { String.format(Locale.US, "%.1f FPS", it) } ?: "-- (รอเข้าเกม)"
        val genStr = if (fg.active && fg.generatedFps > 0.5f) {
            String.format(Locale.US, "%.1f FPS (%d×)", fg.generatedFps, fg.effectiveMultiplier)
        } else "--"
        val totalDrops = maxOf(fg.fpsDropEvents, auto.fpsDropCount)
        val dropStr = when (maxOf(fg.fpsDropLevel, auto.fpsDropLevel)) {
            2 -> "⚠ ตกหนัก! (พบสะสม $totalDrops ครั้ง)"
            1 -> "⚠ เฟรมตก (พบสะสม $totalDrops ครั้ง)"
            else -> "✓ ปกติ (พบสะสม $totalDrops ครั้ง)"
        }
        val overlayStr = if (a11yReady) "Trusted 100% Opacity (Accessibility)" else "Auto Safe Touch (78% Opacity)"
        val gpuStr = if (fg.active && fg.gpuPassMs > 0f) {
            String.format(Locale.US, "%.2f ms (%dx%d)", fg.gpuPassMs, fg.captureWidth, fg.captureHeight)
        } else "พร้อมทำงาน (Mali FP16 Optical Flow)"

        binding.tvFrameGenMetrics.text = buildString {
            append("Real Game FPS: $realStr  |  Gen FPS: $genStr\n")
            append("FPS Drop Watch: $dropStr\n")
            append("GPU Pipeline:   $gpuStr\n")
            append("Touch Overlay:  $overlayStr")
        }

        binding.btnToggleFrameGen.text = if (fg.active) {
            "■ หยุด Nexus Frame Gen (${fg.effectiveMultiplier}×)"
        } else {
            "⚡ เปิด Frame Gen เรียลไทม์ (${state.frameGenMultiplier}×) + จับ FPS ตก"
        }
        binding.btnToggleFloatingHud.text = if (state.floatingHudEnabled || fg.active) {
            "✓ แถบลอย FPS เปิดอยู่ (แตะเพื่อปิด)"
        } else {
            "📊 แถบลอยวัด FPS & เฟรมตก"
        }
        binding.btnEnableFullOpacityA11y.text = if (a11yReady) {
            "✓ ทึบแสง 100% เปิดแล้ว"
        } else {
            "🔓 โหมดทึบ 100% (เสริม)"
        }

        // 1. Shizuku 1-Tap Connection Card & Max Hardware Refresh Rate Unlocker
        val sz = state.shizukuStatus
        val curHz = state.telemetry?.displayRefreshHz?.toInt() ?: 60
        val maxHz = state.telemetry?.maxSupportedRefreshHz?.toInt() ?: curHz
        binding.tvShizukuStatus.text = "● สถานะ: ${sz.labelTh}"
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
            ShizukuStatus.NOT_INSTALLED -> "ติดตั้งแอป Shizuku (ฟรี • Play Store)"
            ShizukuStatus.STOPPED -> "เปิดแอป Shizuku (กด 'เริ่มทำงาน')"
            ShizukuStatus.NEED_PERMISSION -> "กดอนุญาตสิทธิ์ Shizuku (1 แตะ)"
            ShizukuStatus.CONNECTING -> "กำลังเชื่อมต่อ Shizuku..."
            ShizukuStatus.READY_SHELL, ShizukuStatus.READY_ROOT -> "✓ Shizuku พร้อมใช้งานแล้ว!"
        }
        binding.btnUnlockMaxHz.text = if (curHz >= maxHz && maxHz > 60) {
            "✓ จอวิ่งสูงสุด ${curHz} Hz แล้ว! (กดซ้ำเพื่อล็อกไม่ให้ลด Hz)"
        } else if (maxHz > 60) {
            "⚡ ปลดล็อกจอ ${curHz}Hz → ${maxHz}Hz ทันที (ทะลุ 60 FPS!)"
        } else {
            "⚡ ล็อกจอสูงสุด ${maxHz}Hz + ปิดโหมดลดเฟรมเรต"
        }
        if (state.shizukuFeedbackMsg.isNotBlank()) {
            binding.tvShizukuFeedback.visibility = View.VISIBLE
            binding.tvShizukuFeedback.text = state.shizukuFeedbackMsg
        } else {
            binding.tvShizukuFeedback.visibility = View.GONE
        }

        // 2. OC Tiers & Safe Screen Scale Pills
        val tier = state.selectedOcTier
        binding.chipOcOff.isSelected = tier == OverclockTier.OFF
        binding.chipOcTurbo.isSelected = tier == OverclockTier.TURBO
        binding.chipOcGame.isSelected = tier == OverclockTier.OVERCLOCK
        binding.chipOcExtreme.isSelected = tier == OverclockTier.EXTREME
        binding.tvOcTierDesc.text = "${tier.labelTh}: ${tier.descTh}"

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
            state.privilegeStatus?.hasRootAccess == true -> "ROOT KERNEL OC (ควบคุม CPU/GPU sysfs โดยตรง)"
            sz.isReady -> "SHIZUKU DAEMON REAL GAME OC (Android ${android.os.Build.VERSION.RELEASE} cmd game set)"
            else -> "NON-ROOT CONTINUOUS TURBO (เชื่อม Shizuku ด้านบนเพื่อปลดล็อกเต็ม)"
        }
        binding.tvOcModeBanner.text = "โหมดอุปกรณ์: $modeDesc"
        val gpuPixelSave = (100 - (plan.targetDownscaleX100 * plan.targetDownscaleX100) / 100).coerceAtLeast(0)
        binding.tvOcTargets.text = buildString {
            append("Display Refresh Rate:     ${curHz} Hz / Hardware Max ${maxHz} Hz\n")
            append("NX2 Target CPU Min Floor: ${plan.targetCpuMinPct}% | GPU Tier: $gpuName\n")
            append("GPU Render Downscale:     ${plan.targetDownscaleX100}% (ลดภาระพิกเซล GPU ~${gpuPixelSave}%)\n")
            append("Android OS FPS Limit:     UNCAPPED (ไม่จำกัด 60 FPS)\n")
            append("PowerHAL Fixed-Perf:      ${if (plan.fixedPerfMode) "ENABLED" else "OFF"}\n")
            append("Thermal Safety Guard:     ${if (plan.thermalGuardActive) "ACTIVE (คุมอุณหภูมิ)" else "SAFE (ปกติ)"}")
        }

        binding.btnApplyGameOc.isEnabled = !state.isApplyingOc
        binding.btnApplyGameOc.text = if (state.isApplyingOc) {
            "กำลังสั่ง Android 16 & ปลดล็อก Hz..."
        } else if (sz.isReady) {
            "เปิดเร่งเกมจริง + ปลดล็อก ${maxHz}Hz"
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

        // 3. Installed Games List (adapts seamlessly to Shizuku 1-tap Deep Optimize + Auto-Restart!)
        val games = state.installedGames
        binding.tvGamesHeader.text = "เกมที่พบในเครื่อง (${games.size} เกม)"
        val canDirectExec = sz.isReady || state.privilegeStatus?.hasRootAccess == true
        val renderSig = "${games.joinToString(",") { it.packageName }}|$canDirectExec|${state.isOptimizingGamePkg ?: ""}|$maxHz"
        if (renderSig != renderedGameKey) {
            renderedGameKey = renderSig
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
                        Toast.makeText(requireContext(), "กำลังตั้งค่า GPU + รีสตาร์ทเปิด ${game.appName}...", Toast.LENGTH_SHORT).show()
                        viewModel.applyGameOverclockNow(targetGamePkg = game.packageName, launchAfter = true)
                    }

                    val isThisOptimizing = state.isOptimizingGamePkg == game.packageName
                    if (canDirectExec) {
                        itemB.btnCopyGameOcCmd.isEnabled = state.isOptimizingGamePkg == null
                        itemB.btnCopyGameOcCmd.text = if (isThisOptimizing) {
                            "กำลังเร่ง + รีสตาร์ท..."
                        } else {
                            "⚡ เร่งสุด + รีสตาร์ทเข้าเกม"
                        }
                        itemB.btnCopyGameOcCmd.setTextColor(ContextCompat.getColor(requireContext(), R.color.nexus_emerald))
                        itemB.btnCopyGameOcCmd.setOnClickListener {
                            viewModel.optimizeSpecificGameViaShizuku(game.packageName, game.appName)
                        }
                    } else {
                        itemB.btnCopyGameOcCmd.isEnabled = true
                        itemB.btnCopyGameOcCmd.text = "คัดลอกคำสั่ง OC (ADB)"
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
                                "คัดลอกคำสั่ง Android 16 Game OC (${curPlan.targetDownscaleX100}% / ${maxHz}Hz) แล้ว!",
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
