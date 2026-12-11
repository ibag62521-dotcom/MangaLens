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
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.text.InputType
import android.text.TextWatcher
import android.text.Editable
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    companion object {
        // MainActivity와 화면 번역 서비스는 같은 프로세스의 UI 스레드를 사용합니다.
        private var visibleActivities = 0
        val isVisible get() = visibleActivities > 0
    }

    private lateinit var p: Palette
    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        actionBar?.hide()
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        // 자동 점검(에뮬레이터 테스트)용: 실행할 때 autostart를 주면 번역 시작을 바로 누른 것처럼 동작합니다.
        if (savedInstanceState == null && intent?.getBooleanExtra("autostart", false) == true) ui.postDelayed({ start() }, 1500)
    }

    override fun onStart() {
        super.onStart()
        visibleActivities++
    }

    override fun onStop() {
        visibleActivities--
        super.onStop()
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


    // ---------- 클래식 iOS(설정 앱) 스타일 구성 요소 ----------
    private fun label(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    private fun LinearLayout.addSpaced(v: View, top: Int) {
        addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
    }

    // 행 사이의 머리카락 두께 구분선 (왼쪽 16dp 들여쓰기)
    private fun hairline(): android.graphics.drawable.Drawable {
        val line = android.graphics.drawable.GradientDrawable().apply {
            setColor(p.line)
            setSize(1, maxOf(1, (resources.displayMetrics.density / 2f).toInt()))
        }
        return android.graphics.drawable.InsetDrawable(line, dp(16), 0, 0, 0)
    }

    /** 둥근 흰(어두운 모드에선 짙은 회색) 그룹 상자. 행들 사이에 구분선이 들어갑니다. */
    private fun group(vararg rows: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(p.card, 12)
        clipToOutline = true
        showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
        dividerDrawable = hairline()
        rows.forEach { addView(it, LinearLayout.LayoutParams(-1, -2)) }
    }

    private fun caption(s: String) = label(s, 13f, p.sub).apply {
        setPadding(dp(16), 0, dp(16), 0)
        setLineSpacing(0f, 1.1f)
    }

    private fun sectionHeader(s: String) = label(s, 13f, p.sub, true).apply { setPadding(dp(16), 0, dp(16), 0) }

    /** 머리글 + 본문 + 바닥글 한 묶음 */
    private fun section(header: String?, body: View, footer: View? = null) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        if (header != null) addSpaced(sectionHeader(header), 0)
        addSpaced(body, if (header != null) 7 else 0)
        if (footer != null) addSpaced(footer, 8)
    }

    /** 일반 행: 글자 하나 */
    private fun textRow(v: View) = LinearLayout(this).apply {
        setPadding(dp(16), dp(13), dp(16), dp(13))
        addView(v, LinearLayout.LayoutParams(-1, -2))
    }

    /** 탭하는 행 (iOS의 파란/빨간 글자 셀) */
    private fun actionRow(text: String, color: Int, bold: Boolean = false, center: Boolean = false, onClick: () -> Unit) =
        label(text, 17f, color, bold).apply {
            if (center) gravity = Gravity.CENTER
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = rowHighlight(p.card, p.press)
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun fieldRow(title: String?, initial: String, hint: String, lines: Int = 1, onChange: (String) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (lines > 1) Gravity.TOP else Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(4))
        }
        if (title != null) row.addView(label(title, 17f, p.text), LinearLayout.LayoutParams(dp(96), -2))
        row.addView(EditText(this).apply {
            setText(initial)
            this.hint = hint
            textSize = 17f
            setTextColor(p.text)
            setHintTextColor(p.hint)
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            setPadding(0, dp(10), 0, dp(10))
            if (lines > 1) { minLines = lines; gravity = Gravity.TOP } else { isSingleLine = true; inputType = InputType.TYPE_CLASS_TEXT }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) = onChange(s.toString().trim())
            })
        }, LinearLayout.LayoutParams(0, -2, 1f))
        return row
    }

    private enum class Kind { PRIMARY, TINT_RED }

    /** 가득 찬 둥근 버튼 (iOS 'filled' 버튼) */
    private fun button(s: String, kind: Kind, onClick: () -> Unit) =
        label(s, 17f, if (kind == Kind.PRIMARY) android.graphics.Color.WHITE else p.red, true).apply {
            gravity = Gravity.CENTER
            background = rounded(if (kind == Kind.PRIMARY) p.blue else p.redSoft, 14)
            setPadding(dp(16), dp(15), dp(16), dp(15))
            pressable()
            setOnClickListener { onClick() }
        }

    private fun modeText(mode: String) = when (mode) {
        "fast" -> "가벼운 모델부터 써서 빨라요."
        "quality" -> "성능 좋은 모델부터 써서 정확해요."
        "offline" -> "인터넷·API 키 없이 기기 안에서만 번역해요."
        else -> "장면에 맞는 모델을 알아서 골라요. 글자 없는 장면은 건너뛰고, 본 페이지는 저장해 둬요."
    } + if (mode == "offline") "" else "\n한도가 차면 다음 키·모델, 그다음 오프라인 모델로 자동으로 넘어가요."

    private fun statusRow(): LinearLayout {
        val running = OverlayService.running
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(13), dp(16), dp(13))
            addView(label("상태", 17f, p.text), LinearLayout.LayoutParams(0, -2, 1f))
            addView(View(this@MainActivity).apply { background = rounded(if (running) p.green else p.hint, 8) },
                LinearLayout.LayoutParams(dp(9), dp(9)).apply { rightMargin = dp(8) })
            addView(label(if (running) "번역 실행 중" else "대기 중", 17f, p.sub))
        }
    }

    private fun modelCard(): LinearLayout {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(sectionHeader("오프라인 번역 모델"))
        box.addSpaced(segmentRow("omodel", "e2b", listOf("e2b" to "E2B 빠름", "e4b" to "E4B 정확")), 7)
        val status = label("", 17f, p.text)
        modelStatus = status
        box.addSpaced(group(textRow(status)), 12)
        box.addSpaced(caption("Gemma 4 · Google · Apache-2.0 라이선스. 저장 공간 ${sizeText()}. E4B는 더 정확하지만 느리고 램을 더 써요(8GB 이상 권장)."), 8)
        val downloading = downloadState() != null
        val text = when {
            downloading -> "내려받기 취소"
            modelReady() -> "모델 삭제"
            else -> "모델 받기 (Wi-Fi 권장)"
        }
        val color = if (modelReady() || downloading) p.red else p.blue
        box.addSpaced(group(actionRow(text, color, center = true) {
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
        }), 12)
        refreshModel()
        return box
    }

    private fun render() {
        p = Palette(isNight())
        val night = isNight()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(40))
        }
        fun add(v: View, top: Int) = col.addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })

        // 큰 제목 (Large Title)
        add(label("망가렌즈", 34f, p.text, true).apply { setPadding(dp(4), dp(8), 0, 0) }, 0)
        add(label("화면 속 만화를 한국어로", 17f, p.sub).apply { setPadding(dp(4), 0, 0, 0) }, 2)
        add(section(null, group(statusRow())), 20)

        // 번역 설정
        add(section("원본 언어", segmentRow("lang", "ja", listOf("ja" to "일본어", "en" to "영어"))), 28)
        val modeDesc = caption(modeText(prefs.getString("mode", "auto") ?: "auto"))
        add(section("번역 모드", segmentRow("mode", "auto", listOf("auto" to "자동", "fast" to "빠름", "quality" to "정확", "offline" to "오프라인")) {
            modeDesc.animate().alpha(0f).setDuration(100).withEndAction {
                modeDesc.text = modeText(it)
                modeDesc.animate().alpha(1f).setDuration(180).start()
            }.start()
        }, modeDesc), 24)

        // 이름 사전
        add(section("이름 사전 (선택)",
            group(fieldRow(null, prefs.getString("glossary", "").orEmpty(), "한 줄에 하나씩\n昴=스바루\n凛太郎=린타로", 3) {
                prefs.edit().putString("glossary", it).apply()
            }),
            caption("인물 이름과 용어를 적어 두면 어느 페이지에서나 같은 한글 이름으로 번역해요.")), 24)

        add(modelCard(), 24)

        // API 키
        add(section("Gemini 무료 API 키 (권장)", geminiKeyBox(),
            caption("위에서부터 차례로 써요. 한도가 차면 다음 키로 넘어가요. 서로 다른 구글 프로젝트에서 만든 키여야 한도가 따로 계산돼요. 키는 이 폰에만 저장돼요.")), 24)
        add(section(null, group(actionRow("Gemini 키 발급받기  ›", p.blue) {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey")))
        })), 12)

        val others = listOf(
            Triple("key_groq", "Groq", "console.groq.com/keys"),
            Triple("key_mistral", "Mistral", "console.mistral.ai/api-keys"),
            Triple("key_openrouter", "OpenRouter", "openrouter.ai/keys")
        )
        val hasOther = others.any { !prefs.getString(it.first, "").isNullOrBlank() }
        val otherBox = section("다른 서비스 키 (선택)",
            group(*others.map { (pref, name, _) ->
                fieldRow(name, prefs.getString(pref, "").orEmpty(), "키를 붙여 넣으세요") { prefs.edit().putString(pref, it).apply() }
            }.toTypedArray()),
            caption("발급: " + others.joinToString("\n") { "${it.second}  ${it.third}" })
        ).apply { visibility = if (hasOther) View.VISIBLE else View.GONE }
        val toggleText = { open: Boolean -> if (open) "다른 서비스 키 접기" else "다른 서비스 키 추가" }
        val toggle = actionRow(toggleText(hasOther), p.blue) {}
        toggle.setOnClickListener {
            val open = otherBox.visibility == View.GONE
            if (open) {
                otherBox.alpha = 0f
                otherBox.visibility = View.VISIBLE
                otherBox.animate().alpha(1f).setDuration(220).start()
            } else {
                otherBox.animate().alpha(0f).setDuration(140).withEndAction { otherBox.visibility = View.GONE }.start()
            }
            toggle.text = toggleText(open)
        }
        add(section(null, group(toggle)), 12)
        add(otherBox, 12)

        add(section("사용 방법", group(textRow(label(
            "1. 번역 시작을 누르고 권한을 허용해요\n2. '전체 화면' 공유를 선택해요\n3. 만화를 열면 자동으로 번역해요\n4. 떠 있는 버튼을 누르면 일시정지·재개, 길게 누르면 이 장면을 강제로 번역해요\n5. 일시정지하면 원문이 보여요",
            16f, p.text).apply { setLineSpacing(0f, 1.2f) }))), 24)

        add(button("번역 시작", Kind.PRIMARY) { start() }, 28)
        add(button("종료", Kind.TINT_RED) {
            stopService(Intent(this, OverlayService::class.java))
            ui.postDelayed({ render() }, 300)
        }, 12)
        add(caption("온라인 모드에서는 공유 중인 화면 이미지가 사용 중인 서비스(Google·Groq·Mistral·OpenRouter)로 전송되고, 무료 등급에서는 제품 개선에 쓰일 수 있어요. 개인정보 화면을 보기 전에는 종료해 주세요."), 16)

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_ALWAYS
            clipToPadding = false
            addView(col)
        }
        // 상태 표시줄·내비게이션 막대 아래로 내용이 들어가지 않도록 여백을 줍니다.
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
            v.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }
        setContentView(android.widget.FrameLayout(this).apply {
            setBackgroundColor(p.bg)
            addView(scroll, android.widget.FrameLayout.LayoutParams(-1, -1))
        })
        window.decorView.setBackgroundColor(p.bg)
        window.statusBarColor = p.bg
        window.navigationBarColor = p.bg
        window.insetsController?.setSystemBarsAppearance(
            if (night) 0 else (android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS),
            android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        )
    }

    // Gemini 키: 번호가 붙은 목록 행. 위에서부터 차례로 쓰고, 한도가 차면 다음 키로 넘어갑니다.
    private fun geminiKeyBox(): LinearLayout {
        val rows = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
            dividerDrawable = hairline()
        }
        fun fields() = (0 until rows.childCount).map { ((rows.getChildAt(it) as LinearLayout).getChildAt(1) as EditText) }
        fun save() {
            prefs.edit().putString("key", fields().map { it.text.toString().trim() }.filter { it.isNotEmpty() }.joinToString("\n")).apply()
        }
        fun renumber() {
            for (i in 0 until rows.childCount) ((rows.getChildAt(i) as LinearLayout).getChildAt(0) as TextView).text = "키 ${i + 1}"
        }
        fun addRow(value: String): EditText {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(2), dp(4), dp(2))
            }
            row.addView(label("", 17f, p.text), LinearLayout.LayoutParams(dp(56), -2))
            val field = EditText(this).apply {
                setText(value)
                hint = "키를 붙여 넣으세요"
                isSingleLine = true
                inputType = InputType.TYPE_CLASS_TEXT
                textSize = 17f
                setTextColor(p.text)
                setHintTextColor(p.hint)
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                setPadding(0, dp(12), dp(8), dp(12))
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(s: Editable?) = save()
                })
            }
            row.addView(field, LinearLayout.LayoutParams(0, -2, 1f))
            val remove = label("삭제", 15f, p.red).apply {
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(10), dp(12), dp(10))
                pressable()
                setOnClickListener {
                    row.animate().alpha(0f).setDuration(150).withEndAction {
                        rows.removeView(row)
                        if (rows.childCount == 0) addRow("")
                        renumber()
                        save()
                    }.start()
                }
            }
            row.addView(remove)
            rows.addView(row, LinearLayout.LayoutParams(-1, -2))
            renumber()
            if (value.isEmpty() && rows.childCount > 1) {
                row.alpha = 0f
                row.animate().alpha(1f).setDuration(220).start()
            }
            return field
        }
        val saved = prefs.getString("key", "").orEmpty().split(Regex("[\\s,;]+")).filter { it.isNotBlank() }
        if (saved.isEmpty()) addRow("") else saved.forEach { addRow(it) }
        return group(rows, actionRow("＋  키 추가", p.blue) { addRow("").requestFocus() })
    }

    // iOS 세그먼트 컨트롤: 회색 트랙 위를 흰 선택 칩이 짧게 미끄러집니다.
    private fun segmentRow(key: String, default: String, items: List<Pair<String, String>>, onChange: ((String) -> Unit)? = null): android.widget.FrameLayout {
        val n = items.size
        val frame = android.widget.FrameLayout(this).apply {
            background = rounded(p.track, 10)
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        val thumbFill = rounded(p.thumb, 8)
        val thumbEdge = rounded(android.graphics.Color.argb(0x22, 0, 0, 0), 8)
        val thumb = View(this).apply {
            background = android.graphics.drawable.LayerDrawable(arrayOf(thumbEdge, thumbFill)).apply { setLayerInset(1, 0, 0, 0, 1) }
        }
        frame.addView(thumb, android.widget.FrameLayout.LayoutParams(0, dp(34)))
        val row = LinearLayout(this)
        frame.addView(row, android.widget.FrameLayout.LayoutParams(-1, dp(34)))
        var index = items.indexOfFirst { it.first == prefs.getString(key, default) }.coerceAtLeast(0)
        val views = mutableListOf<TextView>()
        fun style() = views.forEachIndexed { i, v ->
            v.setTextColor(p.text)
            v.typeface = if (i == index) Typeface.create("sans-serif-medium", Typeface.BOLD) else Typeface.DEFAULT
        }
        fun place(animate: Boolean) {
            val w = (frame.width - frame.paddingLeft - frame.paddingRight) / n
            if (w <= 0) return
            val lp = thumb.layoutParams as android.widget.FrameLayout.LayoutParams
            if (lp.width != w) { lp.width = w; thumb.layoutParams = lp }
            val x = (w * index).toFloat()
            if (animate) thumb.animate().translationX(x).setDuration(200).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
            else thumb.translationX = x
        }
        items.forEachIndexed { i, (code, name) ->
            val item = label(name, 15f, p.text).apply {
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
                    if (key == "omodel") frame.postDelayed({ render() }, 240)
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
        val hasKey = prefs.getString("e2e_mock", "") == "1" || listOf("key", "key_groq", "key_mistral", "key_openrouter")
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
