package com.example.singboxlite.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import android.view.animation.LinearInterpolator
import com.example.singboxlite.R

enum class LinkState { OFF, CONNECTING, LIVE }

/** The one control on the home page: a ring when off, a turning arc while connecting, a solid disc when live. */
class DialView(context: Context) : View(context) {
    private var state = LinkState.OFF
    private var angle = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val animator = ValueAnimator.ofFloat(0f, 360f).apply {
        duration = 900
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { angle = it.animatedValue as Float; invalidate() }
    }

    init {
        isFocusable = true
        background = context.touchable(null, 88)
    }

    fun setState(value: LinkState) {
        state = value
        animate(isShown)
        invalidate()
    }

    private fun animate(visible: Boolean) {
        if (visible && state == LinkState.CONNECTING) {
            if (!animator.isStarted) animator.start()
        } else animator.cancel()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        animate(isVisible)
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val c = width / 2f
        val stroke = context.dp(3).toFloat()
        val r = c - stroke
        val live = state == LinkState.LIVE
        paint.strokeWidth = stroke
        paint.style = if (live) Paint.Style.FILL else Paint.Style.STROKE
        paint.color = context.getColor(if (live) R.color.live else R.color.line)
        canvas.drawCircle(c, c, r, paint)
        paint.style = Paint.Style.STROKE
        paint.color = context.getColor(if (live) R.color.bg else R.color.ink)
        if (state == LinkState.CONNECTING) canvas.drawArc(c - r, c - r, c + r, c + r, angle, 80f, false, paint)
        // power glyph
        val g = width * 0.14f
        paint.strokeWidth = context.dp(4).toFloat()
        canvas.drawArc(c - g, c - g, c + g, c + g, -55f, 290f, false, paint)
        canvas.drawLine(c, c - g * 1.3f, c, c - g * 0.25f, paint)
    }
}
