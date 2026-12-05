package com.example.mangalens

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var p: Palette
    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actionBar?.hide()
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun label(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun LinearLayout.addSpaced(v: View, top: Int) {
        addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
    }

    private fun button(s: String, bg: Int, fg: Int, onClick: () -> Unit) = label(s, 17f, fg, true).apply {
        gravity = Gravity.CENTER
        background = rounded(bg, 14)
        setPadding(dp(16), dp(16), dp(16), dp(16))
        setOnClickListener { onClick() }
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(p.card, 16)
        setPadding(dp(16), dp(16), dp(16), dp(16))
    }

    private fun render() {
        p = Palette(isNight())
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(56), dp(20), dp(32))
        }
        root.addView(label("망가렌즈", 34f, p.text, true))
        root.addSpaced(label("화면 속 만화를 한국어로", 17f, p.sub), 4)

        root.addSpaced(label("원본 언어", 13f, p.sub), 28)
        val segment = LinearLayout(this).apply {
            background = rounded(p.track, 10)
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        val current = prefs.getString("lang", "ja")
        listOf("ja" to "일본어", "en" to "영어").forEach { (code, name) ->
            val item = label(name, 15f, p.text, code == current).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(9), 0, dp(9))
                if (code == current) background = rounded(p.thumb, 8)
                setOnClickListener {
                    prefs.edit().putString("lang", code).apply()
                    render()
                }
            }
            segment.addView(item, LinearLayout.LayoutParams(0, -2, 1f))
        }
        root.addSpaced(segment, 8)

        val guide = card()
        guide.addView(label("사용 방법", 17f, p.text, true))
        guide.addSpaced(label("1. 번역 시작을 누르고 권한을 허용해요\n2. '전체 화면' 공유를 선택해요\n3. 만화를 열고 떠 있는 '번' 버튼을 눌러요\n4. 번역을 지우려면 화면을 한 번 터치해요", 15f, p.sub), 8)
        root.addSpaced(guide, 24)

        root.addSpaced(button("번역 시작", p.blue, -1) { start() }, 24)
        root.addSpaced(button("종료", p.card, p.red) { stopService(Intent(this, OverlayService::class.java)) }, 12)
        root.addSpaced(label("처음 한 번은 번역 모델을 내려받으므로 인터넷이 필요해요.", 13f, p.sub), 16)

        window.statusBarColor = p.bg
        window.navigationBarColor = p.bg
        setContentView(ScrollView(this).apply {
            setBackgroundColor(p.bg)
            addView(root)
        })
    }

    private fun start() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "'다른 앱 위에 표시'를 허용한 뒤 돌아와 주세요", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(mpm.createScreenCaptureIntent(), 1)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 1 || resultCode != RESULT_OK || data == null) return
        startForegroundService(
            Intent(this, OverlayService::class.java)
                .putExtra("code", resultCode)
                .putExtra("data", data)
                .putExtra("lang", prefs.getString("lang", "ja"))
        )
        moveTaskToBack(true)
    }
}
