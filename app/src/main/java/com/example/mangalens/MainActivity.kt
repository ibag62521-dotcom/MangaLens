package com.example.mangalens

import android.Manifest
import android.app.Activity
import android.app.DownloadManager
import android.os.Handler
import android.os.Looper
import java.io.File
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
        ui.post(poller)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(poller)
        pushConfig()
    }

    // 실행 중인 번역에 바뀐 설정(모드·키·언어 등)을 바로 알려 줍니다. 화면 공유를 다시 할 필요가 없어요.
    private var skipPush = false
    private fun pushConfig() {
        // 방금 번역을 시작했다면 서비스가 이미 최신 설정을 읽었으니 다시 보내지 않습니다.
        if (skipPush) { skipPush = false; return }
        if (!OverlayService.running) return
        runCatching {
            startService(Intent(this, OverlayService::class.java).setAction(OverlayService.ACTION_CONFIG))
        }
    }

    // ---- 오프라인 모델(Gemma 4 E2B, 약 2.6GB, Apache-2.0) 내려받기 ----
    private val ui = Handler(Looper.getMainLooper())
    private var modelStatus: TextView? = null
    // 작고 빠른 E2B(약 2.6GB) / 더 정확한 E4B(약 3.7GB)
    private fun big() = prefs.getString("omodel", "e2b") == "e4b"
    private val modelName get() = if (big()) "gemma-4-E4B-it.litertlm" else "gemma-4-E2B-it.litertlm"
    private val modelUrl get() = "https://huggingface.co/litert-community/gemma-4-${if (big()) "E4B" else "E2B"}-it-litert-lm/resolve/main/$modelName"
    private fun minBytes() = if (big()) 3_500_000_000L else 2_400_000_000L
    private fun sizeText() = if (big()) "약 3.7GB" else "약 2.6GB"
    private val downloads by lazy { getSystemService(DownloadManager::class.java) }
    private val poller = object : Runnable {
        override fun run() {
            val before = modelReady()
            refreshModel()
            if (!before && modelReady()) render()
            if (downloadState() != null) ui.postDelayed(this, 1000)
        }
    }

    private fun modelFile() = File(getExternalFilesDir(null), modelName)
    private fun modelReady() = modelFile().let { it.exists() && it.length() > minBytes() } && downloadState() == null

    // 내려받는 중이면 (상태, 받은 바이트, 전체 바이트), 아니면 null
    private fun downloadState(): Triple<Int, Long, Long>? {
        val id = prefs.getLong("dl", -1L)
        if (id < 0 || prefs.getString("dl_model", "e2b") != prefs.getString("omodel", "e2b")) return null
        downloads.query(DownloadManager.Query().setFilterById(id))?.use { c ->
            if (!c.moveToFirst()) return null
            val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
            val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
            return when (status) {
                DownloadManager.STATUS_SUCCESSFUL -> { prefs.edit().remove("dl").apply(); null }
                DownloadManager.STATUS_FAILED -> Triple(status, done, total)
                else -> Triple(status, done, total)
            }
        }
        return null
    }

    private fun refreshModel() {
        val view = modelStatus ?: return
        val state = downloadState()
        view.text = when {
            state != null && state.first == DownloadManager.STATUS_FAILED -> "내려받기에 실패했어요. 취소 후 다시 시도해 주세요."
            state != null -> {
                val pct = if (state.third > 0) (state.second * 100 / state.third).toInt() else 0
                val paused = if (state.first == DownloadManager.STATUS_PAUSED || state.first == DownloadManager.STATUS_PENDING)
                    " · 대기 중(Wi-Fi 확인)" else ""
                "내려받는 중 $pct% (${state.second / 1_000_000}MB / ${state.third / 1_000_000}MB)$paused"
            }
            modelReady() -> "준비 완료 (${modelFile().length() / 1_000_000}MB)"
            else -> "모델이 없어요. ${sizeText()}를 받아야 해요."
        }
    }

    private fun modelCard(): LinearLayout {
        val card = card()
        card.addView(label("오프라인 번역 모델", 17f, p.text, true))
        card.addSpaced(segmentRow("omodel", "e2b", listOf("e2b" to "E2B 빠름", "e4b" to "E4B 정확")), 10)
        card.addSpaced(label("Gemma 4 · Google · Apache-2.0 라이선스\n저장 공간 ${sizeText()}. E4B는 더 정확하지만 느리고 램을 더 써요(8GB 이상 권장).", 13f, p.sub), 8)
        val status = label("", 15f, p.text)
        modelStatus = status
        card.addSpaced(status, 10)
        val downloading = downloadState() != null
        val text = when {
            downloading -> "내려받기 취소"
            modelReady() -> "모델 삭제"
            else -> "모델 받기 (Wi-Fi 권장)"
        }
        card.addSpaced(button(text, if (modelReady() || downloading) p.track else p.blue, if (modelReady() || downloading) p.red else -1) {
            val id = prefs.getLong("dl", -1L)
            if (downloading) {
                downloads.remove(id)
                prefs.edit().remove("dl").apply()
                modelFile().delete()
            } else if (modelReady()) {
                modelFile().delete()
            } else {
                modelFile().delete()
                val request = DownloadManager.Request(Uri.parse(modelUrl))
                    .setTitle("망가렌즈 오프라인 모델")
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                    .setDestinationInExternalFilesDir(this, null, modelName)
                prefs.edit().putLong("dl", downloads.enqueue(request)).putString("dl_model", prefs.getString("omodel", "e2b")).apply()
            }
            render()
            ui.post(poller)
        }, 12)
        refreshModel()
        return card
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
        root.addSpaced(segmentRow("mode", "auto", listOf("auto" to "자동", "fast" to "빠름", "quality" to "정확", "offline" to "오프라인")), 8)
        root.addSpaced(label("자동: 장면이 단순하면 한도가 넉넉한 가벼운 모델, 복잡하면 성능 좋은 모델을 알아서 골라요. 글자 없는 장면은 요청 없이 건너뛰고, 본 페이지는 저장해 둬요.\n빠름/정확: 한쪽 모델만 우선 사용해요. 한도가 차면 다음 모델 → 모든 모델이 차면 오프라인 모델로 자동으로 넘어가요.\n오프라인: 인터넷·API 키 없이 기기 안에서만 번역해요.", 13f, p.sub), 6)
        root.addSpaced(label("이름 사전 (선택)", 13f, p.sub), 24)
        val glossary = EditText(this).apply {
            hint = "한 줄에 하나씩\n昴=스바루\n凛太郎=린타로"
            setText(prefs.getString("glossary", ""))
            minLines = 3
            gravity = Gravity.TOP
            textSize = 14f
            setTextColor(p.text)
            setHintTextColor(p.sub)
            background = rounded(p.card, 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    prefs.edit().putString("glossary", s.toString().trim()).apply()
                }
            })
        }
        root.addSpaced(glossary, 8)
        root.addSpaced(label("인물 이름과 용어를 적어 두면 어느 페이지에서나 같은 한글 이름으로 번역해요.", 13f, p.sub), 6)
        root.addSpaced(modelCard(), 16)

        root.addSpaced(label("무료 API 키 (하나 이상, 많을수록 한도가 늘어요)", 13f, p.sub), 24)
        listOf(
            Triple("key", "Gemini (권장)", "aistudio.google.com/apikey"),
            Triple("key_groq", "Groq", "console.groq.com/keys"),
            Triple("key_mistral", "Mistral", "console.mistral.ai/api-keys"),
            Triple("key_github", "GitHub Models (토큰)", "github.com/settings/personal-access-tokens"),
            Triple("key_openrouter", "OpenRouter", "openrouter.ai/keys")
        ).forEach { (pref, name, link) ->
            root.addSpaced(label(name, 13f, p.text, true), 14)
            if (pref == "key") {
                root.addSpaced(label("위에서부터 차례로 써요. 한도가 차면 다음 키로 넘어가요.", 13f, p.sub), 2)
                root.addSpaced(geminiKeyBox(), 8)
                root.addSpaced(label("키 발급받기 ($link)", 14f, p.blue).apply {
                    setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://$link"))) }
                }, 8)
                return@forEach
            }
            val field = EditText(this).apply {
                hint = "키를 붙여 넣으세요"
                setText(prefs.getString(pref, ""))
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                                textSize = 15f
                setTextColor(p.text)
                setHintTextColor(p.sub)
                background = rounded(p.card, 12)
                setPadding(dp(14), dp(14), dp(14), dp(14))
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        prefs.edit().putString(pref, s.toString().trim()).apply()
                    }
                })
            }
            root.addSpaced(field, 6)
            root.addSpaced(label("키 발급받기 ($link)", 14f, p.blue).apply {
                setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://$link"))) }
            }, 6)
        }
        root.addSpaced(label("키는 이 폰에만 저장돼요. Gemini 키는 서로 다른 구글 프로젝트에서 여러 개 만들어 추가하세요. 모든 Gemini 키의 한도가 차면 다른 서비스로 넘어가요.", 13f, p.sub), 8)

        val guide = card()
        guide.addView(label("사용 방법", 17f, p.text, true))
        guide.addSpaced(label("1. 번역 시작을 누르고 권한을 허용해요\n2. '전체 화면' 공유를 선택해요\n3. 만화를 열면 자동으로 번역해요\n4. 떠 있는 버튼으로 일시정지·재개해요\n5. 버튼을 길게 누르면 글자를 못 찾은 장면도 강제로 번역해요", 15f, p.sub), 8)
        root.addSpaced(guide, 24)

        root.addSpaced(button("번역 시작", p.blue, -1) { start() }, 24)
        root.addSpaced(button("종료", p.card, p.red) { stopService(Intent(this, OverlayService::class.java)) }, 12)
        root.addSpaced(label("온라인 모드에서는 공유 중인 화면 이미지가 사용 중인 서비스(Google·Groq·Mistral·GitHub·OpenRouter)로 전송되고, 무료 등급에서는 제품 개선에 쓰일 수 있어요. 개인정보 화면을 보기 전에는 종료해 주세요.", 13f, p.sub), 16)

        window.statusBarColor = p.bg
        window.navigationBarColor = p.bg
        setContentView(ScrollView(this).apply {
            setBackgroundColor(p.bg)
            addView(root)
        })
    }

    // Gemini 키: 키마다 번호가 붙은 카드 한 줄씩. 위에서부터 차례로 쓰고, 한도가 차면 다음 키로 넘어갑니다.
    private fun geminiKeyBox(): LinearLayout {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun fields() = (0 until rows.childCount).map { ((rows.getChildAt(it) as LinearLayout).getChildAt(1) as EditText) }
        fun save() {
            prefs.edit().putString("key", fields().map { it.text.toString().trim() }.filter { it.isNotEmpty() }.joinToString("\n")).apply()
        }
        fun renumber() {
            for (i in 0 until rows.childCount) ((rows.getChildAt(i) as LinearLayout).getChildAt(0) as TextView).text = "${i + 1}"
        }
        fun addRow(value: String): EditText {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(p.card, 12)
                setPadding(dp(12), dp(6), dp(6), dp(6))
            }
            val badge = label("", 13f, android.graphics.Color.WHITE, true).apply {
                gravity = Gravity.CENTER
                background = rounded(p.blue, 13)
            }
            row.addView(badge, LinearLayout.LayoutParams(dp(26), dp(26)))
            val field = EditText(this).apply {
                setText(value)
                hint = "키를 붙여 넣으세요"
                isSingleLine = true
                inputType = InputType.TYPE_CLASS_TEXT
                textSize = 15f
                setTextColor(p.text)
                setHintTextColor(p.sub)
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                setPadding(dp(12), dp(10), dp(8), dp(10))
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(s: Editable?) = save()
                })
            }
            row.addView(field, LinearLayout.LayoutParams(0, -2, 1f))
            val remove = label("✕", 17f, p.red).apply {
                gravity = Gravity.CENTER
                setOnClickListener {
                    rows.removeView(row)
                    if (rows.childCount == 0) addRow("")
                    renumber()
                    save()
                }
            }
            row.addView(remove, LinearLayout.LayoutParams(dp(40), dp(40)))
            rows.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = if (rows.childCount == 0) 0 else dp(8) })
            renumber()
            return field
        }
        val saved = prefs.getString("key", "").orEmpty().split(Regex("[\\s,;]+")).filter { it.isNotBlank() }
        if (saved.isEmpty()) addRow("") else saved.forEach { addRow(it) }
        box.addView(rows)
        box.addSpaced(label("＋ 키 추가", 15f, p.blue, true).apply {
            gravity = Gravity.CENTER
            background = rounded(p.card, 12)
            setPadding(0, dp(12), 0, dp(12))
            setOnClickListener { addRow("").requestFocus() }
        }, 8)
        return box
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
                    pushConfig()
                    render()
                }
            }
            segment.addView(item, LinearLayout.LayoutParams(0, -2, 1f))
        }
        return segment
    }

    private fun start() {
        val mode = prefs.getString("mode", "auto")
        val hasKey = listOf("key", "key_groq", "key_mistral", "key_github", "key_openrouter")
            .any { !prefs.getString(it, "").isNullOrBlank() }
        if (mode == "offline" && !modelReady()) {
            Toast.makeText(this, "오프라인 모델을 먼저 받아 주세요", Toast.LENGTH_LONG).show()
            return
        }
        if (mode != "offline" && !hasKey && !modelReady()) {
            Toast.makeText(this, "API 키를 하나 이상 입력하거나 오프라인 모델을 받아 주세요", Toast.LENGTH_LONG).show()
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
        )
        skipPush = true
        moveTaskToBack(true)
    }
}
