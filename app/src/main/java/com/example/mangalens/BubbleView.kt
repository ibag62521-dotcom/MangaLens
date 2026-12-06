package com.example.mangalens

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View
import kotlin.math.ceil
import kotlin.math.floor

/** 원문 글자 영역만 덮고, 원문 글자 크기에 맞춰 한국어를 그리는 뷰 */
class BubbleView(context: Context, private val bubble: Bubble) : View(context) {
    var boxWidth = 0
        private set
    var boxHeight = 0
        private set

    private val pad = context.dp(2)
    private val radius = context.dp(4).toFloat()
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bubble.background }
    private val fg = if (Color.luminance(bubble.background) > 0.4f) Color.BLACK else Color.WHITE
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        color = fg
    }
    private var size = 0f
    private var stacked = false
    private var columns: List<String> = emptyList()
    private var rowH = 0f
    private var colW = 0f
    private var layout: StaticLayout? = null

    init {
        val minSize = context.dp(8).toFloat()
        // 한글은 가나보다 꽉 차 보이므로 원문보다 약간 작게, 그리고 만화 글자 크기의 상식적인 한계(화면 폭의 5%)를 넘지 않게 합니다.
        // 장식처럼 크게 쓴 글자(말풍선 없는 대사 등)는 더 크게 허용합니다.
        val screenW = context.resources.displayMetrics.widthPixels
        val ceiling = screenW * (if (bubble.glyph >= screenW * 0.06f) 0.09f else 0.05f)
        val maxSize = maxOf(minOf(bubble.glyph * 0.9f, ceiling), minSize)
        // 원문 글자 영역에 살짝 여유를 둬서 원문이 삐져나오지 않게 합니다.
        val w0 = bubble.box.width() + context.dp(4)
        val h0 = bubble.box.height() + context.dp(4)
        stacked = bubble.vertical
        if (stacked) layoutStacked(w0, h0, minSize, maxSize) else layoutFlow(w0, h0, minSize, maxSize)
    }

    // 세로쓰기: 글자를 위에서 아래로, 줄은 오른쪽에서 왼쪽으로 쌓습니다. 띄어쓰기는 반 칸 빈틈으로 둡니다.
    private fun layoutStacked(w0: Int, h0: Int, minSize: Float, maxSize: Float) {
        val chars = bubble.text.replace(Regex("\\.{2,}|…+"), "⋮").replace(Regex("\\s+"), " ").trim().toList()
        var s = maxSize
        var result: List<String>? = null
        while (s >= minSize) {
            val cap = floor(h0 / (s * 1.05f)).toInt().coerceAtLeast(1)
            val split = split(chars, cap)
            if (split.size * s * 1.1f <= w0) { result = split; break }
            s -= 1f
        }
        var needH = h0
        if (result == null) {
            // 영역이 너무 작아 가장 작은 글자로도 안 들어가면, 영역 폭에 들어가는 줄 수로 나누고 높이를 늘립니다.
            s = minSize
            val colsAvail = floor(w0 / (s * 1.1f)).toInt().coerceAtLeast(1)
            val total = chars.sumOf { weight(it) }
            val cap = maxOf(ceil(total / colsAvail).toInt(), floor(h0 / (s * 1.05f)).toInt()).coerceAtLeast(1)
            result = split(chars, cap)
            needH = maxOf(h0, ceil(cap * s * 1.05f).toInt() + pad * 2)
        }
        size = s
        paint.textSize = s
        columns = result
        rowH = s * 1.05f
        colW = s * 1.1f
        boxWidth = maxOf(w0, ceil(columns.size * colW).toInt() + pad * 2)
        boxHeight = needH
    }

    private fun weight(c: Char) = if (c == ' ') 0.5 else 1.0

    // 줄마다 글자 수를 고르게 나누되, 단어 중간에서 끊지 않고 띄어쓰기 자리에서 줄을 바꿉니다.
    private fun split(chars: List<Char>, cap: Int): List<String> {
        val total = chars.sumOf { weight(it) }
        val cols = ceil(total / cap).toInt().coerceAtLeast(1)
        val limit = minOf(cap.toDouble(), ceil(total / cols))
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var w = 0.0
        fun flush() {
            out.add(cur.toString().trim())
            cur.setLength(0)
            w = 0.0
        }
        for (ch in chars) {
            if (ch == ' ') {
                if (cur.isEmpty()) continue
                if (w >= limit * 0.7) { flush(); continue }
            } else if (w + 1.0 > limit + 1e-6 && cur.isNotEmpty()) {
                val sp = cur.lastIndexOf(" ")
                if (sp > 0 && sp >= cur.length * 0.4) {
                    val rest = cur.substring(sp + 1)
                    out.add(cur.substring(0, sp).trim())
                    cur.setLength(0)
                    cur.append(rest)
                    w = rest.sumOf { weight(it) }
                } else flush()
            }
            cur.append(ch)
            w += weight(ch)
        }
        if (cur.isNotEmpty()) flush()
        // 마지막 줄에 한 글자만 남으면 앞줄에 붙입니다.
        if (out.size >= 2 && out.last().length == 1 && out[out.size - 2].sumOf { weight(it) } < cap) {
            val last = out.removeAt(out.size - 1)
            out[out.size - 1] = out.last() + last
        }
        return out
    }

    // 가로쓰기: 원문 영역에 들어가는 가장 큰 글자 크기를 찾습니다.
    private fun layoutFlow(w0: Int, h0: Int, minSize: Float, maxSize: Float) {
        val inner = (w0 - pad * 2).coerceAtLeast(1)
        var s = maxSize
        var result: StaticLayout? = null
        while (s >= minSize) {
            paint.textSize = s
            val l = build(inner)
            if (l.height <= h0 - pad * 2) { result = l; break }
            s -= 1f
        }
        if (result == null) {
            s = minSize
            paint.textSize = s
            result = build(inner)
        }
        size = s
        layout = result
        boxWidth = w0
        boxHeight = maxOf(h0, result.height + pad * 2)
    }

    private fun build(width: Int) = StaticLayout.Builder
        .obtain(bubble.text, 0, bubble.text.length, paint, width)
        .setAlignment(android.text.Layout.Alignment.ALIGN_CENTER)
        .setIncludePad(false)
        .build()

    override fun onDraw(canvas: Canvas) {
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), radius, radius, bgPaint)
        if (!stacked) {
            val l = layout ?: return
            canvas.save()
            canvas.translate(pad.toFloat(), (height - l.height) / 2f)
            l.draw(canvas)
            canvas.restore()
            return
        }
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = size
        val shift = -(paint.ascent() + paint.descent()) / 2f
        val right = (width + columns.size * colW) / 2f
        columns.forEachIndexed { c, col ->
            val cx = right - (c + 0.5f) * colW
            val total = col.sumOf { weight(it) }.toFloat()
            var y = (height - total * rowH) / 2f
            col.forEach { ch ->
                val cell = weight(ch).toFloat() * rowH
                if (ch != ' ') canvas.drawText(ch.toString(), cx, y + cell / 2f + shift, paint)
                y += cell
            }
        }
    }
}
