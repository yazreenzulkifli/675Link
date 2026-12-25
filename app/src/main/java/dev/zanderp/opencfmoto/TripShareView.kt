// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Preview of the picture to share, in a fixed 1080x1920 frame, as a row of cards with one per look.
 * The cards beside the current one peek in at the edges. [export] draws the same frame as the middle
 * card, so the saved image matches it. Swiping sideways changes the look, dragging up or
 * down moves the overlay, and two fingers move it anywhere and resize it.
 */
class TripShareView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    enum class Style { PHOTO, DARK, STICKER }

    var style = Style.DARK
        set(v) { field = v; invalidate() }
    var overlay: Bitmap? = null
        set(v) { field = v; invalidate() }
    var photo: Bitmap? = null
        set(v) { field = v; invalidate() }

    /** Whether there is a look this many steps after (or, when negative, before) the current one. */
    var hasPage: (Int) -> Boolean = { false }

    /** The overlay for that look, or null while it is still being drawn. */
    var pageOverlay: (Int) -> Bitmap? = { null }

    /** Called when a swipe has settled on the next (1) or previous (-1) look. */
    var onSwiped: (Int) -> Unit = {}

    private var gesture = Gesture.NONE
    private var slide = 0f
    private var fit = 1f
    private val page = Path()
    private var settle: ValueAnimator? = null
    private var velocity: VelocityTracker? = null
    private var downX = 0f
    private var downY = 0f
    private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop
    private val flingSpeed = ViewConfiguration.get(ctx).scaledMinimumFlingVelocity * 6

    private var cx = W / 2f
    private var cy = H / 2f
    private var zoom = DEFAULT_ZOOM
    private var lastX = 0f
    private var lastY = 0f

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fill = Paint()
    private val dark = Paint().apply {
        shader = LinearGradient(0f, 0f, 0f, H, 0xFF1E293B.toInt(), 0xFF0B1120.toInt(), Shader.TileMode.CLAMP)
    }

    private val pinch = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoom = (zoom * d.scaleFactor).coerceIn(0.35f, 1.3f)
            invalidate()
            return true
        }
    })

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        // Leave room at both sides for the neighbours to peek in.
        fit = min(h / H, w * 0.7f / W)
        val r = 18 * resources.displayMetrics.density / fit
        page.rewind()
        page.addRoundRect(0f, 0f, W, H, r, r, Path.Direction.CW)
    }

    override fun onDraw(canvas: Canvas) {
        for (step in -2..2) {
            if (step != 0 && !hasPage(step)) continue
            val x = slide + step * PITCH
            if ((abs(x) - W / 2) * fit > width / 2f) continue
            val away = min(abs(x) / PITCH, 1f)
            val s = fit * (1 - 0.06f * away)
            canvas.save()
            canvas.translate(width / 2f + x * fit, height / 2f)
            canvas.scale(s, s)
            canvas.translate(-W / 2, -H / 2)
            canvas.clipPath(page)
            if (style == Style.STICKER) drawChecker(canvas)
            drawBackground(canvas)
            (if (step == 0) overlay else pageOverlay(step))?.let { drawOverlay(canvas, it) }
            // Neighbours are paler, so the middle one reads as the chosen one.
            canvas.drawColor(Color.argb((away * 0x66).toInt(), 0xF4, 0xF9, 0xFB))
            canvas.restore()
        }
    }

    /** The finished picture. The sticker is only the overlay, with a see-through background. */
    fun export(): Bitmap? {
        val o = overlay ?: return null
        if (style == Style.STICKER) return o
        return Bitmap.createBitmap(W.toInt(), H.toInt(), Bitmap.Config.ARGB_8888).also {
            val canvas = Canvas(it)
            drawBackground(canvas)
            drawOverlay(canvas, o)
        }
    }

    private fun drawBackground(canvas: Canvas) {
        val p = photo
        if (style == Style.PHOTO && p != null) {
            val s = max(W / p.width, H / p.height)
            canvas.drawBitmap(p, null, centered(W / 2, H / 2, p.width * s, p.height * s), bitmapPaint)
            canvas.drawColor(0x26000000)
        } else if (style != Style.STICKER) {
            canvas.drawRect(0f, 0f, W, H, dark)
        }
    }

    private fun drawOverlay(canvas: Canvas, o: Bitmap) {
        val sticker = style == Style.STICKER
        val z = if (sticker) DEFAULT_ZOOM else zoom
        val x = if (sticker) W / 2 else cx
        val y = if (sticker) H / 2 else cy
        canvas.drawBitmap(o, null, centered(x, y, o.width * z, o.height * z), bitmapPaint)
    }

    private fun centered(x: Float, y: Float, w: Float, h: Float) =
        RectF(x - w / 2, y - h / 2, x + w / 2, y + h / 2)

    private fun drawChecker(canvas: Canvas) {
        for (row in 0 until (H / CELL).toInt()) for (col in 0 until (W / CELL).toInt()) {
            fill.color = if ((row + col) % 2 == 0) 0xFF64748B.toInt() else 0xFF7B8AA0.toInt()
            canvas.drawRect(col * CELL, row * CELL, (col + 1) * CELL, (row + 1) * CELL, fill)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            settle?.end()
            gesture = Gesture.NONE
            downX = e.x
            downY = e.y
            velocity = VelocityTracker.obtain()
        }
        velocity?.addMovement(e)
        if (style != Style.STICKER) pinch.onTouchEvent(e)
        // Follow the centre of all fingers; re-anchor when a finger goes down or up.
        val lifted = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) e.actionIndex else -1
        val fingers = (0 until e.pointerCount).filter { it != lifted }
        val x = fingers.map { e.getX(it) }.average().toFloat()
        val y = fingers.map { e.getY(it) }.average().toFloat()
        when (e.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                gesture = if (style == Style.STICKER) Gesture.IGNORE else Gesture.FREE
                slide = 0f
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> onDrag(x, y)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val cancelled = e.actionMasked == MotionEvent.ACTION_CANCEL
                if (gesture == Gesture.SWIPE) finishSwipe(cancelled)
                if (gesture == Gesture.NONE && !cancelled) onTap(e.x)
                velocity?.recycle()
                velocity = null
            }
        }
        lastX = x
        lastY = y
        return true
    }

    private fun onDrag(x: Float, y: Float) {
        if (gesture == Gesture.NONE) {
            val dx = abs(x - downX)
            val dy = abs(y - downY)
            if (hypot(dx, dy) < touchSlop) return
            gesture = when {
                dx > dy -> Gesture.SWIPE
                style == Style.STICKER -> Gesture.IGNORE
                else -> Gesture.VERTICAL
            }
        }
        val stepX = (x - lastX) / fit
        val stepY = (y - lastY) / fit
        when (gesture) {
            Gesture.SWIPE -> {
                // Drags stiffly when there is no further look on that side.
                val stiff = !hasPage(if (slide + stepX < 0) 1 else -1)
                slide = (slide + if (stiff) stepX * 0.3f else stepX).coerceIn(-PITCH, PITCH)
            }
            Gesture.VERTICAL -> cy = (cy + stepY).coerceIn(H * 0.1f, H * 0.9f)
            Gesture.FREE -> {
                cx = (cx + stepX).coerceIn(W * 0.1f, W * 0.9f)
                cy = (cy + stepY).coerceIn(H * 0.1f, H * 0.9f)
            }
            else -> return
        }
        invalidate()
    }

    /** Tapping a card that peeks in brings it to the middle. */
    private fun onTap(x: Float) {
        val dir = when {
            x > width / 2f + W * fit / 2 -> 1
            x < width / 2f - W * fit / 2 -> -1
            else -> return
        }
        if (hasPage(dir)) slideTo(dir)
    }

    private fun finishSwipe(cancelled: Boolean) {
        val v = velocity?.run { computeCurrentVelocity(1000); xVelocity } ?: 0f
        val dir = if (slide < 0) 1 else -1
        val flung = abs(v) > flingSpeed
        // A flick back towards the start cancels the swipe.
        val wanted = if (flung) (v < 0) == (slide < 0) else abs(slide) > W * 0.25f
        slideTo(if (!cancelled && slide != 0f && wanted && hasPage(dir)) dir else 0)
    }

    /** Slides to the next (1) or previous (-1) look, or back to the current one (0). */
    fun slideTo(dir: Int) {
        settle?.end()
        settle = ValueAnimator.ofFloat(slide, -dir * PITCH).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener { slide = it.animatedValue as Float; invalidate() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    settle = null
                    slide = 0f
                    if (dir != 0) onSwiped(dir)
                    invalidate()
                }
            })
            start()
        }
    }

    private enum class Gesture { NONE, SWIPE, VERTICAL, FREE, IGNORE }

    private companion object {
        const val W = 1080f
        const val H = 1920f
        const val CELL = 60f

        /** From the middle of one card to the middle of the next. */
        const val PITCH = W + 40f
        const val DEFAULT_ZOOM = 0.9f
    }
}
