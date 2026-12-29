package com.estelle.apkexplorer.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue

object ApkExplorerTheme {
    val Accent = Color.parseColor("#0F766E")
    val CanvasLight = Color.parseColor("#F8FAFC")
    val SurfaceLight = Color.parseColor("#FFFFFF")
    val BorderLight = Color.parseColor("#E2E8F0")
    val InkLight = Color.parseColor("#0F172A")
    val MutedLight = Color.parseColor("#64748B")

    val CanvasDark = Color.parseColor("#0F172A")
    val SurfaceDark = Color.parseColor("#1E293B")
    val BorderDark = Color.parseColor("#334155")
    val InkDark = Color.parseColor("#F1F5F9")
    val MutedDark = Color.parseColor("#94A3B8")

    val StatusOk = Color.parseColor("#15803D")
    val StatusWarn = Color.parseColor("#B45309")
    val StatusError = Color.parseColor("#B91C1C")

    fun Context.dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        resources.displayMetrics
    ).toInt()

    fun roundedBox(
        context: Context,
        fillColor: Int,
        strokeColor: Int? = null,
        radiusDp: Int = 10
    ): GradientDrawable = GradientDrawable().apply {
        setColor(fillColor)
        cornerRadius = context.dp(radiusDp).toFloat()
        if (strokeColor != null) {
            setStroke(context.dp(1), strokeColor)
        }
    }
}
