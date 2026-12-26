package com.nexus.androidoptimizer.ui

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.nexus.androidoptimizer.framegen.NexusFrameGenAccessibilityService
import com.nexus.androidoptimizer.system.ShizukuBridge
import com.nexus.androidoptimizer.ui.NexusLocale.t

/**
 * Interactive Bilingual (Thai & English) Setup & Usage Guide Dialog for Nexus Boost v3.5.
 * Shows live device readiness checks (Shizuku, Overlay, 100% Opacity A11y, Max Hz),
 * 1-tap quick setup actions, and clear Roblox & Minecraft optimization guides.
 */
object UsageGuideDialog {

    fun show(
        context: Context,
        curHz: Int,
        maxHz: Int,
        onConnectShizuku: () -> Unit,
        onUnlockMaxHz: () -> Unit,
        onStartZeroLag: () -> Unit,
    ) {
        val dp = context.resources.displayMetrics.density
        fun px(v: Int): Int = (v * dp).toInt()

        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val shizukuReady = ShizukuBridge.isReady()
        val overlayReady = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
        val a11yReady = NexusFrameGenAccessibilityService.isConnected
        val hzReady = curHz >= maxHz && maxHz > 60

        val cardBg = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.parseColor("#131D36"), Color.parseColor("#0A1121"))
        ).apply {
            cornerRadius = 24 * dp
            setStroke(px(1), Color.parseColor("#6622D3EE"))
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
            setPadding(px(18), px(18), px(18), px(16))
        }

        // Header
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(context).apply {
            text = t("📖 คู่มือใช้งาน Nexus Boost v3.5", "📖 Nexus Boost v3.5 Usage Guide")
            setTextColor(Color.parseColor("#00F0A8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeTv = TextView(context).apply {
            text = "✕"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(px(10), px(4), px(4), px(4))
            setOnClickListener { dialog.dismiss() }
        }
        headerRow.addView(titleTv)
        headerRow.addView(closeTv)
        root.addView(headerRow)

        val subtitleTv = TextView(context).apply {
            text = t(
                "ตั้งค่า 4 ขั้นตอนด้านล่างให้ครบ เพื่อความลื่นสูงสุด ภาพคมกริบ 100% และ FrameGen เรียลไทม์ตลอดเวลา",
                "Complete the 4 live steps below for maximum FPS, 100% sharp visuals, and Always-On real-time FrameGen."
            )
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, px(4), 0, px(12))
        }
        root.addView(subtitleTv)

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun addStepCard(
            stepTitle: String,
            statusReady: Boolean,
            statusLabel: String,
            body: String,
            actionText: String?,
            onAction: (() -> Unit)?,
        ) {
            val box = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#0D1528"))
                    cornerRadius = 16 * dp
                    setStroke(px(1), Color.parseColor(if (statusReady) "#5500F0A8" else "#3322D3EE"))
                }
                setPadding(px(12), px(10), px(12), px(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = px(10) }
            }
            val top = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val tvT = TextView(context).apply {
                text = stepTitle
                setTextColor(Color.parseColor("#F8FAFC"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvS = TextView(context).apply {
                text = statusLabel
                setTextColor(Color.parseColor(if (statusReady) "#00F0A8" else "#FBBF24"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
            }
            top.addView(tvT)
            top.addView(tvS)
            box.addView(top)

            val tvBody = TextView(context).apply {
                text = body
                setTextColor(Color.parseColor("#CBD5E1"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setLineSpacing(2 * dp, 1f)
                setPadding(0, px(5), 0, if (actionText != null) px(8) else 0)
            }
            box.addView(tvBody)

            if (actionText != null && onAction != null) {
                val btn = Button(context).apply {
                    text = actionText
                    isAllCaps = false
                    setTextColor(Color.parseColor(if (statusReady) "#00F0A8" else "#031F17"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = Typeface.DEFAULT_BOLD
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor(if (statusReady) "#1A00F0A8" else "#00F0A8"))
                        cornerRadius = 12 * dp
                        if (statusReady) setStroke(px(1), Color.parseColor("#6600F0A8"))
                    }
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(36))
                    setOnClickListener {
                        dialog.dismiss()
                        onAction()
                    }
                }
                box.addView(btn)
            }
            content.addView(box)
        }

        // Step 1: Shizuku + 90Hz/PowerHAL
        addStepCard(
            stepTitle = t("ขั้นที่ 1 • เชื่อม Shizuku & ปลดล็อก ${maxHz}Hz", "Step 1 • Shizuku & Unlock ${maxHz}Hz"),
            statusReady = shizukuReady && hzReady,
            statusLabel = when {
                shizukuReady && hzReady -> t("✓ พร้อมแล้ว", "✓ Ready")
                shizukuReady -> t("⚡ เหลือล็อก ${maxHz}Hz", "⚡ Lock ${maxHz}Hz")
                else -> t("● แนะนำ", "● Recommended")
            },
            body = t(
                "Shizuku ปลดล็อก PowerHAL Fixed-Performance, Game Mode Performance, คอมไพล์เกม ART Speed และล็อกจอ ${maxHz}Hz โดยไม่ต้อง Root",
                "Shizuku unlocks PowerHAL Fixed-Performance, Android Game Mode Performance, ART Speed compile, and ${maxHz}Hz lock without Root."
            ),
            actionText = if (!shizukuReady) {
                t("เชื่อมต่อ Shizuku ตอนนี้", "Connect Shizuku Now")
            } else {
                t("⚡ ล็อกจอ ${maxHz}Hz + เร่ง Zero-Lag ทันที", "⚡ Lock ${maxHz}Hz + Run Zero-Lag Boost")
            },
            onAction = if (!shizukuReady) onConnectShizuku else onUnlockMaxHz
        )

        // Step 2: 100% Opacity Mode (CRITICAL for sharp FrameGen!)
        addStepCard(
            stepTitle = t("ขั้นที่ 2 • เปิดโหมดทึบ 100% (ลบภาพซ้อนเบลอ)", "Step 2 • Enable 100% Opacity (Zero Ghosting)"),
            statusReady = a11yReady,
            statusLabel = if (a11yReady) t("✓ คมชัด 100%", "✓ 100% Sharp") else t("⚠ สำคัญมาก", "⚠ Crucial"),
            body = t(
                "Android จำกัดความทึบ Overlay ปกติที่ 78% ทำให้เห็นภาพเกมเดิมซ้อนเบลอ 22%\nไปที่: การช่วยการเข้าถึง → แอปที่ดาวน์โหลด → เปิด 'Nexus FrameGen Touch Passthrough' เพื่อให้ภาพคมกริบ 100% และทัชลื่นเต็มที่!",
                "Android caps normal overlays at 78% opacity, causing 22% double-vision blur.\nGo to: Accessibility → Downloaded apps → Enable 'Nexus FrameGen Touch Passthrough' for 100% opaque crisp output with full touch response!"
            ),
            actionText = if (a11yReady) null else t("🔓 เปิดหน้าการช่วยการเข้าถึง (Accessibility)", "🔓 Open Accessibility Settings"),
            onAction = if (a11yReady) null else {
                {
                    try {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: Throwable) {
                    }
                }
            }
        )

        // Step 3: Overlay Permission + Single App FrameGen
        addStepCard(
            stepTitle = t("ขั้นที่ 3 • เปิด Always-On FrameGen v3.5", "Step 3 • Start Always-On FrameGen v3.5"),
            statusReady = overlayReady,
            statusLabel = if (overlayReady) t("✓ สิทธิ์พร้อม", "✓ Permitted") else t("● ต้องอนุญาต", "● Needed"),
            body = t(
                "1) เลือกโหมด 'Auto ลื่นสุด' (สร้างเฟรมต่อเนื่องถึง ${maxHz} FPS แม้เกมเหลือ 5–15 FPS ไม่มีตัดรอบเฟรมต่ำ!)\n2) ตอนระบบถามสิทธิ์จับภาพ ให้แตะเลือก 'แอปเดียว (A single app)' → เลือก Roblox หรือ Minecraft (ห้ามเลือกทั้งหน้าจอ!)\n3) สลับเข้าเกมได้เลย — แตะ ✕ บนแถบลอยเพื่อหยุดได้ทุกเมื่อ",
                "1) Pick 'Auto Smooth' (generates continuous frames up to ${maxHz} FPS even at 5–15 FPS — zero low-FPS cutoff!)\n2) In the capture dialog, select 'A single app' → pick Roblox or Minecraft (NEVER Entire Screen!).\n3) Switch into your game — tap ✕ on the floating pill anytime to stop."
            ),
            actionText = if (overlayReady) {
                t("🚀 เร่งเครื่อง Zero-Lag + แถบวัด FPS เลย", "🚀 Boost Zero-Lag + Start FPS HUD")
            } else {
                t("เปิดสิทธิ์แสดงทับแอปอื่น (Overlay)", "Grant Display Over Apps")
            },
            onAction = if (overlayReady) onStartZeroLag else {
                {
                    try {
                        context.startActivity(
                            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    } catch (_: Throwable) {
                    }
                }
            }
        )

        // Step 4: Best In-Game Settings for Roblox & Minecraft
        addStepCard(
            stepTitle = t("ขั้นที่ 4 • ตั้งค่าในเกมให้ลื่นที่สุด (Roblox & Minecraft)", "Step 4 • Best In-Game Settings (Roblox & Minecraft)"),
            statusReady = true,
            statusLabel = t("💡 Pro Tip", "💡 Pro Tip"),
            body = t(
                "• Minecraft: Render Distance 8–10 Chunks • ปิด Vibrant Visuals / Fancy Leaves / Beautiful Skies • Max Framerate = Unlimited\n" +
                    "• Roblox: Graphics Mode = Manual (ขีด 2–4) • Maximum Frame Rate = ${maxHz}/Max\n" +
                    "• เมื่อใช้คู่กับ 'คอมไพล์ Speed' + 'Always-On FrameGen v3.5 (โหมดทึบ 100%)' ภาพจะคมชัด ลื่น และนิ่งที่สุดครับ!",
                "• Minecraft: Render Distance 8–10 Chunks • Turn OFF Vibrant Visuals / Fancy Leaves / Beautiful Skies • Max Framerate = Unlimited\n" +
                    "• Roblox: Graphics Mode = Manual (level 2–4) • Maximum Frame Rate = ${maxHz}/Max\n" +
                    "• Combine with 'ART Speed Compile' + 'Always-On FrameGen v3.5 (100% Opacity)' for the sharpest, smoothest gameplay!"
            ),
            actionText = null,
            onAction = null
        )

        scroll.addView(content)
        root.addView(scroll)

        val btnDone = Button(context).apply {
            text = t("เข้าใจแล้ว • เริ่มใช้งานเลย", "Got It • Start Boosting")
            isAllCaps = false
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#22D3EE"), Color.parseColor("#6366F1"))
            ).apply { cornerRadius = 14 * dp }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(44)).apply {
                topMargin = px(10)
            }
            setOnClickListener { dialog.dismiss() }
        }
        root.addView(btnDone)

        val dm = context.resources.displayMetrics
        val dialogW = (dm.widthPixels * 0.92f).toInt().coerceAtMost(px(520))
        val dialogH = (dm.heightPixels * 0.84f).toInt()
        dialog.setContentView(root, ViewGroup.LayoutParams(dialogW, dialogH))
        dialog.window?.setLayout(dialogW, dialogH)
        dialog.show()
    }
}
