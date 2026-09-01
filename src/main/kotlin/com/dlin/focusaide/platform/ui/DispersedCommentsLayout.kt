package com.dlin.focusaide.platform.ui

import com.dlin.focusaide.domain.PublicationContent
import com.dlin.focusaide.domain.ReadingLocator
import com.dlin.focusaide.domain.precedes
import com.dlin.focusaide.platform.FocusAideBundle
import com.dlin.focusaide.platform.settings.DispersedCommentDistribution
import com.intellij.lang.LanguageCommenters
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.psi.PsiDocumentManager
import com.intellij.util.ui.JBUI
import java.awt.Color
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.geom.Rectangle2D
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

internal data class DispersedLayoutPlan(
    val rows: List<DispersedPlannedRow>,
    val anchors: List<DispersedEditorAnchor>,
    val endExclusive: ReadingLocator,
    val previousPageStart: ReadingLocator?,
)

internal object DispersedCommentsLayoutPlanner {
    fun initialPlan(
        editor: Editor,
        densityPercent: Int,
        distribution: DispersedCommentDistribution,
        fileIdentity: String,
        content: List<PublicationContent>,
        start: ReadingLocator,
    ): DispersedLayoutPlan {
        val candidates = eligibleAnchors(editor)
        val rowBudget = floor(editor.document.lineCount * densityPercent.coerceIn(10, 100) / 100.0)
            .toInt()
            .coerceAtMost(MAXIMUM_ROWS)
            .coerceAtMost(candidates.size)
        if (rowBudget <= 0) return DispersedLayoutPlan(emptyList(), emptyList(), start, null)
        val anchors = selectStableAnchorRuns(
            candidates = candidates,
            rowBudget = rowBudget,
            distribution = distribution,
            seed = stableSeed(fileIdentity, editor.document.lineCount, densityPercent),
        )
        val plan = planRows(editor, anchors, content, start)
        return plan.copy(previousPageStart = reconstructPreviousPageStart(editor, anchors, content, start))
    }

    fun reflow(
        editor: Editor,
        anchors: List<DispersedEditorAnchor>,
        content: List<PublicationContent>,
        start: ReadingLocator,
    ): DispersedLayoutPlan {
        val refreshed = refreshAnchors(editor, anchors)
        val plan = planRows(editor, refreshed, content, start)
        return plan.copy(previousPageStart = reconstructPreviousPageStart(editor, refreshed, content, start))
    }
}

internal data class DispersedCommentSyntax(val prefix: String, val suffix: String)

internal data class DispersedEditorAnchor(
    val line: Int,
    val offset: Int,
    val indentPixels: Int,
    val availableWidth: Int,
    val syntax: DispersedCommentSyntax,
    val runIndex: Int = 0,
)

internal data class DispersedPlannedRow(
    val anchor: DispersedEditorAnchor,
    val content: DispersedRowContent,
)

internal sealed interface DispersedRowContent {
    val endExclusive: ReadingLocator

    data class Text(
        val text: String,
        override val endExclusive: ReadingLocator,
    ) : DispersedRowContent

    data class Image(
        val image: PublicationContent.Image,
        val label: String,
        override val endExclusive: ReadingLocator,
    ) : DispersedRowContent
}

private fun eligibleAnchors(editor: Editor): List<DispersedEditorAnchor> {
    val document = editor.document
    val project = editor.project ?: return emptyList()
    return ReadAction.computeBlocking<List<DispersedEditorAnchor>, RuntimeException> {
        val psiFile = PsiDocumentManager.getInstance(project).getPsiFile(document)
        if (psiFile == null) emptyList() else buildList {
            repeat(document.lineCount) { line ->
                val start = document.getLineStartOffset(line)
                val end = document.getLineEndOffset(line)
                if (start >= end || document.charsSequence.subSequence(start, end).isBlank()) return@repeat
                if (editor.foldingModel.getCollapsedRegionAtOffset(start) != null) return@repeat
                val firstContent = (start until end).firstOrNull { !document.charsSequence[it].isWhitespace() }
                    ?: return@repeat
                val language = psiFile.findElementAt(firstContent.coerceAtMost(max(0, document.textLength - 1)))?.language
                    ?: psiFile.language
                val commenter = LanguageCommenters.INSTANCE.forLanguage(language) ?: return@repeat
                val linePrefix = commenter.lineCommentPrefix?.trimEnd()
                val syntax = if (!linePrefix.isNullOrBlank()) {
                    DispersedCommentSyntax("$linePrefix ", "")
                } else {
                    val prefix = commenter.blockCommentPrefix?.trimEnd()
                    val suffix = commenter.blockCommentSuffix?.trimStart()
                    if (prefix.isNullOrBlank() || suffix.isNullOrBlank()) return@repeat
                    DispersedCommentSyntax("$prefix ", " $suffix")
                }
                anchorAt(editor, line, start, firstContent, syntax, runIndex = 0)?.let(::add)
            }
        }
    }
}

private fun refreshAnchors(
    editor: Editor,
    anchors: List<DispersedEditorAnchor>,
): List<DispersedEditorAnchor> {
    val document = editor.document
    return anchors.mapNotNull { anchor ->
        if (anchor.line >= document.lineCount) return@mapNotNull null
        val start = document.getLineStartOffset(anchor.line)
        val end = document.getLineEndOffset(anchor.line)
        val firstContent = (start until end).firstOrNull { !document.charsSequence[it].isWhitespace() }
            ?: return@mapNotNull null
        anchorAt(editor, anchor.line, start, firstContent, anchor.syntax, anchor.runIndex)
    }
}

private fun anchorAt(
    editor: Editor,
    line: Int,
    offset: Int,
    firstContent: Int,
    syntax: DispersedCommentSyntax,
    runIndex: Int,
): DispersedEditorAnchor? {
    val metrics = editor.contentComponent.getFontMetrics(editor.colorsScheme.getFont(EditorFontType.PLAIN))
    val viewportWidth = editor.scrollingModel.visibleArea.width.coerceAtLeast(metrics.charWidth('m') * 8)
    val indentPixels = editor.offsetToXY(firstContent).x.coerceAtLeast(0)
    val available = viewportWidth - indentPixels - metrics.stringWidth(syntax.prefix + syntax.suffix) - JBUI.scale(16)
    if (available < metrics.charWidth('m') * MINIMUM_CONTENT_COLUMNS) return null
    return DispersedEditorAnchor(
        line = line,
        offset = offset,
        indentPixels = indentPixels,
        availableWidth = available,
        syntax = syntax,
        runIndex = runIndex,
    )
}

private fun selectStableAnchorRuns(
    candidates: List<DispersedEditorAnchor>,
    rowBudget: Int,
    distribution: DispersedCommentDistribution,
    seed: Int,
): List<DispersedEditorAnchor> {
    val runs = buildList<MutableList<DispersedEditorAnchor>> {
        candidates.forEach { anchor ->
            val current = lastOrNull()
            if (current == null || anchor.line != current.last().line + 1) {
                add(mutableListOf(anchor))
            } else {
                current += anchor
            }
        }
    }
    val allocations = when (distribution) {
        DispersedCommentDistribution.EVEN -> proportionalRunAllocations(runs.map { it.size }, rowBudget)
        DispersedCommentDistribution.STABLE_RANDOM -> randomRunAllocations(runs.map { it.size }, rowBudget, seed)
    }
    val random = Random(seed xor RANDOM_SEGMENT_SALT)
    return buildList(rowBudget) {
        runs.forEachIndexed { runIndex, run ->
            val count = allocations[runIndex]
            if (count <= 0) return@forEachIndexed
            val maximumStart = run.size - count
            val start = when (distribution) {
                DispersedCommentDistribution.EVEN -> maximumStart / 2
                DispersedCommentDistribution.STABLE_RANDOM -> if (maximumStart == 0) 0 else random.nextInt(maximumStart + 1)
            }
            run.subList(start, start + count).forEach { add(it.copy(runIndex = runIndex)) }
        }
    }
}

private fun proportionalRunAllocations(capacities: List<Int>, target: Int): IntArray {
    val total = capacities.sum().coerceAtLeast(1)
    val exact = capacities.map { target * it.toDouble() / total }
    val allocations = IntArray(capacities.size) { floor(exact[it]).toInt().coerceAtMost(capacities[it]) }
    var remaining = target - allocations.sum()
    exact.indices
        .sortedByDescending { exact[it] - allocations[it] }
        .forEach { index ->
            if (remaining > 0 && allocations[index] < capacities[index]) {
                allocations[index] += 1
                remaining -= 1
            }
        }
    return allocations
}

private fun randomRunAllocations(capacities: List<Int>, target: Int, seed: Int): IntArray {
    val allocations = IntArray(capacities.size)
    val random = Random(seed)
    repeat(target) {
        val remainingCapacity = capacities.indices.sumOf { capacities[it] - allocations[it] }
        var selection = random.nextInt(remainingCapacity)
        for (index in capacities.indices) {
            selection -= capacities[index] - allocations[index]
            if (selection < 0) {
                allocations[index] += 1
                break
            }
        }
    }
    return allocations
}

private fun stableSeed(fileIdentity: String, lineCount: Int, density: Int): Int {
    var result = fileIdentity.hashCode()
    result = 31 * result + lineCount
    result = 31 * result + density
    return result
}

private fun planRows(
    editor: Editor,
    anchors: List<DispersedEditorAnchor>,
    content: List<PublicationContent>,
    start: ReadingLocator,
): DispersedLayoutPlan {
    val ordered = orderedContent(content)
    val metrics = editor.contentComponent.getFontMetrics(editor.colorsScheme.getFont(EditorFontType.PLAIN))
    val rows = mutableListOf<DispersedPlannedRow>()
    var cursor = start
    var contentIndex = ordered.indexOfFirst { cursor.precedes(it.endExclusive) }
        .let { if (it < 0) ordered.size else it }
    var anchorIndex = 0
    var preparedParagraphIndex: Int? = null

    while (anchorIndex < anchors.size && contentIndex < ordered.size) {
        when (val node = ordered[contentIndex]) {
            is PublicationContent.Image -> {
                preparedParagraphIndex = null
                if (!cursor.precedes(node.endExclusive)) {
                    contentIndex += 1
                    continue
                }
                if (cursor.precedes(node.startInclusive)) cursor = node.startInclusive
                val anchor = anchors[anchorIndex]
                val imageName = FocusAideBundle.message("dispersedComments.image")
                val buttonLabel = node.description?.let { "[$imageName: $it]" } ?: "[$imageName]"
                rows += DispersedPlannedRow(
                    anchor,
                    DispersedRowContent.Image(
                        node,
                        anchor.syntax.prefix + buttonLabel + anchor.syntax.suffix,
                        node.endExclusive,
                    ),
                )
                cursor = node.endExclusive
                contentIndex += 1
                anchorIndex += 1
            }

            is PublicationContent.Text -> {
                if (!cursor.precedes(node.endExclusive)) {
                    preparedParagraphIndex = null
                    contentIndex += 1
                    continue
                }
                if (cursor.precedes(node.startInclusive)) cursor = node.startInclusive
                if (preparedParagraphIndex != node.paragraphIndex) {
                    anchorIndex = alignParagraphStart(node, cursor, anchors, anchorIndex, metrics::stringWidth)
                    preparedParagraphIndex = node.paragraphIndex
                    if (anchorIndex >= anchors.size) break
                }
                val anchor = anchors[anchorIndex]
                val localOffset = (cursor.normalizedCodePointOffset - node.startInclusive.normalizedCodePointOffset)
                    .coerceIn(0, node.text.codePointCount(0, node.text.length).toLong())
                    .toInt()
                val fitted = fitTextRow(node.text, localOffset, anchor.availableWidth, metrics::stringWidth)
                if (fitted.visibleCodePoints <= 0) {
                    preparedParagraphIndex = null
                    contentIndex += 1
                    cursor = node.endExclusive
                    continue
                }
                val endOffset = node.startInclusive.normalizedCodePointOffset + fitted.endCodePointOffset
                val end = if (endOffset >= node.endExclusive.normalizedCodePointOffset) {
                    node.endExclusive
                } else {
                    ReadingLocator(node.startInclusive.spineItemId, endOffset)
                }
                rows += DispersedPlannedRow(
                    anchor,
                    DispersedRowContent.Text(anchor.syntax.prefix + fitted.text + anchor.syntax.suffix, end),
                )
                cursor = end
                anchorIndex += 1
                if (!cursor.precedes(node.endExclusive)) {
                    preparedParagraphIndex = null
                    contentIndex += 1
                }
            }
        }
    }
    return DispersedLayoutPlan(rows, anchors, cursor, previousPageStart = null)
}

private fun reconstructPreviousPageStart(
    editor: Editor,
    anchors: List<DispersedEditorAnchor>,
    content: List<PublicationContent>,
    currentStart: ReadingLocator,
): ReadingLocator? {
    if (anchors.isEmpty()) return null
    val chapterStart = ReadingLocator(currentStart.spineItemId, 0)
    if (currentStart == chapterStart) return null
    val boundedContent = contentBefore(content, currentStart)
    if (boundedContent.isEmpty()) return chapterStart
    var pageStart = chapterStart
    repeat(MAXIMUM_RECONSTRUCTED_PAGES) {
        val page = planRows(editor, anchors, boundedContent, pageStart)
        if (page.rows.isEmpty() || page.endExclusive == pageStart) return pageStart.takeIf { it != currentStart }
        if (page.endExclusive == currentStart || !page.endExclusive.precedes(currentStart)) return pageStart
        pageStart = page.endExclusive
    }
    return pageStart.takeIf { it != currentStart }
}

private fun contentBefore(
    content: List<PublicationContent>,
    limit: ReadingLocator,
): List<PublicationContent> = buildList {
    orderedContent(content).forEach { node ->
        if (!node.startInclusive.precedes(limit)) return@forEach
        when (node) {
            is PublicationContent.Image -> {
                if (node.endExclusive == limit || node.endExclusive.precedes(limit)) add(node)
            }

            is PublicationContent.Text -> {
                if (node.endExclusive == limit || node.endExclusive.precedes(limit)) {
                    add(node)
                } else {
                    val codePoints = (limit.normalizedCodePointOffset - node.startInclusive.normalizedCodePointOffset)
                        .coerceIn(0, node.text.codePointCount(0, node.text.length).toLong())
                        .toInt()
                    if (codePoints > 0) {
                        add(
                            node.copy(
                                endExclusive = limit,
                                text = node.text.substring(0, node.text.offsetByCodePoints(0, codePoints)),
                            ),
                        )
                    }
                }
            }
        }
    }
}

private fun alignParagraphStart(
    paragraph: PublicationContent.Text,
    cursor: ReadingLocator,
    anchors: List<DispersedEditorAnchor>,
    anchorIndex: Int,
    textWidth: (String) -> Int,
): Int {
    if (anchorIndex !in anchors.indices) return anchorIndex
    val currentRun = anchors[anchorIndex].runIndex
    val currentRunEnd = anchors.indexOfFirstFrom(anchorIndex) { it.runIndex != currentRun }
    if (anchorIndex == 0 || anchors[anchorIndex - 1].runIndex != currentRun) return anchorIndex
    if (paragraphFits(paragraph, cursor, anchors.subList(anchorIndex, currentRunEnd), textWidth)) return anchorIndex
    if (currentRunEnd >= anchors.size) return anchorIndex
    val nextRun = anchors[currentRunEnd].runIndex
    val nextRunEnd = anchors.indexOfFirstFrom(currentRunEnd) { it.runIndex != nextRun }
    return if (paragraphFits(paragraph, cursor, anchors.subList(currentRunEnd, nextRunEnd), textWidth)) {
        currentRunEnd
    } else {
        anchorIndex
    }
}

private fun paragraphFits(
    paragraph: PublicationContent.Text,
    cursor: ReadingLocator,
    anchors: List<DispersedEditorAnchor>,
    textWidth: (String) -> Int,
): Boolean {
    var localOffset = (cursor.normalizedCodePointOffset - paragraph.startInclusive.normalizedCodePointOffset)
        .coerceIn(0, paragraph.text.codePointCount(0, paragraph.text.length).toLong())
        .toInt()
    anchors.forEach { anchor ->
        val fitted = fitTextRow(paragraph.text, localOffset, anchor.availableWidth, textWidth)
        if (fitted.visibleCodePoints <= 0) return true
        localOffset = fitted.endCodePointOffset.toInt()
        if (paragraph.startInclusive.normalizedCodePointOffset + fitted.endCodePointOffset >=
            paragraph.endExclusive.normalizedCodePointOffset
        ) {
            return true
        }
    }
    return false
}

private inline fun <T> List<T>.indexOfFirstFrom(start: Int, predicate: (T) -> Boolean): Int {
    for (index in start until size) if (predicate(this[index])) return index
    return size
}

private fun orderedContent(content: List<PublicationContent>): List<PublicationContent> = content.sortedWith(
    compareBy<PublicationContent>({ it.startInclusive.normalizedCodePointOffset }, { it.startInclusive.contentOrdinal }),
)

private data class FittedRow(val text: String, val visibleCodePoints: Int, val endCodePointOffset: Long)

private fun fitTextRow(
    text: String,
    rawStartCodePoint: Int,
    maximumWidth: Int,
    textWidth: (String) -> Int,
): FittedRow {
    val total = text.codePointCount(0, text.length)
    var start = rawStartCodePoint.coerceIn(0, total)
    while (start < total) {
        val char = text.offsetByCodePoints(0, start)
        if (!text[char].isWhitespace()) break
        start += 1
    }
    if (start >= total) return FittedRow("", 0, total.toLong())
    var fittingEnd = start
    var preferredEnd = start
    var index = start
    while (index < total) {
        val next = index + 1
        val startChar = text.offsetByCodePoints(0, start)
        val endChar = text.offsetByCodePoints(0, next)
        val candidate = text.substring(startChar, endChar).trimEnd()
        if (textWidth(candidate) > maximumWidth && fittingEnd > start) break
        fittingEnd = next
        val codePoint = text.codePointAt(text.offsetByCodePoints(0, index))
        if (Character.isWhitespace(codePoint) || codePoint in PREFERRED_BREAKS) preferredEnd = next
        index = next
        if (textWidth(candidate) > maximumWidth) break
    }
    val end = preferredEnd.takeIf { it > start && fittingEnd < total } ?: fittingEnd
    val startChar = text.offsetByCodePoints(0, start)
    val endChar = text.offsetByCodePoints(0, end)
    return FittedRow(text.substring(startChar, endChar).trim(), end - start, end.toLong())
}

internal sealed class DispersedRowRenderer(
    protected val indentPixels: Int,
) : EditorCustomElementRenderer {
    abstract val displayText: String

    override fun calcWidthInPixels(inlay: Inlay<*>): Int =
        inlay.editor.contentComponent.width.coerceAtLeast(1)

    override fun calcHeightInPixels(inlay: Inlay<*>): Int = inlay.editor.lineHeight

    override fun paint(
        inlay: Inlay<*>,
        g: Graphics2D,
        targetRegion: Rectangle2D,
        textAttributes: TextAttributes,
    ) {
        val editor = inlay.editor
        val scheme = editor.colorsScheme
        val font = scheme.getFont(EditorFontType.PLAIN)
        val metrics = editor.contentComponent.getFontMetrics(font)
        val foreground = scheme.getAttributes(DefaultLanguageHighlighterColors.LINE_COMMENT)?.foregroundColor
            ?: scheme.defaultForeground
        val copy = g.create() as Graphics2D
        try {
            copy.font = font
            copy.color = foreground
            val baseline = targetRegion.y + (targetRegion.height - metrics.height) / 2.0 + metrics.ascent
            paintText(copy, targetRegion.x.toFloat() + indentPixels, baseline.toFloat(), foreground)
        } finally {
            copy.dispose()
        }
    }

    protected open fun paintText(g: Graphics2D, x: Float, baseline: Float, foreground: Color) {
        g.drawString(displayText, x, baseline)
    }
}

internal class DispersedTextRowRenderer(indentPixels: Int, override val displayText: String) :
    DispersedRowRenderer(indentPixels)

internal class DispersedImageRowRenderer(
    indentPixels: Int,
    val image: PublicationContent.Image,
    override val displayText: String,
) : DispersedRowRenderer(indentPixels) {
    fun contains(inlay: Inlay<*>, point: Point): Boolean {
        val bounds = inlay.bounds ?: return false
        val metrics = inlay.editor.contentComponent.getFontMetrics(
            inlay.editor.colorsScheme.getFont(EditorFontType.PLAIN),
        )
        return Rectangle(
            bounds.x + indentPixels - 3,
            bounds.y,
            metrics.stringWidth(displayText) + 6,
            bounds.height,
        ).contains(point)
    }

    override fun paintText(g: Graphics2D, x: Float, baseline: Float, foreground: Color) {
        val metrics = g.fontMetrics
        val width = metrics.stringWidth(displayText)
        val top = baseline - metrics.ascent
        g.color = Color(foreground.red, foreground.green, foreground.blue, 28)
        g.fillRoundRect(x.toInt() - 3, top.toInt() - 2, width + 6, metrics.height + 4, 6, 6)
        g.color = foreground
        g.drawString(displayText, x, baseline)
        g.drawLine(x.toInt(), baseline.toInt() + 1, x.toInt() + width, baseline.toInt() + 1)
    }
}

private const val MAXIMUM_ROWS = 500
private const val MAXIMUM_RECONSTRUCTED_PAGES = 10_000
private const val MINIMUM_CONTENT_COLUMNS = 2
private const val RANDOM_SEGMENT_SALT = 0x4D3A2B1C
private val PREFERRED_BREAKS = setOf(
    '.'.code,
    ','.code,
    ';'.code,
    ':'.code,
    '!'.code,
    '?'.code,
    '。'.code,
    '，'.code,
    '；'.code,
    '：'.code,
    '！'.code,
    '？'.code,
)
