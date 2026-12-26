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
            text = t("📖 คู่มือใช้งาน Nexus Boost v3.6", "📖 Nexus Boost v3.6 Usage Guide")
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
                "สูตรลื่นจริง 0 กระตุกสำหรับแท็บเล็ตจอ 2.5K (Mali-G57) ทั้ง Roblox และ Minecraft!",
                "True zero-stutter FPS guide for 2.5K tablets (Mali-G57) in both Roblox & Minecraft!"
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

        // Step 1: Hardware Resolution Scale + HyperOS Turbo (THE #1 REAL FPS BOOSTER!)
        addStepCard(
            stepTitle = t("ขั้นที่ 1 • Hardware Max FPS Boost (แนะนำอันดับ 1!)", "Step 1 • Hardware Max FPS Boost (#1 Real FPS!)"),
            statusReady = shizukuReady && hzReady,
            statusLabel = when {
                shizukuReady && hzReady -> t("✓ Shizuku พร้อม", "✓ Ready")
                shizukuReady -> t("⚡ ล็อก ${maxHz}Hz", "⚡ Lock ${maxHz}Hz")
                else -> t("★ สำคัญที่สุด", "★ Essential")
            },
            body = t(
                "การ์ดจอ Mali-G57 2 คอร์เหนื่อยมากกับจอ 2.5K (4.1 ล้านพิกเซล)!\n" +
                    "1) เชื่อม Shizuku → เลือกความละเอียด 75% (FHD+ ลดภาระ GPU -44%) หรือ 62% (HD+ ลด -61%)\n" +
                    "2) กดปุ่มเขียว '🚀 เร่งฮาร์ดแวร์เต็มสปีด' เพื่อเปิด HyperOS Turbo + ล็อก ${maxHz}Hz + PowerHAL\n" +
                    "3) ได้ FPS แท้เพิ่มจริง 1.5–2.5× เต็มจอ 100% ไร้บั๊กจอเล็ก ดีเลย์ 0ms! เล่นเสร็จกดปุ่ม '🔄 คืนจอเดิม 100%' ได้ใน 1 แตะ (หรือกดจากแถบแจ้งเตือน)",
                "2-core Mali-G57 is heavily bottlenecked by 2.5K (4.1M pixels)!\n" +
                    "1) Connect Shizuku → select 75% (-44% GPU) or 62% (-61% GPU) Hardware Scale\n" +
                    "2) Tap '🚀 Hardware Max FPS Boost' (HyperOS Turbo + ${maxHz}Hz + PowerHAL)\n" +
                    "3) True 1.5–2.5× real FPS lift, 100% fullscreen, 0ms latency! Tap '🔄 Reset 100%' (or the notification button) anytime to restore 2.5K."
            ),
            actionText = if (!shizukuReady) {
                t("เชื่อมต่อ Shizuku ตอนนี้", "Connect Shizuku Now")
            } else {
                t("🚀 เร่งฮาร์ดแวร์เต็มสปีด (HyperOS Turbo + Scale)", "🚀 Run Hardware Max FPS Boost Now")
            },
            onAction = if (!shizukuReady) onConnectShizuku else onStartZeroLag
        )

        // Step 2: Optional Ultra-Light FrameGen v3.6 (4x lighter!)
        addStepCard(
            stepTitle = t("ขั้นที่ 2 • FrameGen v3.6 เบากว่าเดิม 4× (ตัวเลือกเสริม)", "Step 2 • Ultra-Light FrameGen v3.6 (Optional)"),
            statusReady = overlayReady && a11yReady,
            statusLabel = if (a11yReady) t("✓ ทึบ 100% พร้อม", "✓ 100% Sharp") else t("● เสริม", "● Optional"),
            body = t(
                "⚠️ ควรใช้ Hardware Scale 75% หรือ 62% ในขั้นที่ 1 ก่อนเสมอ เพื่อให้ GPU มีกำลังเหลือ! (ถ้าเปิดบน 2.5K เดิม GPU จะเต็ม 100% จนกระตุก)\n" +
                    "• v3.6 ใช้ FP16 + 1280p + โหมด 2× เบากว่าเดิม 4 เท่า!\n" +
                    "• เปิด 'ทึบ 100%' ในการช่วยการเข้าถึง และเลือก 'แอปเดียว (A single app)' ตอนจับภาพ",
                "⚠️ Always apply 75% or 62% Hardware Scale in Step 1 first so Mali-G57 has spare GPU headroom!\n" +
                    "• v3.6 uses FP16 mixed-precision + 1280p + 2× mode (4× lighter GPU load!).\n" +
                    "• Enable '100% Opacity' in Accessibility and always pick 'A single app' in the capture prompt."
            ),
            actionText = if (a11yReady) null else t("🔓 เปิดโหมดทึบ 100% (Accessibility)", "🔓 Open Accessibility (100% Opacity)"),
            onAction = if (a11yReady) null else {
                {
                    try {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: Throwable) {
                    }
                }
            }
        )

        // Step 3: Overlay permission & Floating FPS HUD
        addStepCard(
            stepTitle = t("ขั้นที่ 3 • แถบลอยวัด FPS (เปิดเฉพาะตอนอยากดู)", "Step 3 • Floating FPS HUD (On-Demand)"),
            statusReady = overlayReady,
            statusLabel = if (overlayReady) t("✓ สิทธิ์พร้อม", "✓ Permitted") else t("● ตัวเลือก", "● Optional"),
            body = t(
                "v3.6 ปิดการดึงค่า SurfaceFlinger เบื้องหลัง 100% เมื่อปิดแถบลอย (0% CPU/GPU กวนเกม!)\n" +
                    "หากต้องการเช็ก FPS แท้ตอนทดสอบ ให้แตะปุ่ม '📊 แถบลอยวัด FPS' และปิดเมื่อเล่นจริงจัง",
                "v3.6 runs 0% background SurfaceFlinger polling while the HUD is off (zero gaming stutter!).\n" +
                    "Tap '📊 Floating FPS HUD' only when benchmarking, and close it for maximum pure FPS."
            ),
            actionText = if (overlayReady) {
                t("⚡ ล็อกหน้าจอ ${maxHz}Hz ตอนนี้", "⚡ Lock ${maxHz}Hz Display Now")
            } else {
                t("เปิดสิทธิ์แสดงทับแอปอื่น (Overlay)", "Grant Display Over Apps")
            },
            onAction = if (overlayReady) onUnlockMaxHz else {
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
                    "• เมื่อใช้คู่กับ Hardware Scale 75% หรือ 62% + HyperOS Turbo เกมจะลื่นพุ่งเห็นผลทันทีโดยไม่กระตุกครับ!",
                "• Minecraft: Render Distance 8–10 Chunks • Turn OFF Vibrant Visuals / Fancy Leaves / Beautiful Skies • Max Framerate = Unlimited\n" +
                    "• Roblox: Graphics Mode = Manual (level 2–4) • Maximum Frame Rate = ${maxHz}/Max\n" +
                    "• Pairing these with 75% or 62% Hardware Scale + HyperOS Turbo delivers an immediate, stutter-free FPS jump!"
            ),
            actionText = null,
            onAction = null
        )

        scroll.addView(content)
        root.addView(scroll)

        val btnDone = Button(context).apply {
            text = t("เข้าใจแล้ว • เริ่มเร่งเครื่องเลย", "Got It • Start Boosting")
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
