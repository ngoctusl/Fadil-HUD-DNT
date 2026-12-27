package com.fadil.obdhud.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.fadil.obdhud.data.PrefsManager

/**
 * Lớp phủ chấm tọa độ 1 lần cho nút Home thật trên đầu Android OXPRO X360:
 * - Phủ toàn màn hình (FLAG_LAYOUT_IN_SCREEN | FLAG_LAYOUT_NO_LIMITS) để lấy đúng tọa độ rawX/rawY
 *   trùng khớp 100% hệ quy chiếu của AccessibilityService.dispatchGesture().
 * - Người dùng chạm đúng 1 lần vào biểu tượng Home trên thanh điều hướng / thanh trạng thái của đầu xe ->
 *   lưu vĩnh viễn vào PrefsManager và tự gỡ lớp phủ ngay lập tức (tự hủy sau 15 giây nếu không chạm).
 */
object HomeButtonCalibratorOverlay {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeRoot: View? = null
    private var activeWm: WindowManager? = null
    private var autoDismissRunnable: Runnable? = null

    @SuppressLint("ClickableViewAccessibility")
    fun show(context: Context, onSaved: (Float, Float) -> Unit) {
        val appCtx = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(appCtx)) {
            Toast.makeText(appCtx, "Cần cấp quyền Hiển thị trên ứng dụng khác trước khi chấm tọa độ", Toast.LENGTH_LONG).show()
            return
        }
        dismiss()

        val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val density = appCtx.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val root = FrameLayout(appCtx).apply {
            setBackgroundColor(Color.argb(115, 5, 10, 22))
        }

        val card = LinearLayout(appCtx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(22), dp(18), dp(22), dp(18))
            background = GradientDrawable().apply {
                setColor(Color.argb(235, 15, 23, 42))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(2), Color.parseColor("#38BDF8"))
            }
        }

        val tvTitle = TextView(appCtx).apply {
            text = "📍 CHẠM 1 LẦN VÀO NÚT HOME TRÊN ĐẦU XE"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 16f
            gravity = Gravity.CENTER
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }

        val tvSub = TextView(appCtx).apply {
            text = "Hãy chạm trực tiếp lên biểu tượng ngôi nhà (Home) ở thanh trạng thái hoặc thanh cạnh trái/dưới của đầu OXPRO.\nApp sẽ lưu tọa độ để mỗi lần về màn hình chính đều bấm trúng 100%."
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(14))
        }

        val btnCancel = Button(appCtx).apply {
            text = "Hủy"
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#475569"))
                cornerRadius = dp(10).toFloat()
            }
            setPadding(dp(24), dp(6), dp(24), dp(6))
            setOnClickListener { dismiss() }
        }

        card.addView(tvTitle)
        card.addView(tvSub)
        card.addView(btnCancel)

        val cardLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ).apply {
            leftMargin = dp(32)
            rightMargin = dp(32)
        }
        root.addView(card, cardLp)

        root.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                val rx = event.rawX
                val ry = event.rawY
                if (rx > 0f && ry > 0f) {
                    val prefs = PrefsManager(appCtx)
                    prefs.customHomeButtonX = rx
                    prefs.customHomeButtonY = ry
                    dismiss()
                    Toast.makeText(
                        appCtx,
                        "✅ Đã lưu tọa độ nút Home (${rx.toInt()}, ${ry.toInt()})",
                        Toast.LENGTH_SHORT
                    ).show()
                    onSaved(rx, ry)
                    return@setOnTouchListener true
                }
            }
            false
        }

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        runCatching {
            wm.addView(root, params)
            activeRoot = root
            activeWm = wm
            val r = Runnable { dismiss() }
            autoDismissRunnable = r
            mainHandler.postDelayed(r, 15_000L)
        }.onFailure {
            Toast.makeText(appCtx, "Không mở được lớp chấm tọa độ: ${it.message}", Toast.LENGTH_SHORT).show()
        }
    }

    fun dismiss() {
        autoDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        autoDismissRunnable = null
        val root = activeRoot
        val wm = activeWm
        activeRoot = null
        activeWm = null
        if (root != null && wm != null) {
            runCatching { wm.removeViewImmediate(root) }
        }
    }
}
