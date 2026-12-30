/*
 * SPDX-FileCopyrightText: 2026 AlphaDroid
 * SPDX-License-Identifier: Apache-2.0
 */

package com.libremobileos.freeform.server.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.MotionEvent
import android.view.View
import com.android.internal.graphics.ColorUtils
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * What a freeform window shows besides its app: three dots to move it by, a line to close it or
 * make it full screen by, and arcs at the corners it is resized by. It covers the screen, with
 * the app in a layer below, and draws nothing where there is nothing to show.
 */
@SuppressLint("ViewConstructor")
class FreeformFrameView(
    context: Context,
    private val icon: Drawable?,
    private val touched: (MotionEvent) -> Boolean,
) : View(context) {
    lateinit var model: CardModel

    /** Opacity of the plain card with the app's icon that stands in for an app not drawn yet. */
    var veil = 0f
    var veilColor = Color.BLACK
    /** The app's last image, to stand in for it instead. */
    var veilImage: Bitmap? = null
        set(value) {
            field = value
            veilShader = value?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
        }
    private var veilShader: BitmapShader? = null
    private val veilMatrix = Matrix()
    private val picture = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    /** 0 on dark content, 1 on light. */
    var dotsOnLight = 0f
    var lineOnLight = 0f

    private val d = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = ARC_WIDTH * d
        color = ARC_COLOR
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent) = touched(event)

    override fun onDraw(canvas: Canvas) {
        val card = model.rect
        val corner = model.corner
        val alpha = model.alpha

        if (model.cornerHint > 0.01f) {
            val to = model.cornerBounds
            val radius = MINI_CORNER * d
            fill.color = faded(HINT_COLOR, 0.18f * model.cornerHint)
            canvas.drawRoundRect(to.left, to.top, to.right, to.bottom, radius, radius, fill)
            fill.color = faded(HINT_COLOR, 0.55f * model.cornerHint)
            fill.style = Paint.Style.STROKE
            fill.strokeWidth = 2 * d
            canvas.drawRoundRect(to.left + d, to.top + d, to.right - d, to.bottom - d,
                radius - d, radius - d, fill)
            fill.style = Paint.Style.FILL
        }

        val image = veilImage
        if (veil > 0.01f && image != null) {
            // As wide as the window, from its top edge down, like the app itself.
            val scale = card.width / image.width
            veilMatrix.setScale(scale, scale)
            veilMatrix.postTranslate(card.left, card.top)
            veilShader?.setLocalMatrix(veilMatrix)
            picture.shader = veilShader
            picture.alpha = (255 * veil * alpha).roundToInt()
            canvas.drawRoundRect(card.left, card.top, card.right, card.bottom, corner, corner, picture)
        } else if (veil > 0.01f) {
            fill.color = faded(veilColor, veil * alpha)
            canvas.drawRoundRect(card.left, card.top, card.right, card.bottom, corner, corner, fill)
            icon?.apply {
                val half = min(ICON_SIZE * d, min(card.width, card.height) * 0.4f) / 2f
                val y = card.top + card.height / 2f
                setBounds((card.centerX - half).roundToInt(), (y - half).roundToInt(),
                    (card.centerX + half).roundToInt(), (y + half).roundToInt())
                this.alpha = (255 * veil * alpha).roundToInt()
                draw(canvas)
            }
        }
        if (model.shade > 0f) {
            fill.color = faded(Color.BLACK, model.shade * alpha)
            canvas.drawRoundRect(card.left, card.top, card.right, card.bottom, corner, corner, fill)
        }

        val chrome = model.chrome * alpha
        if (chrome <= 0.01f) return
        fill.color = faded(ColorUtils.blendARGB(Color.WHITE, DARK_COLOR, dotsOnLight), 0.9f * chrome)
        val dotsY = card.top + DOTS_TOP * d + DOT_SIZE * d / 2f
        for (i in -1..1) {
            canvas.drawCircle(card.centerX + i * (DOT_SIZE + DOT_GAP) * d, dotsY, DOT_SIZE * d / 2f, fill)
        }
        fill.color = faded(ColorUtils.blendARGB(Color.WHITE, DARK_COLOR, lineOnLight), 0.9f * chrome)
        val half = min(LINE_WIDTH * d, card.width * 0.4f) / 2f
        val lineBottom = card.bottom - LINE_BOTTOM * d
        canvas.drawRoundRect(card.centerX - half, lineBottom - LINE_HEIGHT * d, card.centerX + half,
            lineBottom, LINE_HEIGHT * d, LINE_HEIGHT * d, fill)

        stroke.alpha = (Color.alpha(ARC_COLOR) * chrome).roundToInt()
        val out = ARC_OUTSIDE * d
        val size = ARC_SIZE * d
        canvas.drawArc(card.left - out, card.bottom + out - size, card.left - out + size,
            card.bottom + out, 112f, 46f, false, stroke)
        canvas.drawArc(card.right + out - size, card.bottom + out - size, card.right + out,
            card.bottom + out, 22f, 46f, false, stroke)
    }

    private fun faded(color: Int, alpha: Float) =
        ColorUtils.setAlphaComponent(color, (255 * alpha.coerceIn(0f, 1f)).roundToInt())

    companion object {
        const val DOTS_TOP = 11f
        const val DOT_SIZE = 5f
        private const val DOT_GAP = 4f
        const val LINE_WIDTH = 104f
        const val LINE_HEIGHT = 4.5f
        const val LINE_BOTTOM = 8f
        private const val ARC_WIDTH = 3.5f
        private const val ARC_OUTSIDE = 6f
        /** Follows the window's own corner, [ARC_OUTSIDE] further out. */
        private const val ARC_SIZE = 2 * (WINDOW_CORNER + ARC_OUTSIDE)
        private const val ICON_SIZE = 60f
        private const val HINT_COLOR = 0xFF3C78FF.toInt()
        private const val DARK_COLOR = 0xFF1A1D24.toInt()
        /** Grey enough to show on light and on dark wallpapers. */
        private const val ARC_COLOR = 0xB3868C99.toInt()
    }
}
