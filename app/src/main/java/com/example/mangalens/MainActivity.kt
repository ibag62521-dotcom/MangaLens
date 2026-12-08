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
import android.view.animation.OvershootInterpolator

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
        aurora?.pause()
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
        card.addView(label("오프라인 번역 모델", 19f, p.text, true))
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
        card.addSpaced(button(text, if (modelReady() || downloading) Kind.DANGER else Kind.PRIMARY) {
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

    private enum class Kind { PRIMARY, GLASS, DANGER }

    private fun button(s: String, kind: Kind, onClick: () -> Unit) =
        label(s, 17f, when (kind) { Kind.PRIMARY -> android.graphics.Color.WHITE; Kind.GLASS -> p.blue; Kind.DANGER -> p.red }, true).apply {
            gravity = Gravity.CENTER
            background = if (kind == Kind.PRIMARY) accent(18) else glass(isNight(), 18, true)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            pressable()
            setOnClickListener { onClick() }
        }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = glass(isNight(), 26)
        setPadding(dp(18), dp(18), dp(18), dp(18))
    }

    private var aurora: AuroraView? = null
    private var animateIn = true

    private fun modeText(mode: String) = when (mode) {
        "fast" -> "가벼운 모델부터 써서 빨라요."
        "quality" -> "성능 좋은 모델부터 써서 정확해요."
        "offline" -> "인터넷·API 키 없이 기기 안에서만 번역해요."
        else -> "장면에 맞는 모델을 알아서 골라요. 글자 없는 장면은 건너뛰고, 본 페이지는 저장해 둬요."
    } + if (mode == "offline") "" else "\n한도가 차면 다음 키·모델, 그다음 오프라인 모델로 자동으로 넘어가요."

    private fun statusPill(): LinearLayout {
        val running = OverlayService.running
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = glass(isNight(), 20, true)
            setPadding(dp(14), dp(8), dp(16), dp(8))
            val dot = View(this@MainActivity).apply { background = rounded(if (running) p.green else p.sub, 8) }
            addView(dot, LinearLayout.LayoutParams(dp(9), dp(9)).apply { rightMargin = dp(8) })
            addView(label(if (running) "번역 실행 중" else "대기 중", 14f, p.text, true))
            if (running) dot.animate().alpha(0.35f).setDuration(900).setInterpolator(android.view.animation.AccelerateDecelerateInterpolator())
                .withEndAction(object : Runnable {
                    override fun run() {
                        val to = if (dot.alpha < 0.6f) 1f else 0.35f
                        dot.animate().alpha(to).setDuration(900).withEndAction(this).start()
                    }
                }).start()
        }
    }

    private fun softInput(initial: String, hint: String, lines: Int, onChange: (String) -> Unit) = EditText(this).apply {
        setText(initial)
        this.hint = hint
        if (lines > 1) { minLines = lines; gravity = Gravity.TOP }
        textSize = 15f
        setTextColor(p.text)
        setHintTextColor(p.sub)
        background = glass(isNight(), 16, true)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = onChange(s.toString().trim())
        })
    }

    private fun render() {
        p = Palette(isNight())
        val night = isNight()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(64), dp(18), dp(40))
        }
        val sections = mutableListOf<View>()
        fun add(v: View, top: Int, wrap: Boolean = false) {
            col.addView(v, LinearLayout.LayoutParams(if (wrap) -2 else -1, -2).apply { topMargin = dp(top) })
            sections.add(v)
        }

        add(label("망가렌즈", 40f, p.text, true).apply {
            gradientText(android.graphics.Color.parseColor("#0A84FF"), android.graphics.Color.parseColor("#BF5AF2"), android.graphics.Color.parseColor("#FF375F"))
        }, 0)
        add(label("화면 속 만화를 한국어로", 17f, p.sub), 2)
        add(statusPill(), 14, wrap = true)

        // 번역 설정
        val settings = card()
        settings.addView(label("번역 설정", 19f, p.text, true))
        settings.addSpaced(label("원본 언어", 13f, p.sub), 14)
        settings.addSpaced(segmentRow("lang", "ja", listOf("ja" to "일본어", "en" to "영어")), 8)
        settings.addSpaced(label("번역 모드", 13f, p.sub), 16)
        val modeDesc = label(modeText(prefs.getString("mode", "auto") ?: "auto"), 13f, p.sub)
        settings.addSpaced(segmentRow("mode", "auto", listOf("auto" to "자동", "fast" to "빠름", "quality" to "정확", "offline" to "오프라인")) {
            modeDesc.animate().alpha(0f).setDuration(120).withEndAction {
                modeDesc.text = modeText(it)
                modeDesc.animate().alpha(1f).setDuration(220).start()
            }.start()
        }, 8)
        settings.addSpaced(modeDesc, 10)
        add(settings, 22)

        // 이름 사전
        val names = card()
        names.addView(label("이름 사전", 19f, p.text, true))
        names.addSpaced(label("인물 이름과 용어를 적어 두면 어느 페이지에서나 같은 한글 이름으로 번역해요. (선택)", 13f, p.sub), 4)
        names.addSpaced(softInput(prefs.getString("glossary", "").orEmpty(), "한 줄에 하나씩\n昴=스바루\n凛太郎=린타로", 3) {
            prefs.edit().putString("glossary", it).apply()
        }, 12)
        add(names, 14)

        add(modelCard(), 14)

        // API 키
        val keys = card()
        keys.addView(label("무료 API 키", 19f, p.text, true))
        keys.addSpaced(label("하나 이상 넣어요. 많을수록 한도가 늘어요. 키는 이 폰에만 저장돼요.", 13f, p.sub), 4)
        keys.addSpaced(label("Gemini (권장)", 15f, p.text, true), 16)
        keys.addSpaced(label("위에서부터 차례로 써요. 한도가 차면 다음 키로 넘어가요. 서로 다른 구글 프로젝트에서 만든 키여야 한도가 따로 계산돼요.", 13f, p.sub), 2)
        keys.addSpaced(geminiKeyBox(), 10)
        keys.addSpaced(label("키 발급받기 (aistudio.google.com/apikey)", 14f, p.blue).apply {
            pressable(0.97f)
            setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey"))) }
        }, 10)
        val others = listOf(
            Triple("key_groq", "Groq", "console.groq.com/keys"),
            Triple("key_mistral", "Mistral", "console.mistral.ai/api-keys"),
            Triple("key_github", "GitHub Models (토큰)", "github.com/settings/personal-access-tokens"),
            Triple("key_openrouter", "OpenRouter", "openrouter.ai/keys")
        )
        val hasOther = others.any { !prefs.getString(it.first, "").isNullOrBlank() }
        val otherBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (hasOther) View.VISIBLE else View.GONE
        }
        others.forEach { (pref, name, link) ->
            otherBox.addSpaced(label(name, 15f, p.text, true), 16)
            otherBox.addSpaced(softInput(prefs.getString(pref, "").orEmpty(), "키를 붙여 넣으세요", 1) {
                prefs.edit().putString(pref, it).apply()
            }.apply { isSingleLine = true }, 8)
            otherBox.addSpaced(label("키 발급받기 ($link)", 14f, p.blue).apply {
                pressable(0.97f)
                setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://$link"))) }
            }, 8)
        }
        val toggle = label(if (hasOther) "다른 서비스 키 접기  ⌃" else "다른 서비스 키 추가 (선택)  ⌄", 15f, p.blue, true)
        toggle.pressable(0.97f)
        toggle.setOnClickListener {
            if (otherBox.visibility == View.GONE) {
                otherBox.alpha = 0f
                otherBox.visibility = View.VISIBLE
                otherBox.animate().alpha(1f).setDuration(300).start()
                toggle.text = "다른 서비스 키 접기  ⌃"
            } else {
                otherBox.animate().alpha(0f).setDuration(180).withEndAction { otherBox.visibility = View.GONE }.start()
                toggle.text = "다른 서비스 키 추가 (선택)  ⌄"
            }
        }
        keys.addSpaced(toggle, 18)
        keys.addView(otherBox)
        add(keys, 14)

        val guide = card()
        guide.addView(label("사용 방법", 19f, p.text, true))
        guide.addSpaced(label("1. 번역 시작을 누르고 권한을 허용해요\n2. '전체 화면' 공유를 선택해요\n3. 만화를 열면 자동으로 번역해요\n4. 떠 있는 버튼을 누르면 일시정지·재개, 길게 누르면 이 장면을 강제로 번역해요\n5. 일시정지하면 원문이 보여요", 15f, p.sub), 8)
        add(guide, 14)

        add(button("번역 시작", Kind.PRIMARY) { start() }, 22)
        add(button("종료", Kind.DANGER) {
            stopService(Intent(this, OverlayService::class.java))
            ui.postDelayed({ render() }, 300)
        }, 12)
        add(label("온라인 모드에서는 공유 중인 화면 이미지가 사용 중인 서비스(Google·Groq·Mistral·GitHub·OpenRouter)로 전송되고, 무료 등급에서는 제품 개선에 쓰일 수 있어요. 개인정보 화면을 보기 전에는 종료해 주세요.", 12f, p.sub), 16)

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(col)
        }
        val bg = aurora?.takeIf { it.night == night } ?: AuroraView(this, night).also { aurora = it }
        (bg.parent as? android.view.ViewGroup)?.removeView(bg)
        setContentView(android.widget.FrameLayout(this).apply {
            addView(bg, android.widget.FrameLayout.LayoutParams(-1, -1))
            addView(scroll, android.widget.FrameLayout.LayoutParams(-1, -1))
        })
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        window.insetsController?.setSystemBarsAppearance(
            if (night) 0 else (android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS),
            android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        )
        bg.resume()
        // 처음 열 때만, 위에서부터 차례로 부드럽게 떠오릅니다.
        if (animateIn) {
            animateIn = false
            sections.forEachIndexed { i, v -> v.riseIn(70L * i) }
        }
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
                background = glass(isNight(), 16, true)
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
                    row.animate().alpha(0f).scaleX(0.92f).scaleY(0.92f).setDuration(200).withEndAction {
                        rows.removeView(row)
                        if (rows.childCount == 0) addRow("")
                        renumber()
                        save()
                    }.start()
                }
            }
            row.addView(remove, LinearLayout.LayoutParams(dp(40), dp(40)))
            rows.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = if (rows.childCount == 0) 0 else dp(8) })
            renumber()
            if (value.isEmpty() && rows.childCount > 1) {
                row.alpha = 0f
                row.scaleX = 0.92f
                row.scaleY = 0.92f
                row.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(380).setInterpolator(OvershootInterpolator(1.8f)).start()
            }
            return field
        }
        val saved = prefs.getString("key", "").orEmpty().split(Regex("[\\s,;]+")).filter { it.isNotBlank() }
        if (saved.isEmpty()) addRow("") else saved.forEach { addRow(it) }
        box.addView(rows)
        box.addSpaced(label("＋ 키 추가", 15f, p.blue, true).apply {
            gravity = Gravity.CENTER
            background = glass(isNight(), 16, true)
            setPadding(0, dp(12), 0, dp(12))
            pressable()
            setOnClickListener { addRow("").requestFocus() }
        }, 8)
        return box
    }

    // 유리 트랙 위를 탄성 있게 미끄러지는 선택 표시가 있는 세그먼트
    private fun segmentRow(key: String, default: String, items: List<Pair<String, String>>, onChange: ((String) -> Unit)? = null): android.widget.FrameLayout {
        val n = items.size
        val night = isNight()
        val frame = android.widget.FrameLayout(this).apply {
            background = glass(night, 16, true)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        val thumb = View(this).apply { background = glass(night, 13, opaque = true) }
        frame.addView(thumb, android.widget.FrameLayout.LayoutParams(0, dp(38)))
        val row = LinearLayout(this)
        frame.addView(row, android.widget.FrameLayout.LayoutParams(-1, dp(38)))
        var index = items.indexOfFirst { it.first == prefs.getString(key, default) }.coerceAtLeast(0)
        val views = mutableListOf<TextView>()
        fun style() = views.forEachIndexed { i, v ->
            v.setTextColor(if (i == index) p.text else p.sub)
            v.typeface = if (i == index) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
        fun place(animate: Boolean) {
            val w = (frame.width - frame.paddingLeft - frame.paddingRight) / n
            if (w <= 0) return
            val lp = thumb.layoutParams as android.widget.FrameLayout.LayoutParams
            if (lp.width != w) { lp.width = w; thumb.layoutParams = lp }
            val x = (w * index).toFloat()
            if (animate) thumb.animate().translationX(x).setDuration(420).setInterpolator(OvershootInterpolator(1.4f)).start()
            else thumb.translationX = x
        }
        items.forEachIndexed { i, (code, name) ->
            val item = label(name, 15f, p.sub).apply {
                gravity = Gravity.CENTER
                setOnClickListener {
                    if (index == i) return@setOnClickListener
                    index = i
                    prefs.edit().putString(key, code).apply()
                    style()
                    place(true)
                    pushConfig()
                    onChange?.invoke(code)
                    // 오프라인 모델 크기·상태가 바뀌는 항목은 선택 표시가 미끄러진 뒤 화면을 갱신합니다.
                    if (key == "omodel") frame.postDelayed({ render() }, 360)
                }
            }
            views.add(item)
            row.addView(item, LinearLayout.LayoutParams(0, -1, 1f))
        }
        style()
        frame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> place(false) }
        return frame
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
