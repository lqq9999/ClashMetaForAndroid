package com.github.kr328.clash.design.component

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import com.github.kr328.clash.common.compat.getDrawableCompat
import com.github.kr328.clash.design.store.UiStore

class ProxyView(
    context: Context,
    config: ProxyViewConfig,
) : View(context) {

    init {
        background = context.getDrawableCompat(config.clickableBackground)
    }

    var state: ProxyViewState? = null

    // X of the last touch, used to tell a tap on the delay area (right
    // side of the card) apart from a tap that selects the proxy.
    var lastTouchX: Float = 0f

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN ||
            event.actionMasked == MotionEvent.ACTION_UP
        ) {
            lastTouchX = event.x
        }

        return super.onTouchEvent(event)
    }
    constructor(context: Context) : this(context, ProxyViewConfig(context, 2))
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val state = state ?: return super.onMeasure(widthMeasureSpec, heightMeasureSpec)

        val width = when (MeasureSpec.getMode(widthMeasureSpec)) {
            MeasureSpec.UNSPECIFIED ->
                resources.displayMetrics.widthPixels
            MeasureSpec.AT_MOST, MeasureSpec.EXACTLY ->
                MeasureSpec.getSize(widthMeasureSpec)
            else ->
                throw IllegalArgumentException("invalid measure spec")
        }

        state.paint.apply {
            reset()

            textSize = state.config.textSize

            getTextBounds("Stub!", 0, 1, state.rect)
        }

        val textHeight = state.rect.height()
        val exceptHeight = (state.config.layoutPadding * 2 +
                state.config.contentPadding * 2 +
                textHeight * 2 +
                state.config.textMargin).toInt()

        val height = when (MeasureSpec.getMode(heightMeasureSpec)) {
            MeasureSpec.UNSPECIFIED ->
                exceptHeight
            MeasureSpec.AT_MOST, MeasureSpec.EXACTLY ->
                exceptHeight.coerceAtMost(MeasureSpec.getSize(heightMeasureSpec))
            else ->
                throw IllegalArgumentException("invalid measure spec")
        }

        setMeasuredDimension(width, height)
    }

    override fun draw(canvas: Canvas) {
        val state = state ?: return super.draw(canvas)

        if (state.update(false))
            postInvalidate()

        val width = width.toFloat()
        val height = height.toFloat()

        val paint = state.paint

        paint.reset()

        paint.color = state.background
        paint.style = Paint.Style.FILL

        // draw background
        canvas.apply {
            if (state.config.proxyLine==1) {
                drawRect(0f, 0f, width, height, paint)
            } else {
                val path = state.path

                path.reset()

                path.addRoundRect(
                    state.config.layoutPadding,
                    state.config.layoutPadding,
                    width - state.config.layoutPadding,
                    height - state.config.layoutPadding,
                    state.config.cardRadius,
                    state.config.cardRadius,
                    Path.Direction.CW,
                )

                paint.setShadowLayer(
                    state.config.cardRadius,
                    state.config.cardOffset,
                    state.config.cardOffset,
                    state.config.shadow
                )

                drawPath(path, paint)

                clipPath(path)
            }
        }

        super.draw(canvas)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val state = state ?: return

        val paint = state.paint

        val width = width.toFloat()
        val height = height.toFloat()

        paint.textSize = state.config.textSize

        // measure delay text bounds
        val delayCount = paint.breakText(
            state.delayText,
            false,
            (width - state.config.layoutPadding * 2 - state.config.contentPadding * 2)
                .coerceAtLeast(0f),
            null
        )

        state.paint.getTextBounds(state.delayText, 0, delayCount, state.rect)

        val delayWidth = state.rect.width()

        // Real-speed label on the subtitle line, centered in the
        // gap between the protocol (subtitle) and the delay column
        // so its distance to both is equal.
        val speedText = state.speed.text
        val speedCount = paint.breakText(
            speedText,
            false,
            (width - state.config.layoutPadding * 2 - state.config.contentPadding * 2)
                .coerceAtLeast(0f),
            null
        )
        state.paint.getTextBounds(speedText, 0, speedCount, state.rect)
        val speedWidth = state.rect.width()

        // Pin marker for a proxy pinned in a url-test/fallback group,
        // drawn in the top-right corner above the delay text.
        val pinText = "📌"

        paint.textSize = state.config.textSize * 0.85f

        val pinWidth = if (state.pinned) paint.measureText(pinText) else 0f

        paint.textSize = state.config.textSize

        val innerWidth = (width -
                state.config.layoutPadding * 2 -
                state.config.contentPadding * 2).coerceAtLeast(0f)

        // Title line only shares space with pin/delay; the speed
        // label lives on the subtitle line and must not squeeze it.
        val mainTextWidth = (innerWidth -
                delayWidth -
                pinWidth -
                state.config.textMargin
                ).coerceAtLeast(0f)

        // Speed label has priority: shown complete, full size,
        // centered equidistant between subtitle and delay.
        // The subtitle (pin marker + protocol) yields: whatever
        // width is left after reserving speed + delay + gaps is
        // all it gets, and it truncates there.
        val minGap = state.config.textMargin * 0.5f
        val subtitleDisplay = state.subtitle
        val subtitleTextSize = state.config.textSize
        val speedTextSize = state.config.textSize
        val speedDrawWidth = speedWidth.toFloat()
        val subtitleTextWidth = (innerWidth - delayWidth -
                if (speedCount > 0) speedDrawWidth + minGap * 2
                else state.config.textMargin).coerceAtLeast(0f)

        // measure title text bounds
        val titleCount = paint.breakText(
            state.title,
            false,
            mainTextWidth,
            null,
        )

        // measure subtitle text bounds (truncates to leftover width)
        paint.textSize = subtitleTextSize
        val subtitleCount = paint.breakText(
            subtitleDisplay,
            false,
            subtitleTextWidth,
            null,
        )
        val subtitleDrawWidth = paint.measureText(subtitleDisplay, 0, subtitleCount)
        paint.textSize = state.config.textSize

        // text draw measure
        val textOffset = (paint.descent() + paint.ascent()) / 2

        paint.reset()

        paint.textSize = state.config.textSize
        paint.isAntiAlias = true
        paint.color = state.delayColor

        // draw delay
        canvas.apply {
            val x = width - state.config.layoutPadding - state.config.contentPadding - delayWidth
            val y = height / 2f - textOffset

            drawText(state.delayText, 0, delayCount, x, y, paint)
        }

        // draw real speed on the subtitle line, equidistant from
        // the protocol text on its left and the delay on its right
        if (speedCount > 0) {
            paint.color = state.speed.color
            paint.alpha = state.speed.alpha
            paint.textSize = speedTextSize

            val gapLeft = state.config.layoutPadding +
                    state.config.contentPadding + subtitleDrawWidth
            val gapRight = width - state.config.layoutPadding -
                    state.config.contentPadding - delayWidth
            // Center in the reserved gap: equal distance to the
            // subtitle on the left and the delay on the right.
            val x = gapLeft + (gapRight - gapLeft - speedDrawWidth) / 2f
            val y = state.config.layoutPadding +
                    (height - state.config.layoutPadding * 2) / 3f * 2 - textOffset

            canvas.drawText(speedText, 0, speedCount, x, y, paint)

            paint.alpha = 255
            paint.textSize = state.config.textSize
        }

        paint.color = state.controls

        // draw title
        canvas.apply {
            val x = state.config.layoutPadding + state.config.contentPadding
            val y = state.config.layoutPadding +
                    (height - state.config.layoutPadding * 2) / 3f - textOffset

            drawText(state.title, 0, titleCount, x, y, paint)
        }

        // draw subtitle (yields to speed, may truncate)
        paint.textSize = subtitleTextSize
        canvas.apply {
            val x = state.config.layoutPadding + state.config.contentPadding
            val y = state.config.layoutPadding +
                    (height - state.config.layoutPadding * 2) / 3f * 2 - textOffset

            drawText(subtitleDisplay, 0, subtitleCount, x, y, paint)
        }
        paint.textSize = state.config.textSize

        // draw pin marker in the top-right corner
        if (state.pinned) {
            paint.textSize = state.config.textSize * 0.85f

            val x = width - state.config.layoutPadding -
                    state.config.contentPadding - pinWidth
            val y = state.config.layoutPadding + paint.textSize

            canvas.drawText(pinText, x, y, paint)
        }
    }
}