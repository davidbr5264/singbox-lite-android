package com.example.singboxlite.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.text.TextUtils
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import com.example.singboxlite.R

enum class LinkState { OFF, CONNECTING, LIVE }

/**
 * Where traffic goes: this phone, the server, the internet. The line between them is dashed while
 * disconnected, moves while connecting, and turns solid once the tunnel is up.
 */
class RouteView(context: Context) : LinearLayout(context) {

    class Stop(val title: TextView, val detail: TextView, val rail: Rail, val row: View)

    val phone: Stop
    val server: Stop
    val internet: Stop

    private var state = LinkState.OFF
    private var animator: ValueAnimator? = null

    init {
        orientation = VERTICAL
        phone = addStop(first = true, last = false)
        server = addStop(first = false, last = false)
        internet = addStop(first = false, last = true)
    }

    private fun addStop(first: Boolean, last: Boolean): Stop = with(context) {
        val rail = Rail(this, first, last)
        val title = text(size = 17f, medium = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val detail = text(size = 13f, color = R.color.muted).apply {
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        val words = column().apply {
            setPadding(dp(8), dp(14), dp(8), dp(14))
            addView(title)
            addView(detail, params(top = 2))
        }
        val row = LinearLayout(this).apply {
            isBaselineAligned = false
            addView(rail, LayoutParams(dp(40), MATCH))
            addView(words, params(width = 0, weight = 1f))
        }
        addView(row, params())
        Stop(title, detail, rail, row)
    }

    fun setState(value: LinkState) {
        if (value == state && (animator != null) == (value == LinkState.CONNECTING)) return
        state = value
        animator?.cancel()
        animator = null
        if (value == LinkState.CONNECTING && isAttachedToWindow) startAnimation()
        listOf(phone, server, internet).forEach { it.rail.invalidate() }
    }

    private fun startAnimation() {
        animator = ValueAnimator.ofFloat(0f, context.dp(12).toFloat()).apply {
            duration = 500
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { a ->
                listOf(phone, server, internet).forEach {
                    it.rail.phase = -(a.animatedValue as Float)
                    it.rail.invalidate()
                }
            }
            start()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (state == LinkState.CONNECTING && animator == null) startAnimation()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    inner class Rail(context: Context, private val first: Boolean, private val last: Boolean) : View(context) {
        var phase = 0f
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            val color = context.getColor(
                when (state) {
                    LinkState.LIVE -> R.color.live
                    LinkState.CONNECTING -> R.color.primary
                    LinkState.OFF -> R.color.muted
                }
            )
            val x = width / 2f
            val nodeY = context.dp(25).toFloat()
            val radius = context.dp(7).toFloat()

            paint.color = color
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = context.dp(3).toFloat()
            paint.pathEffect =
                if (state == LinkState.LIVE) null
                else DashPathEffect(floatArrayOf(context.dp(6).toFloat(), context.dp(6).toFloat()), phase)
            path.reset()
            if (!first) {
                path.moveTo(x, 0f)
                path.lineTo(x, nodeY - radius)
            }
            if (!last) {
                path.moveTo(x, nodeY + radius)
                path.lineTo(x, height.toFloat())
            }
            canvas.drawPath(path, paint)

            paint.pathEffect = null
            paint.style = if (state == LinkState.LIVE) Paint.Style.FILL_AND_STROKE else Paint.Style.STROKE
            canvas.drawCircle(x, nodeY, radius, paint)
        }
    }
}
