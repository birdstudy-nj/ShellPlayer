package com.mytv.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class SubtitleOverlayView(context: Context) : View(context) {

    private var activeCues: List<SubtitleCue> = emptyList()
    private var trackIsBilingual: Boolean = false
    private var settings: SubtitleSettings = SubtitleSettings()

    private var cnNormalTypeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    private var cnBoldTypeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    private var enNormalTypeface = cnNormalTypeface
    private var enBoldTypeface = cnBoldTypeface

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = cnBoldTypeface
        textAlign = Paint.Align.LEFT
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = cnBoldTypeface
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        textAlign = Paint.Align.LEFT
    }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val symbolPath = Path()
    private val tmpRect = RectF()

    init {
        refreshCustomFonts()
    }

    private data class PendingLine(
        val line: SubtitleLine,
        val preserveAss: Boolean,
        val langStyle: SubtitleLangStyle,
        val isEnglishLine: Boolean
    )

    private data class MeasuredRow(
        val spans: List<SubtitleSpan>,
        val totalWidth: Float,
        val maxFontPx: Float,
        val lineHeight: Float,
        val preserveAss: Boolean,
        val langStyle: SubtitleLangStyle,
        val isEnglishLine: Boolean
    )

    fun refreshCustomFonts() {
        val cnPair = SubtitleFontManager.resolveTypefaces(context, isEnglish = false)
        cnNormalTypeface = cnPair.first
        cnBoldTypeface = cnPair.second
        val enPair = SubtitleFontManager.resolveTypefaces(context, isEnglish = true)
        enNormalTypeface = enPair.first
        enBoldTypeface = enPair.second
        invalidate()
    }

    fun updateSettings(newSettings: SubtitleSettings) {
        settings = newSettings
        invalidate()
    }

    fun updateCues(cues: List<SubtitleCue>, isBilingualTrack: Boolean = false) {
        if (activeCues == cues && trackIsBilingual == isBilingualTrack) return
        activeCues = cues
        trackIsBilingual = isBilingualTrack
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (activeCues.isEmpty() || width <= 0 || height <= 0) return

        // 同时兼容单条双行与两条同时间戳重叠（分别装英文和中文）的双语 ASS
        val hasBothAcrossActive = run {
            var hasCn = false
            var hasEn = false
            for (cue in activeCues) {
                for (l in cue.lines) {
                    if (l.role == SubtitleLineRole.CN) hasCn = true
                    else if (l.role == SubtitleLineRole.EN) hasEn = true
                }
                if (hasCn && hasEn) break
            }
            hasCn && hasEn
        }
        val effectiveBilingual = trackIsBilingual || hasBothAcrossActive

        val maxLineWidth = width * 0.88f
        val bottomCues = activeCues.filter { !it.alignTop }
        val topCues = activeCues.filter { it.alignTop }

        if (bottomCues.isNotEmpty()) {
            val isAssBlock = bottomCues.any { it.isAss }
            val biMode = if (isAssBlock) settings.assBilingualMode else settings.srtBilingualMode
            val marginPct = if (isAssBlock) settings.assBottomMarginPercent else settings.srtBottomMarginPercent
            val rows = buildMeasuredRows(bottomCues, maxLineWidth, effectiveBilingual, biMode, applyBilingualFilter = true)
            if (rows.isNotEmpty()) {
                val marginPx = height * (marginPct / 100f)
                val totalHeight = rows.sumOf { it.lineHeight.toDouble() }.toFloat()
                val startY = (height - marginPx - totalHeight).coerceAtLeast(height * 0.05f)
                drawRows(canvas, rows, startY)
            }
        }

        if (topCues.isNotEmpty()) {
            val isAssBlock = topCues.any { it.isAss }
            val biMode = if (isAssBlock) settings.assBilingualMode else settings.srtBilingualMode
            val rows = buildMeasuredRows(topCues, maxLineWidth, effectiveBilingual, biMode, applyBilingualFilter = false)
            if (rows.isNotEmpty()) {
                drawRows(canvas, rows, height * 0.06f)
            }
        }
    }

    private fun shouldPreserveAss(cue: SubtitleCue): Boolean {
        if (!cue.isAss) return false
        return when (settings.assOverrideMode) {
            AssOverrideMode.PRESERVE_ALL -> true
            AssOverrideMode.OVERRIDE_BOTTOM -> cue.alignTop
            AssOverrideMode.OVERRIDE_ALL -> false
        }
    }

    private fun buildMeasuredRows(
        cues: List<SubtitleCue>,
        maxWidth: Float,
        effectiveBilingual: Boolean,
        bilingualMode: BilingualDisplayMode,
        applyBilingualFilter: Boolean
    ): List<MeasuredRow> {
        val pending = mutableListOf<PendingLine>()
        val primaryStyle = settings.cnStyle
        val secondaryStyle = settings.enStyle.resolveWithPrimary(primaryStyle)

        for (cue in cues) {
            val preserveAss = shouldPreserveAss(cue)
            val linesToRender = if (applyBilingualFilter && effectiveBilingual) {
                when (bilingualMode) {
                    BilingualDisplayMode.BOTH -> cue.lines
                    BilingualDisplayMode.CN_ONLY -> cue.lines.filter { it.role != SubtitleLineRole.EN }
                    BilingualDisplayMode.EN_ONLY -> cue.lines.filter { it.role != SubtitleLineRole.CN }
                }
            } else {
                cue.lines
            }

            for (line in linesToRender) {
                val isEn = effectiveBilingual && line.role == SubtitleLineRole.EN
                val langStyle = if (isEn) secondaryStyle else primaryStyle
                pending.add(PendingLine(line, preserveAss, langStyle, isEn))
            }
        }

        // SRT 样式渲染下（含 SRT 字幕，以及 ASS 切为底部/全部 SRT 样式时），
        // 统一将底部双语规范为「主字幕(中文)在上、次字幕(英文)在下」
        val ordered = if (applyBilingualFilter && effectiveBilingual && pending.size > 1 && pending.none { it.preserveAss }) {
            pending.filter { !it.isEnglishLine } + pending.filter { it.isEnglishLine }
        } else {
            pending
        }

        val result = mutableListOf<MeasuredRow>()
        for (item in ordered) {
            wrapLine(item.line, item.preserveAss, item.langStyle, item.isEnglishLine, maxWidth, result)
        }
        return result
    }

    private fun wrapLine(
        line: SubtitleLine,
        preserveAss: Boolean,
        langStyle: SubtitleLangStyle,
        isEnglishLine: Boolean,
        maxWidth: Float,
        out: MutableList<MeasuredRow>
    ) {
        var curSpans = mutableListOf<SubtitleSpan>()
        var curWidth = 0f

        fun flushRow() {
            if (curSpans.isEmpty()) return
            var maxPx = 0f
            for (sp in curSpans) {
                val px = resolveFontPx(preserveAss, langStyle, sp)
                if (px > maxPx) maxPx = px
            }
            if (maxPx <= 0f) maxPx = resolveBasePx(preserveAss, langStyle)
            out.add(MeasuredRow(curSpans, curWidth, maxPx, maxPx * 1.28f, preserveAss, langStyle, isEnglishLine))
            curSpans = mutableListOf()
            curWidth = 0f
        }

        for (span in line.spans) {
            val px = resolveFontPx(preserveAss, langStyle, span)
            configureMeasurePaint(px, langStyle.weightIndex, isEnglishLine)
            val fullW = measureRichText(span.text, px)
            if (curWidth + fullW <= maxWidth) {
                curSpans.add(span)
                curWidth += fullW
                continue
            }

            val text = span.text
            var start = 0
            while (start < text.length) {
                val avail = (maxWidth - curWidth).coerceAtLeast(px)
                var count = breakRichText(text, start, avail, px)
                if (count <= 0) count = 1
                if (start + count < text.length && text[start + count - 1].isLetterOrDigit()) {
                    val lastSpace = text.lastIndexOf(' ', start + count - 1)
                    if (lastSpace > start) {
                        count = lastSpace - start + 1
                    }
                }
                val seg = text.substring(start, start + count)
                val segW = measureRichText(seg, px)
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

        // 仅对 SRT 样式或已切为 SRT 样式的 ASS 行应用文字背景框，保留 ASS 原样式时不额外加黑框
        if (settings.bgMode > 0 && rows.any { !it.preserveAss }) {
            val maxRowW = rows.maxOf { it.totalWidth }
            val totalH = rows.sumOf { it.lineHeight.toDouble() }.toFloat()
            val left = (width - maxRowW) / 2f - padH
            val right = (width + maxRowW) / 2f + padH
            tmpRect.set(left, startY - padV, right, startY + totalH + padV)
            bgPaint.color = if (settings.bgMode == 1) Color.argb(135, 0, 0, 0) else Color.argb(215, 0, 0, 0)
            val radius = height * 0.012f
            canvas.drawRoundRect(tmpRect, radius, radius, bgPaint)
        }

        var yCursor = startY
        for (row in rows) {
            var xCursor = (width - row.totalWidth) / 2f
            val baseline = yCursor + row.maxFontPx * 1.02f
            val ls = row.langStyle
            val strokeFactor = when (ls.strokeMode) {
                1 -> 0.10f
                2 -> 0.18f
                else -> 0f
            }

            for (span in row.spans) {
                val px = resolveFontPx(row.preserveAss, ls, span)
                val textColor = resolveTextColor(row.preserveAss, ls, span)
                val borderColor = resolveBorderColor(row.preserveAss, ls, span)
                val tf = resolveTypeface(ls.weightIndex, row.isEnglishLine)
                val extraWeightPx = resolveExtraWeightPx(px, ls.weightIndex)

                fillPaint.typeface = tf
                fillPaint.textSize = px
                fillPaint.color = textColor
                if (extraWeightPx > 0f) {
                    fillPaint.style = Paint.Style.FILL_AND_STROKE
                    fillPaint.strokeWidth = extraWeightPx
                } else {
                    fillPaint.style = Paint.Style.FILL
                    fillPaint.strokeWidth = 0f
                }

                val hasBorder = strokeFactor > 0f
                if (hasBorder) {
                    strokePaint.typeface = tf
                    strokePaint.textSize = px
                    strokePaint.color = borderColor
                    strokePaint.strokeWidth = (px * strokeFactor).coerceAtLeast(2f) + extraWeightPx
                }

                xCursor += drawRichText(canvas, span.text, xCursor, baseline, px, hasBorder)
            }
            yCursor += row.lineHeight
        }
    }

    private fun resolveBasePx(preserveAss: Boolean, langStyle: SubtitleLangStyle): Float {
        val pct = if (preserveAss) settings.assScalePercent else langStyle.scalePercent
        return height * 0.046f * (pct / 100f)
    }

    private fun resolveFontPx(preserveAss: Boolean, langStyle: SubtitleLangStyle, span: SubtitleSpan): Float {
        val base = resolveBasePx(preserveAss, langStyle)
        return if (preserveAss) (base * span.relativeScale).coerceAtLeast(12f) else base
    }

    private fun resolveTextColor(preserveAss: Boolean, langStyle: SubtitleLangStyle, span: SubtitleSpan): Int {
        return if (preserveAss && span.colorOverride != null) {
            span.colorOverride
        } else {
            langStyle.effectiveTextColor()
        }
    }

    private fun resolveBorderColor(preserveAss: Boolean, langStyle: SubtitleLangStyle, span: SubtitleSpan): Int {
        return if (preserveAss && span.colorOverride != null) {
            SubtitleLangStyle.deriveDeepBorderForColor(span.colorOverride, langStyle.borderAlphaIndex)
        } else {
            langStyle.effectiveBorderColor()
        }
    }

    private fun resolveTypeface(weightIndex: Int, isEnglishLine: Boolean): Typeface {
        return if (isEnglishLine) {
            if (weightIndex >= 2) enBoldTypeface else enNormalTypeface
        } else {
            if (weightIndex >= 2) cnBoldTypeface else cnNormalTypeface
        }
    }

    private fun resolveExtraWeightPx(px: Float, weightIndex: Int): Float {
        return when (weightIndex) {
            1 -> (px * 0.026f).coerceAtLeast(0.8f) // 微粗
            3 -> (px * 0.036f).coerceAtLeast(1.2f) // 特粗
            else -> 0f
        }
    }

    private fun configureMeasurePaint(px: Float, weightIndex: Int, isEnglishLine: Boolean) {
        fillPaint.typeface = resolveTypeface(weightIndex, isEnglishLine)
        fillPaint.textSize = px
        val extra = resolveExtraWeightPx(px, weightIndex)
        if (extra > 0f) {
            fillPaint.style = Paint.Style.FILL_AND_STROKE
            fillPaint.strokeWidth = extra
        } else {
            fillPaint.style = Paint.Style.FILL
            fillPaint.strokeWidth = 0f
        }
    }

    // ==================== 矢量符号兜底（解决小米电视等缺字方框） ====================

    private fun isCustomSymbol(ch: Char): Boolean {
        return when (ch) {
            '♪', '♫', '★', '☆', '•', '●', '○', '→', '←', '♥', '❤' -> true
            else -> false
        }
    }

    private fun symbolWidth(ch: Char, px: Float): Float {
        return when (ch) {
            '♪' -> px * 0.72f
            '♫' -> px * 0.96f
            '•' -> px * 0.52f
            '●', '○' -> px * 0.74f
            '★', '☆', '→', '←', '♥', '❤' -> px * 0.86f
            else -> px * 0.80f
        }
    }

    private fun measureRichText(text: String, px: Float): Float {
        var total = 0f
        var runStart = 0
        val len = text.length
        for (i in 0 until len) {
            val ch = text[i]
            if (isCustomSymbol(ch)) {
                if (i > runStart) total += fillPaint.measureText(text, runStart, i)
                total += symbolWidth(ch, px)
                runStart = i + 1
            }
        }
        if (runStart < len) {
            total += fillPaint.measureText(text, runStart, len)
        }
        return total
    }

    private fun breakRichText(text: String, start: Int, maxWidth: Float, px: Float): Int {
        var used = 0f
        var idx = start
        val len = text.length
        while (idx < len) {
            val ch = text[idx]
            if (isCustomSymbol(ch)) {
                val sw = symbolWidth(ch, px)
                if (used + sw > maxWidth && idx > start) return idx - start
                used += sw
                idx++
            } else {
                var runEnd = idx + 1
                while (runEnd < len && !isCustomSymbol(text[runEnd])) runEnd++
                val remain = (maxWidth - used).coerceAtLeast(0f)
                val fit = fillPaint.breakText(text, idx, runEnd, true, remain, null)
                if (fit <= 0) {
                    return if (idx > start) idx - start else 1
                }
                used += fillPaint.measureText(text, idx, idx + fit)
                idx += fit
                if (idx < runEnd) {
                    return idx - start
                }
            }
        }
        return len - start
    }

    private fun drawRichText(
        canvas: Canvas,
        text: String,
        startX: Float,
        baseline: Float,
        px: Float,
        hasBorder: Boolean
    ): Float {
        var x = startX
        var runStart = 0
        val len = text.length
        for (i in 0 until len) {
            val ch = text[i]
            if (isCustomSymbol(ch)) {
                if (i > runStart) {
                    if (hasBorder) canvas.drawText(text, runStart, i, x, baseline, strokePaint)
                    canvas.drawText(text, runStart, i, x, baseline, fillPaint)
                    x += fillPaint.measureText(text, runStart, i)
                }
                x += drawCustomSymbol(canvas, ch, x, baseline, px, hasBorder)
                runStart = i + 1
            }
        }
        if (runStart < len) {
            if (hasBorder) canvas.drawText(text, runStart, len, x, baseline, strokePaint)
            canvas.drawText(text, runStart, len, x, baseline, fillPaint)
            x += fillPaint.measureText(text, runStart, len)
        }
        return x - startX
    }

    private fun drawCustomSymbol(
        canvas: Canvas,
        ch: Char,
        x: Float,
        baseline: Float,
        px: Float,
        hasBorder: Boolean
    ): Float {
        val w = symbolWidth(ch, px)
        val cy = baseline - px * 0.35f
        val lineW = (px * 0.085f).coerceAtLeast(1.8f)

        when (ch) {
            '♪' -> {
                val headCx = x + px * 0.25f
                val headCy = baseline - px * 0.14f
                val rx = px * 0.15f
                val ry = px * 0.105f
                val stemX = headCx + rx * 0.85f
                val topY = baseline - px * 0.76f

                symbolPath.reset()
                symbolPath.moveTo(stemX, headCy)
                symbolPath.lineTo(stemX, topY)
                symbolPath.cubicTo(
                    stemX + px * 0.22f, topY + px * 0.06f,
                    stemX + px * 0.28f, topY + px * 0.24f,
                    stemX + px * 0.12f, topY + px * 0.38f
                )

                if (hasBorder) {
                    drawTiltedOval(canvas, headCx, headCy, rx, ry, strokePaint)
                    val savedW = strokePaint.strokeWidth
                    strokePaint.strokeWidth = savedW + lineW
                    canvas.drawPath(symbolPath, strokePaint)
                    strokePaint.strokeWidth = savedW
                }
                drawTiltedOval(canvas, headCx, headCy, rx, ry, fillPaint)
                val savedStyle = fillPaint.style
                val savedFw = fillPaint.strokeWidth
                fillPaint.style = Paint.Style.STROKE
                fillPaint.strokeWidth = lineW
                canvas.drawPath(symbolPath, fillPaint)
                fillPaint.style = savedStyle
                fillPaint.strokeWidth = savedFw
            }

            '♫' -> {
                val rx = px * 0.135f
                val ry = px * 0.095f
                val c1x = x + px * 0.21f
                val c1y = baseline - px * 0.12f
                val c2x = x + px * 0.67f
                val c2y = baseline - px * 0.19f
                val s1x = c1x + rx * 0.85f
                val s2x = c2x + rx * 0.85f
                val t1y = baseline - px * 0.68f
                val t2y = baseline - px * 0.76f
                val beamH = (px * 0.10f).coerceAtLeast(2.2f)

                symbolPath.reset()
                symbolPath.moveTo(s1x, t1y)
                symbolPath.lineTo(s2x, t2y)
                symbolPath.lineTo(s2x, t2y + beamH)
                symbolPath.lineTo(s1x, t1y + beamH)
                symbolPath.close()

                if (hasBorder) {
                    drawTiltedOval(canvas, c1x, c1y, rx, ry, strokePaint)
                    drawTiltedOval(canvas, c2x, c2y, rx, ry, strokePaint)
                    val savedW = strokePaint.strokeWidth
                    strokePaint.strokeWidth = savedW + lineW
                    canvas.drawLine(s1x, c1y, s1x, t1y, strokePaint)
                    canvas.drawLine(s2x, c2y, s2x, t2y, strokePaint)
                    strokePaint.strokeWidth = savedW
                    canvas.drawPath(symbolPath, strokePaint)
                }
                drawTiltedOval(canvas, c1x, c1y, rx, ry, fillPaint)
                drawTiltedOval(canvas, c2x, c2y, rx, ry, fillPaint)
                val savedStyle = fillPaint.style
                val savedFw = fillPaint.strokeWidth
                fillPaint.style = Paint.Style.STROKE
                fillPaint.strokeWidth = lineW
                canvas.drawLine(s1x, c1y, s1x, t1y, fillPaint)
                canvas.drawLine(s2x, c2y, s2x, t2y, fillPaint)
                fillPaint.style = Paint.Style.FILL
                canvas.drawPath(symbolPath, fillPaint)
                fillPaint.style = savedStyle
                fillPaint.strokeWidth = savedFw
            }

            '★', '☆' -> {
                val cx = x + w * 0.5f
                val outerR = px * 0.34f
                val innerR = px * 0.145f
                symbolPath.reset()
                for (k in 0 until 10) {
                    val angle = -PI / 2.0 + k * PI / 5.0
                    val r = if (k % 2 == 0) outerR else innerR
                    val pxPt = cx + (r * cos(angle)).toFloat()
                    val pyPt = cy + (r * sin(angle)).toFloat()
                    if (k == 0) symbolPath.moveTo(pxPt, pyPt) else symbolPath.lineTo(pxPt, pyPt)
                }
                symbolPath.close()

                if (ch == '★') {
                    if (hasBorder) canvas.drawPath(symbolPath, strokePaint)
                    canvas.drawPath(symbolPath, fillPaint)
                } else {
                    if (hasBorder) {
                        val savedW = strokePaint.strokeWidth
                        strokePaint.strokeWidth = savedW + lineW
                        canvas.drawPath(symbolPath, strokePaint)
                        strokePaint.strokeWidth = savedW
                    }
                    val savedStyle = fillPaint.style
                    val savedFw = fillPaint.strokeWidth
                    fillPaint.style = Paint.Style.STROKE
                    fillPaint.strokeWidth = lineW
                    canvas.drawPath(symbolPath, fillPaint)
                    fillPaint.style = savedStyle
                    fillPaint.strokeWidth = savedFw
                }
            }

            '•', '●', '○' -> {
                val cx = x + w * 0.5f
                val r = if (ch == '•') px * 0.115f else px * 0.24f
                if (ch == '○') {
                    if (hasBorder) {
                        val savedW = strokePaint.strokeWidth
                        strokePaint.strokeWidth = savedW + lineW
                        canvas.drawCircle(cx, cy, r, strokePaint)
                        strokePaint.strokeWidth = savedW
                    }
                    val savedStyle = fillPaint.style
                    val savedFw = fillPaint.strokeWidth
                    fillPaint.style = Paint.Style.STROKE
                    fillPaint.strokeWidth = lineW
                    canvas.drawCircle(cx, cy, r, fillPaint)
                    fillPaint.style = savedStyle
                    fillPaint.strokeWidth = savedFw
                } else {
                    if (hasBorder) canvas.drawCircle(cx, cy, r, strokePaint)
                    canvas.drawCircle(cx, cy, r, fillPaint)
                }
            }

            '→', '←' -> {
                val leftX = x + px * 0.10f
                val rightX = x + w - px * 0.10f
                val head = px * 0.20f
                symbolPath.reset()
                if (ch == '→') {
                    symbolPath.moveTo(leftX, cy)
                    symbolPath.lineTo(rightX - px * 0.04f, cy)
                    symbolPath.moveTo(rightX - head, cy - head * 0.78f)
                    symbolPath.lineTo(rightX, cy)
                    symbolPath.lineTo(rightX - head, cy + head * 0.78f)
                } else {
                    symbolPath.moveTo(rightX, cy)
                    symbolPath.lineTo(leftX + px * 0.04f, cy)
                    symbolPath.moveTo(leftX + head, cy - head * 0.78f)
                    symbolPath.lineTo(leftX, cy)
                    symbolPath.lineTo(leftX + head, cy + head * 0.78f)
                }
                if (hasBorder) {
                    val savedW = strokePaint.strokeWidth
                    strokePaint.strokeWidth = savedW + lineW
                    canvas.drawPath(symbolPath, strokePaint)
                    strokePaint.strokeWidth = savedW
                }
                val savedStyle = fillPaint.style
                val savedFw = fillPaint.strokeWidth
                fillPaint.style = Paint.Style.STROKE
                fillPaint.strokeWidth = lineW
                canvas.drawPath(symbolPath, fillPaint)
                fillPaint.style = savedStyle
                fillPaint.strokeWidth = savedFw
            }

            '♥', '❤' -> {
                val cx = x + w * 0.5f
                val s = px * 0.34f
                val topY = cy - s * 0.32f
                val botY = cy + s * 0.92f
                symbolPath.reset()
                symbolPath.moveTo(cx, botY)
                symbolPath.cubicTo(cx - s * 1.15f, cy + s * 0.25f, cx - s * 1.05f, topY - s * 0.55f, cx, topY + s * 0.12f)
                symbolPath.cubicTo(cx + s * 1.05f, topY - s * 0.55f, cx + s * 1.15f, cy + s * 0.25f, cx, botY)
                symbolPath.close()
                if (hasBorder) canvas.drawPath(symbolPath, strokePaint)
                canvas.drawPath(symbolPath, fillPaint)
            }
        }
        return w
    }

    private fun drawTiltedOval(canvas: Canvas, cx: Float, cy: Float, rx: Float, ry: Float, paint: Paint) {
        canvas.save()
        canvas.rotate(-20f, cx, cy)
        tmpRect.set(cx - rx, cy - ry, cx + rx, cy + ry)
        canvas.drawOval(tmpRect, paint)
        canvas.restore()
    }
}
