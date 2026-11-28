package com.lio.audio

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
    private val pageBackground = Color.rgb(12, 16, 24)
    private val panelBackground = Color.rgb(25, 32, 44)
    private val accent = Color.rgb(71, 153, 255)
    private val primaryText = Color.rgb(245, 247, 250)
    private val secondaryText = Color.rgb(164, 176, 194)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = pageBackground
        window.navigationBarColor = pageBackground
        window.decorView.systemUiVisibility = 0

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(28), dp(22), dp(24))
            setBackgroundColor(pageBackground)
        }

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        }

        root.addView(label("LIO-AUDIO", 27f, primaryText, true))
        root.addView(label("Kết nối âm thanh riêng tư", 15f, secondaryText, false).withTop(6))

        val statusPanel = panel().apply {
            orientation = LinearLayout.VERTICAL
            addView(label("TRẠNG THÁI", 11f, secondaryText, true))
            addView(label("Chưa kết nối", 20f, primaryText, true).withTop(8))
            addView(label("Chưa có thiết bị ghép nối", 13f, secondaryText, false).withTop(5))
        }.withTop(28)
        root.addView(statusPanel)

        root.addView(label("KẾT NỐI THIẾT BỊ", 12f, secondaryText, true).withTop(26))
        root.addView(label(
            "Màn hình nền ban đầu. Ghép nối WebRTC, mạng IP riêng và FCM sẽ được tích hợp sau khi hoàn thành từng mô-đun và kiểm thử.",
            14f,
            primaryText,
            false
        ).withTop(10))

        val setupButton = Button(this).apply {
            text = "Đang chuẩn bị chức năng ghép nối"
            isEnabled = false
            alpha = 0.72f
        }.withTop(20)
        root.addView(setupButton)

        root.addView(label(
            "Bản hiện tại chỉ là khung ứng dụng để kiểm tra quy trình biên dịch. Chưa truyền âm thanh hoặc tạo IP riêng.",
            12f,
            secondaryText,
            false
        ).withTop(16))

        setContentView(scroll)
    }

    private fun panel(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(18), dp(18), dp(18))
        setBackgroundColor(panelBackground)
    }

    private fun label(textValue: String, size: Float, color: Int, bold: Boolean): TextView =
        TextView(this).apply {
            text = textValue
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.START
        }

    private fun View.withTop(marginDp: Int): View {
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        params.topMargin = dp(marginDp)
        layoutParams = params
        return this
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
