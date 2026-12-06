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
        val maxSize = maxOf(bubble.glyph * 1.05f, minSize)
        // 원문 글자 영역에 살짝 여유를 둬서 원문이 삐져나오지 않게 합니다.
        val w0 = bubble.box.width() + context.dp(4)
        val h0 = bubble.box.height() + context.dp(4)
        stacked = bubble.vertical && h0 > w0 * 1.3f
        if (stacked) layoutStacked(w0, h0, minSize, maxSize) else layoutFlow(w0, h0, minSize, maxSize)
    }

    // 세로쓰기: 글자를 위에서 아래로, 줄은 오른쪽에서 왼쪽으로 쌓습니다.
    private fun layoutStacked(w0: Int, h0: Int, minSize: Float, maxSize: Float) {
        val chars = bubble.text.replace(Regex("\\.{2,}|…+"), "⋮").filter { !it.isWhitespace() }.map { it.toString() }
        val n = chars.size
        var s = maxSize
        var cols = 1
        var perCol = n
        var found = false
        while (s >= minSize) {
            perCol = floor(h0 / (s * 1.05f)).toInt().coerceAtLeast(1)
            cols = ceil(n / perCol.toFloat()).toInt().coerceAtLeast(1)
            if (cols * s * 1.1f <= w0) { found = true; break }
            s -= 1f
        }
        if (!found) {
            s = minSize
            perCol = floor(h0 / (s * 1.05f)).toInt().coerceAtLeast(1)
            cols = ceil(n / perCol.toFloat()).toInt().coerceAtLeast(1)
        }
        size = s
        paint.textSize = s
        perCol = ceil(n / cols.toFloat()).toInt().coerceAtLeast(1) // 줄마다 글자 수를 고르게
        columns = chars.chunked(perCol).map { it.joinToString("") }
        rowH = s * 1.05f
        colW = s * 1.1f
        boxWidth = maxOf(w0, ceil(cols * colW).toInt() + pad * 2)
        boxHeight = h0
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
            val chars = col.toList()
            val top = (height - chars.size * rowH) / 2f
            chars.forEachIndexed { r, ch ->
                canvas.drawText(ch.toString(), cx, top + (r + 0.5f) * rowH + shift, paint)
            }
        }
    }
}
