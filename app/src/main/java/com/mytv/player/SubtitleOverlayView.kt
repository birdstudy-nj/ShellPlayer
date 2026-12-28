package com.mytv.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View

class SubtitleOverlayView(context: Context) : View(context) {

    private var activeCues: List<SubtitleCue> = emptyList()
    private var settings: SubtitleSettings = SubtitleSettings()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.LEFT
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        color = Color.BLACK
        textAlign = Paint.Align.LEFT
    }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private data class MeasuredRow(
        val spans: List<SubtitleSpan>,
        val totalWidth: Float,
        val maxFontPx: Float,
        val lineHeight: Float,
        val isAssCue: Boolean
    )

    fun updateSettings(newSettings: SubtitleSettings) {
        settings = newSettings
        invalidate()
    }

    fun updateCues(cues: List<SubtitleCue>) {
        if (activeCues == cues) return
        activeCues = cues
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (activeCues.isEmpty() || width <= 0 || height <= 0) return

        val maxLineWidth = width * 0.88f
        val bottomCues = activeCues.filter { !it.alignTop }
        val topCues = activeCues.filter { it.alignTop }

        if (bottomCues.isNotEmpty()) {
            val rows = buildMeasuredRows(bottomCues, maxLineWidth)
            val marginPx = height * (settings.bottomMarginPercent / 100f)
            val totalHeight = rows.sumOf { it.lineHeight.toDouble() }.toFloat()
            val startY = (height - marginPx - totalHeight).coerceAtLeast(height * 0.05f)
            drawRows(canvas, rows, startY)
        }

        if (topCues.isNotEmpty()) {
            val rows = buildMeasuredRows(topCues, maxLineWidth)
            drawRows(canvas, rows, height * 0.06f)
        }
    }

    private fun buildMeasuredRows(
        cues: List<SubtitleCue>,
        maxWidth: Float
    ): List<MeasuredRow> {
        val result = mutableListOf<MeasuredRow>()
        for (cue in cues) {
            val cueBasePx = resolveCueBasePx(cue.isAss)
            for (line in cue.lines) {
                wrapLine(line, cueBasePx, cue.isAss, maxWidth, result)
            }
        }
        return result
    }

    private fun wrapLine(
        line: SubtitleLine,
        cueBasePx: Float,
        isAssCue: Boolean,
        maxWidth: Float,
        out: MutableList<MeasuredRow>
    ) {
        var curSpans = mutableListOf<SubtitleSpan>()
        var curWidth = 0f

        fun flushRow() {
            if (curSpans.isEmpty()) return
            var maxPx = 0f
            for (sp in curSpans) {
                val px = resolveFontPx(cueBasePx, isAssCue, sp)
                if (px > maxPx) maxPx = px
            }
            if (maxPx <= 0f) maxPx = cueBasePx
            out.add(MeasuredRow(curSpans, curWidth, maxPx, maxPx * 1.28f, isAssCue))
            curSpans = mutableListOf()
            curWidth = 0f
        }

        for (span in line.spans) {
            val px = resolveFontPx(cueBasePx, isAssCue, span)
            fillPaint.textSize = px
            val fullW = fillPaint.measureText(span.text)
            if (curWidth + fullW <= maxWidth) {
                curSpans.add(span)
                curWidth += fullW
                continue
            }

            // 逐字符换行（兼顾中文与英文长句）
            val text = span.text
            var start = 0
            while (start < text.length) {
                val avail = (maxWidth - curWidth).coerceAtLeast(px)
                var count = fillPaint.breakText(text, start, text.length, true, avail, null)
                if (count <= 0) count = 1
                if (start + count < text.length && text[start + count - 1].isLetterOrDigit()) {
                    val lastSpace = text.lastIndexOf(' ', start + count - 1)
                    if (lastSpace > start) {
                        count = lastSpace - start + 1
                    }
                }
                val seg = text.substring(start, start + count)
                val segW = fillPaint.measureText(seg)
                curSpans.add(span.copy(text = seg))
                curWidth += segW
                start += count
                if (start < text.length) {
                    flushRow()
                }
            }
        }
        flushRow()
    }

    private fun drawRows(canvas: Canvas, rows: List<MeasuredRow>, startY: Float) {
        if (rows.isEmpty()) return
        val padH = height * 0.018f
        val padV = height * 0.010f

        if (settings.bgMode > 0) {
            val maxRowW = rows.maxOf { it.totalWidth }
            val totalH = rows.sumOf { it.lineHeight.toDouble() }.toFloat()
            val left = (width - maxRowW) / 2f - padH
            val right = (width + maxRowW) / 2f + padH
            val rect = RectF(left, startY - padV, right, startY + totalH + padV)
            bgPaint.color = if (settings.bgMode == 1) Color.argb(135, 0, 0, 0) else Color.argb(215, 0, 0, 0)
            val radius = height * 0.012f
            canvas.drawRoundRect(rect, radius, radius, bgPaint)
        }

        val strokeFactor = when (settings.strokeMode) {
            1 -> 0.10f
            2 -> 0.18f
            else -> 0f
        }

        var yCursor = startY
        for (row in rows) {
            var xCursor = (width - row.totalWidth) / 2f
            val baseline = yCursor + row.maxFontPx * 1.02f
            val cueBasePx = resolveCueBasePx(row.isAssCue)

            for (span in row.spans) {
                val px = resolveFontPx(cueBasePx, row.isAssCue, span)
                fillPaint.textSize = px
                fillPaint.color = resolveColor(row.isAssCue, span)

                if (strokeFactor > 0f) {
                    strokePaint.textSize = px
                    strokePaint.strokeWidth = (px * strokeFactor).coerceAtLeast(2f)
                    canvas.drawText(span.text, xCursor, baseline, strokePaint)
                }
                canvas.drawText(span.text, xCursor, baseline, fillPaint)
                xCursor += fillPaint.measureText(span.text)
            }
            yCursor += row.lineHeight
        }
    }

    private fun resolveCueBasePx(isAssCue: Boolean): Float {
        val pct = if (isAssCue && settings.preserveAssStyle) {
            settings.assScalePercent
        } else {
            settings.scalePercent
        }
        return height * 0.046f * (pct / 100f)
    }

    private fun resolveFontPx(cueBasePx: Float, isAssCue: Boolean, span: SubtitleSpan): Float {
        return if (isAssCue && settings.preserveAssStyle) {
            (cueBasePx * span.relativeScale).coerceAtLeast(12f)
        } else {
            cueBasePx
        }
    }

    private fun resolveColor(isAssCue: Boolean, span: SubtitleSpan): Int {
        return if (isAssCue && settings.preserveAssStyle && span.colorOverride != null) {
            span.colorOverride
        } else {
            settings.colorValue()
        }
    }
}
