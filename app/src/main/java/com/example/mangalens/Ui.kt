package com.example.mangalens

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.view.MotionEvent
import android.view.View

fun Context.dp(v: Int) = (v * resources.displayMetrics.density).toInt()

fun Context.isNight() =
    resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

/** 단색 둥근 면. iOS는 그림자·테두리 없이 면의 색 차이만으로 층을 나눕니다. */
fun Context.rounded(color: Int, radius: Int) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = dp(radius).toFloat()
}

/** 반투명 어두운 안내 칩 (만화 위에 뜨는 문구용) */
fun Context.chipBackground(): Drawable = rounded(Color.argb(0xE6, 0x1C, 0x1C, 0x1E), 14)

/** 떠 있는 버튼용 흰 원 + 얇은 테두리 */
fun Context.floatingBackground(): Drawable {
    val ring = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(0x1F, 0, 0, 0)) }
    val fill = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
    return LayerDrawable(arrayOf(ring, fill)).apply { setLayerInset(1, 1, 1, 1, 1) }
}

/**
 * iOS의 눌림 표시: 크기가 변하지 않고, 누르는 동안 살짝 흐려졌다가 돌아옵니다. (UIKit의 highlighted 상태)
 */
fun View.pressable(dim: Float = 0.55f) {
    setOnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> v.animate().alpha(dim).setDuration(60).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().alpha(1f).setDuration(220).start()
        }
        false
    }
}

/** 목록 행을 누를 때 회색으로 잠깐 칠해지는 표시 */
fun Context.rowHighlight(base: Int, highlight: Int, radius: Int = 0): Drawable {
    val mask = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(radius).toFloat() }
    return RippleDrawable(ColorStateList.valueOf(highlight), rounded(base, radius), mask)
}

/** iOS 시스템 색 (밝게/어둡게 각각의 값) */
class Palette(night: Boolean) {
    val bg = Color.parseColor(if (night) "#000000" else "#F2F2F7")          // systemGroupedBackground
    val card = Color.parseColor(if (night) "#1C1C1E" else "#FFFFFF")        // secondarySystemGroupedBackground
    val text = Color.parseColor(if (night) "#FFFFFF" else "#000000")        // label
    val sub = Color.parseColor(if (night) "#A0A0A8" else "#66666B")         // secondaryLabel (읽기 쉽게 약간 진하게)
    val hint = Color.parseColor(if (night) "#6E6E73" else "#AEAEB2")        // placeholder / tertiary
    val line = Color.parseColor(if (night) "#38383A" else "#D8D8DC")        // separator
    val track = Color.parseColor(if (night) "#2C2C2E" else "#E3E3E8")       // segmented control track
    val thumb = Color.parseColor(if (night) "#636366" else "#FFFFFF")       // segmented control thumb
    val field = Color.parseColor(if (night) "#2C2C2E" else "#F2F2F7")       // 입력칸 면
    val blue = Color.parseColor(if (night) "#0A84FF" else "#007AFF")
    val blueSoft = Color.parseColor(if (night) "#1F3A5F" else "#E5F0FF")
    val red = Color.parseColor(if (night) "#FF453A" else "#FF3B30")
    val redSoft = Color.parseColor(if (night) "#4A2220" else "#FFE9E7")
    val green = Color.parseColor(if (night) "#30D158" else "#34C759")
    val press = Color.parseColor(if (night) "#3A3A3C" else "#D1D1D6")
}
