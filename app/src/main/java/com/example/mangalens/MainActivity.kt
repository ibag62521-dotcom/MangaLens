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
import android.widget.EditText
import android.widget.LinearLayout
import android.text.InputType
import android.text.TextWatcher
import android.text.Editable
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
        root.addSpaced(segmentRow("lang", "ja", listOf("ja" to "일본어", "en" to "영어")), 8)
        root.addSpaced(label("번역 모드", 13f, p.sub), 20)
        root.addSpaced(segmentRow("mode", "fast", listOf("fast" to "빠름", "quality" to "정확")), 8)
        root.addSpaced(label("정확 모드는 성능이 좋은 모델부터 쓰지만 하루 사용 횟수가 적어 금방 빠른 모델로 넘어가요.", 13f, p.sub), 6)

        root.addSpaced(label("Gemini API 키", 13f, p.sub), 24)
        val input = EditText(this).apply {
            hint = "키를 붙여 넣으세요"
            setText(prefs.getString("key", ""))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            textSize = 15f
            setTextColor(p.text)
            setHintTextColor(p.sub)
            background = rounded(p.card, 12)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    prefs.edit().putString("key", s.toString().trim()).apply()
                }
            })
        }
        root.addSpaced(input, 8)
        root.addSpaced(label("키 발급받기 (aistudio.google.com/apikey)", 15f, p.blue).apply {
            setOnClickListener {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey")))
            }
        }, 8)

        val guide = card()
        guide.addView(label("사용 방법", 17f, p.text, true))
        guide.addSpaced(label("1. 번역 시작을 누르고 권한을 허용해요\n2. '전체 화면' 공유를 선택해요\n3. 만화를 열면 자동으로 번역해요\n4. 떠 있는 버튼으로 일시정지·재개해요\n5. 번역을 누르면 원문이 보여요", 15f, p.sub), 8)
        root.addSpaced(guide, 24)

        root.addSpaced(button("번역 시작", p.blue, -1) { start() }, 24)
        root.addSpaced(button("종료", p.card, p.red) { stopService(Intent(this, OverlayService::class.java)) }, 12)
        root.addSpaced(label("공유 중인 화면 이미지가 Google로 전송되고, 무료 등급에서는 제품 개선에 쓰일 수 있어요. 개인정보 화면을 보기 전에는 종료해 주세요.", 13f, p.sub), 16)

        window.statusBarColor = p.bg
        window.navigationBarColor = p.bg
        setContentView(ScrollView(this).apply {
            setBackgroundColor(p.bg)
            addView(root)
        })
    }

    private fun segmentRow(key: String, default: String, items: List<Pair<String, String>>): LinearLayout {
        val segment = LinearLayout(this).apply {
            background = rounded(p.track, 10)
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        val current = prefs.getString(key, default)
        items.forEach { (code, name) ->
            val item = label(name, 15f, p.text, code == current).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(9), 0, dp(9))
                if (code == current) background = rounded(p.thumb, 8)
                setOnClickListener {
                    prefs.edit().putString(key, code).apply()
                    render()
                }
            }
            segment.addView(item, LinearLayout.LayoutParams(0, -2, 1f))
        }
        return segment
    }

    private fun start() {
        if (prefs.getString("key", "").isNullOrBlank()) {
            Toast.makeText(this, "Gemini API 키를 먼저 입력해 주세요", Toast.LENGTH_LONG).show()
            return
        }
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
                .putExtra("key", prefs.getString("key", ""))
                .putExtra("mode", prefs.getString("mode", "fast"))
        )
        moveTaskToBack(true)
    }
}
