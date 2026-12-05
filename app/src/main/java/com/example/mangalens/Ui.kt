package com.example.mangalens

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable

fun Context.dp(v: Int) = (v * resources.displayMetrics.density).toInt()

fun Context.isNight() =
    resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

fun Context.rounded(color: Int, radius: Int) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = dp(radius).toFloat()
}

class Palette(night: Boolean) {
    val bg = Color.parseColor(if (night) "#000000" else "#F2F2F7")
    val card = Color.parseColor(if (night) "#1C1C1E" else "#FFFFFF")
    val text = Color.parseColor(if (night) "#FFFFFF" else "#000000")
    val sub = Color.parseColor("#8E8E93")
    val track = Color.parseColor(if (night) "#2C2C2E" else "#E3E3E8")
    val thumb = Color.parseColor(if (night) "#636366" else "#FFFFFF")
    val blue = Color.parseColor("#007AFF")
    val red = Color.parseColor("#FF3B30")
}
