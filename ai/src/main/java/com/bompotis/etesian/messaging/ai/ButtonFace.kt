package com.bompotis.etesian.messaging.ai

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sin

/** A button's face as the N9 has them, the same as in Etesian's Store: lit from the top, and at each end half of the squircle that the icons have. */
class ButtonFace(private val base: Int, private val rim: Float) : Drawable() {
    companion object {
        const val ACCENT = 0xFF1080DD.toInt()
        private const val N = 2.8
        private val unit = Path().apply {
            for (i in 0 until 160) {
                val t = 2 * Math.PI * i / 160
                val x = (0.5 + 0.5 * sign(cos(t)) * abs(cos(t)).pow(2 / N)).toFloat(); val y = (0.5 + 0.5 * sign(sin(t)) * abs(sin(t)).pow(2 / N)).toFloat()
                if (i == 0) moveTo(x, y) else lineTo(x, y)
            }
            close()
        }
        private fun shade(c: Int, f: Float) = Color.rgb((Color.red(c) * f).toInt().coerceAtMost(255), (Color.green(c) * f).toInt().coerceAtMost(255), (Color.blue(c) * f).toInt().coerceAtMost(255))
        private fun ends(r: RectF) = Path().apply {
            val h = minOf(r.height(), r.width())
            fun end(left: Float) = Path().also { p -> unit.transform(Matrix().apply { setScale(h, h); postTranslate(left, r.top) }, p) }
            addRect(RectF(r.left + h / 2, r.top, r.right - h / 2, r.bottom), Path.Direction.CW)
            op(end(r.left), Path.Op.UNION); op(end(r.right - h), Path.Op.UNION)
        }
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = shade(base, 0.76f) }
    private var outer = Path()
    private var inner = Path()

    override fun onBoundsChange(b: Rect) { val r = RectF(b); outer = ends(r); r.inset(rim, rim); inner = ends(r); light() }
    private fun light() {
        val pressed = android.R.attr.state_pressed in state || android.R.attr.state_focused in state
        fill.shader = LinearGradient(0f, bounds.top.toFloat(), 0f, bounds.bottom.toFloat(), shade(base, if (pressed) 0.86f else 1.12f), shade(base, 0.92f), Shader.TileMode.CLAMP)
        val a = if (android.R.attr.state_enabled in state) 255 else 90
        fill.alpha = a; edge.alpha = a
    }
    override fun draw(canvas: Canvas) { canvas.drawPath(outer, edge); canvas.drawPath(inner, fill) }
    override fun isStateful() = true
    override fun onStateChange(state: IntArray): Boolean { light(); invalidateSelf(); return true }
    override fun setAlpha(alpha: Int) { fill.alpha = alpha; edge.alpha = alpha }
    override fun setColorFilter(filter: ColorFilter?) { fill.colorFilter = filter }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}
