package com.example.mangalens

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

fun Context.dp(v: Int) = (v * resources.displayMetrics.density).toInt()

fun Context.isNight() =
    resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

fun Context.rounded(color: Int, radius: Int) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = dp(radius).toFloat()
}

/**
 * 리퀴드 글래스 느낌의 유리 면: 반투명한 면 + 위쪽에서 떨어지는 빛 반사 + 가장자리를 따라 흐르는 림 라이트.
 * soft: 카드 안의 입력칸처럼 한 단계 더 투명한 면, opaque: 어떤 배경 위에서도 읽혀야 하는 떠 있는 버튼용.
 */
fun Context.glass(night: Boolean, radius: Int, soft: Boolean = false, opaque: Boolean = false): Drawable {
    val r = dp(radius).toFloat()
    val white = { a: Int -> Color.argb(a, 255, 255, 255) }
    val rim = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(white(if (night) 0x90 else 0xF5), white(if (night) 0x12 else 0x38), white(if (night) 0x48 else 0xB0))
    ).apply { cornerRadius = r }
    // 글자가 또렷하게 읽히도록 면을 충분히 불투명하게 둡니다. (뒤의 오로라 색은 은은하게만 비칩니다)
    val top = when {
        opaque -> if (night) 0xF02C2C2E.toInt() else 0xFAFFFFFF.toInt()
        night -> if (soft) Color.argb(0xB8, 0x3A, 0x3A, 0x3C) else Color.argb(0xD8, 0x26, 0x26, 0x2A)
        else -> if (soft) Color.argb(0xCC, 0xFF, 0xFF, 0xFF) else Color.argb(0xEE, 0xFF, 0xFF, 0xFF)
    }
    val bottom = when {
        opaque -> if (night) 0xF01C1C1E.toInt() else 0xEEF2F4FA.toInt()
        night -> if (soft) Color.argb(0xA8, 0x2C, 0x2C, 0x2E) else Color.argb(0xCC, 0x1C, 0x1C, 0x20)
        else -> if (soft) Color.argb(0xB8, 0xF4, 0xF6, 0xFC) else Color.argb(0xDC, 0xF6, 0xF8, 0xFD)
    }
    val fill = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(top, bottom))
        .apply { cornerRadius = max(r - dp(1), 0f) }
    return LayerDrawable(arrayOf(rim, fill)).apply { setLayerInset(1, dp(1), dp(1), dp(1), dp(1)) }
}

/** 어두운 유리: 만화 위에 떠 있는 안내 문구용 */
fun Context.darkGlass(radius: Int): Drawable {
    val r = dp(radius).toFloat()
    val rim = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(Color.argb(0x80, 255, 255, 255), Color.argb(0x10, 255, 255, 255), Color.argb(0x40, 255, 255, 255))
    ).apply { cornerRadius = r }
    val fill = GradientDrawable().apply {
        setColor(Color.argb(0xDD, 0x1C, 0x1C, 0x1E))
        cornerRadius = max(r - dp(1), 0f)
    }
    return LayerDrawable(arrayOf(rim, fill)).apply { setLayerInset(1, dp(1), dp(1), dp(1), dp(1)) }
}

/** 강조색 유리: 파랑에서 남보라로 흐르는 면 + 위쪽 반짝임 */
fun Context.accent(radius: Int): Drawable {
    val r = dp(radius).toFloat()
    val base = GradientDrawable(
        GradientDrawable.Orientation.LEFT_RIGHT,
        intArrayOf(Color.parseColor("#0A84FF"), Color.parseColor("#5E5CE6"))
    ).apply { cornerRadius = r }
    val sheen = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(Color.argb(0x66, 255, 255, 255), Color.argb(0x00, 255, 255, 255))
    ).apply { cornerRadius = r }
    return LayerDrawable(arrayOf(base, sheen))
}

/** 글자에 색이 흐르는 그라데이션을 입힙니다. */
fun TextView.gradientText(vararg colors: Int) {
    paint.shader = LinearGradient(0f, 0f, paint.measureText(text.toString()), 0f, colors, null, Shader.TileMode.CLAMP)
    invalidate()
}

/** 눌렀을 때 살짝 들어가고, 떼면 탄성 있게 돌아오는 반응 */
fun View.pressable(scale: Float = 0.97f) {
    setOnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN ->
                v.animate().scaleX(scale).scaleY(scale).setDuration(110).setInterpolator(DecelerateInterpolator()).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                v.animate().scaleX(1f).scaleY(1f).setDuration(260).setInterpolator(OvershootInterpolator(1.6f)).start()
        }
        false
    }
}

/** 아래에서 부드럽게 떠오르며 나타납니다. */
fun View.riseIn(delay: Long) {
    alpha = 0f
    translationY = context.dp(14).toFloat()
    animate().alpha(1f).translationY(0f).setStartDelay(delay).setDuration(380)
        .setInterpolator(DecelerateInterpolator(2f)).start()
}

/** 천천히 흐르는 오로라 배경. 그 위의 유리 카드가 색을 머금어 보이게 합니다. */
class AuroraView(context: Context, val night: Boolean) : View(context) {
    private class Blob(val x: Float, val y: Float, val r: Float, val color: Int, val sx: Float, val sy: Float, val phase: Float)

    private val blobs = listOf(
        Blob(0.12f, 0.10f, 0.80f, Color.parseColor("#0A84FF"), 0.10f, 0.06f, 0f),
        Blob(0.92f, 0.30f, 0.72f, Color.parseColor("#BF5AF2"), 0.08f, 0.09f, 1.7f),
        Blob(0.18f, 0.62f, 0.82f, Color.parseColor("#FF375F"), 0.09f, 0.07f, 3.1f),
        Blob(0.88f, 0.92f, 0.82f, Color.parseColor("#30D5C8"), 0.07f, 0.08f, 4.4f)
    )
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var t = 0f
    private val animator = ValueAnimator.ofFloat(0f, (2 * PI).toFloat()).apply {
        duration = 48000
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            t = it.animatedValue as Float
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!animator.isStarted) animator.start() else animator.resume()
    }

    override fun onDetachedFromWindow() {
        animator.pause()
        super.onDetachedFromWindow()
    }

    fun pause() { if (animator.isStarted) animator.pause() }
    fun resume() { if (animator.isStarted) animator.resume() else animator.start() }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(if (night) Color.parseColor("#05060B") else Color.parseColor("#EEF1FA"))
        val w = width.toFloat()
        val h = height.toFloat()
        val size = max(w, h)
        val alpha = if (night) 0x50 else 0x38
        for (b in blobs) {
            val cx = (b.x + b.sx * sin(t + b.phase)) * w
            val cy = (b.y + b.sy * cos(t * 0.8f + b.phase)) * h
            val rad = b.r * size * 0.55f
            val c = (b.color and 0x00FFFFFF)
            paint.shader = RadialGradient(
                cx, cy, rad, intArrayOf((alpha shl 24) or c, c), null, Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, rad, paint)
        }
    }
}

class Palette(night: Boolean) {
    val bg = Color.parseColor(if (night) "#000000" else "#F2F2F7")
    val card = Color.parseColor(if (night) "#1C1C1E" else "#FFFFFF")
    val text = Color.parseColor(if (night) "#FFFFFF" else "#000000")
    val sub = Color.parseColor(if (night) "#C7C7CC" else "#48484A")
    val track = Color.parseColor(if (night) "#2C2C2E" else "#E3E3E8")
    val thumb = Color.parseColor(if (night) "#636366" else "#FFFFFF")
    val blue = Color.parseColor(if (night) "#0A84FF" else "#007AFF")
    val red = Color.parseColor(if (night) "#FF453A" else "#FF3B30")
    val green = Color.parseColor(if (night) "#30D158" else "#34C759")
}
