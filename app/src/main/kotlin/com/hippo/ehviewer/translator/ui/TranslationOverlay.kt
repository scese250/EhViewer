package com.hippo.ehviewer.translator.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hippo.ehviewer.translator.BubbleLayoutDebugInfo
import com.hippo.ehviewer.translator.PageLayoutDebugSnapshot
import com.hippo.ehviewer.translator.TranslatedBubble
import com.hippo.ehviewer.translator.TranslatorSettings
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * How the page bitmap is laid out inside the overlay container.
 *
 * [INSIDE] mirrors [androidx.compose.ui.layout.ContentScale.Inside] used by the
 * paged reader; [FILL_WIDTH] mirrors [androidx.compose.ui.layout.ContentScale.FillWidth]
 * used by the webtoon reader.
 */
enum class OverlayFitMode {
    INSIDE,
    FILL_WIDTH,
}

/** Smallest lettering size used when a long translation has to be shrunk to fit. */
private const val MIN_FIT_FONT_SP = 5f

private val REGEX_NEWLINES = Regex("[\\r\\n]+")
private val REGEX_OPEN_PUNCT = Regex("([¿¡])\\s+")
private val REGEX_CLOSE_PUNCT = Regex("\\s+([!?,.:;])")
private val REGEX_WHITESPACE = Regex("\\s+")

private fun formatDisplayText(text: String, uppercase: Boolean): String {
    val rawText = if (uppercase) text.uppercase() else text
    return rawText
        .replace("\\n", " ")
        .replace("\\r", " ")
        .replace(REGEX_NEWLINES, " ")
        .replace(REGEX_OPEN_PUNCT, "$1")
        .replace(REGEX_CLOSE_PUNCT, "$1")
        .replace(REGEX_WHITESPACE, " ")
        .trim()
}

@Composable
fun TranslationOverlay(
    bubbles: List<TranslatedBubble>,
    bitmapWidth: Int,
    bitmapHeight: Int,
    globalBubbleScale: Float = 1.0f,
    horizontalExpansion: Float = 1.20f,
    globalFontScale: Float = 0.90f,
    /** Lettering size shared by every balloon; the model never sets it. */
    standardFontSizeSp: Float = 12f,
    minFontSizeSp: Float = 6.5f,
    maxFontSizeSp: Float = 16f,
    /** Hide the onomatopoeia without translating the page again. */
    showSfx: Boolean = true,
    fitTextInsideBubble: Boolean = true,
    maxHeightExpansion: Float = 1.6f,
    bubbleOpacity: Float = 1.0f,
    dynamicBubbleSize: Boolean = true,
    bubbleOrientation: String = TranslatorSettings.ORIENTATION_VERTICAL,
    bubbleShape: String = TranslatorSettings.SHAPE_OVAL,
    bubbleStyle: String = TranslatorSettings.STYLE_FILL,
    bubblePadding: String = TranslatorSettings.PADDING_COMPACT,
    /**
     * Draw the model's rectangle exactly where it was measured: no horizontal
     * expansion, no scaling and no collision shifting. Only the height grows,
     * symmetrically, when the translation does not fit.
     */
    exactPlacement: Boolean = true,
    uppercaseScanlation: Boolean = true,
    preventCollisions: Boolean = true,
    collisionGap: Float = 0f,
    collisionIterations: Int = 40,
    maxCollisionShift: Float = 0.30f,
    borderThickness: Float = 1.2f,
    outlineWidth: Float = 3f,
    fitMode: OverlayFitMode = OverlayFitMode.INSIDE,
    isManipulationEnabled: Boolean = false,
    debugMode: Boolean = false,
    debugHeader: String? = null,
    onDebugSnapshot: ((PageLayoutDebugSnapshot) -> Unit)? = null,
    onBubbleUpdated: (TranslatedBubble) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    if (bitmapWidth <= 0 || bitmapHeight <= 0 || bubbles.isEmpty()) return

    val visibleBubbles = remember(bubbles, showSfx) {
        if (showSfx) bubbles else bubbles.filterNot { it.isSfx }
    }
    if (visibleBubbles.isEmpty()) return

    val textMeasurer = rememberTextMeasurer(cacheSize = 64)

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val containerWidthPx = with(density) { maxWidth.toPx() }
        val containerHeightPx = with(density) { maxHeight.toPx() }

        if (containerWidthPx <= 0 || containerHeightPx <= 0) return@BoxWithConstraints

        val imageAspect = bitmapWidth.toFloat() / bitmapHeight.toFloat()
        val containerAspect = containerWidthPx / containerHeightPx

        var displayedWidth: Float
        var displayedHeight: Float
        var offsetX: Float
        var offsetY: Float

        if (fitMode == OverlayFitMode.FILL_WIDTH) {
            displayedWidth = containerWidthPx
            displayedHeight = displayedWidth / imageAspect
            offsetX = 0f
            offsetY = 0f
        } else if (containerAspect > imageAspect) {
            displayedHeight = containerHeightPx
            displayedWidth = displayedHeight * imageAspect
            offsetX = (containerWidthPx - displayedWidth) / 2f
            offsetY = 0f
        } else {
            displayedWidth = containerWidthPx
            displayedHeight = displayedWidth / imageAspect
            offsetX = 0f
            offsetY = (containerHeightPx - displayedHeight) / 2f
        }

        // ContentScale.Inside never upscales a small page beyond 1:1.
        if (fitMode == OverlayFitMode.INSIDE &&
            (displayedWidth > bitmapWidth || displayedHeight > bitmapHeight)
        ) {
            displayedWidth = bitmapWidth.toFloat()
            displayedHeight = bitmapHeight.toFloat()
            offsetX = (containerWidthPx - displayedWidth) / 2f
            offsetY = (containerHeightPx - displayedHeight) / 2f
        }

        val scaleX = displayedWidth / bitmapWidth.toFloat()
        val scaleY = displayedHeight / bitmapHeight.toFloat()

        val (hPadDp, vPadDp) = when (bubblePadding) {
            TranslatorSettings.PADDING_COMPACT -> Pair(6.dp, 3.dp)
            TranslatorSettings.PADDING_SPACIOUS -> Pair(14.dp, 8.dp)
            else -> Pair(9.dp, 5.dp)
        }
        val hPaddingPx = with(density) { (hPadDp * 2).toPx() }
        val vPaddingPx = with(density) { (vPadDp * 2).toPx() }
        val ovalCurveMarginPx = if (bubbleShape == TranslatorSettings.SHAPE_OVAL) with(density) { 8.dp.toPx() } else 0f
        // collisionGap is configured in dp; layouts below are in pixels.
        val collisionGapPx = with(density) { collisionGap.dp.toPx() }
        // Defensive: corrupted prefs must not make coerceIn throw.
        val effectiveMinFontSp = minFontSizeSp.coerceAtMost(maxFontSizeSp)
        val effectiveMaxFontSp = maxFontSizeSp.coerceAtLeast(effectiveMinFontSp)

        // Pre-compute bubble layout with true rendered text heights for reliable collision detection
        val bubbleLayouts = remember(
            visibleBubbles,
            containerWidthPx,
            containerHeightPx,
            scaleX,
            scaleY,
            offsetX,
            offsetY,
            globalBubbleScale,
            globalFontScale,
            standardFontSizeSp,
            minFontSizeSp,
            maxFontSizeSp,
            fitTextInsideBubble,
            maxHeightExpansion,
            horizontalExpansion,
            bubbleOrientation,
            bubbleShape,
            bubbleStyle,
            bubblePadding,
            uppercaseScanlation,
            preventCollisions,
            collisionGap,
            collisionIterations,
            maxCollisionShift,
            dynamicBubbleSize,
            isManipulationEnabled,
            exactPlacement,
            fitMode,
        ) {
            val initialList = visibleBubbles.map { bubble ->
                val origWidthPx = (bubble.boundingBox.width() * scaleX).coerceAtLeast(14f)
                val origHeightPx = (bubble.boundingBox.height() * scaleY).coerceAtLeast(14f)
                val bubbleCenterX = offsetX + (bubble.boundingBox.centerX() * scaleX)
                val bubbleCenterY = offsetY + (bubble.boundingBox.centerY() * scaleY)

                // Only the rectangles measured by the model itself are exact;
                // the ones derived from OCR blocks keep the usual margins.
                val exact = exactPlacement && bubble.exactBox
                // A white balloon needs its padding even on a measured box, or
                // the letters end up touching the outline. Outline-only
                // lettering keeps no padding at all, so the glyphs stay as
                // tight as the model placed them.
                val fillMode = bubbleStyle == TranslatorSettings.STYLE_FILL
                val bubbleHPaddingPx = if (exact && !fillMode) 0f else hPaddingPx
                val bubbleVPaddingPx = if (exact && !fillMode) 0f else vPaddingPx

                val displayText = formatDisplayText(bubble.translatedText, uppercaseScanlation)
                val words = displayText.split(' ').filter { it.isNotBlank() }

                val isVertical = bubble.isVertical ?: when (bubbleOrientation) {
                    TranslatorSettings.ORIENTATION_VERTICAL -> true
                    TranslatorSettings.ORIENTATION_HORIZONTAL -> false
                    else -> origHeightPx > origWidthPx * 1.15f
                }

                // Standard lettering size. The size of the letters no longer
                // depends on the area the model measured, so a large rectangle
                // can't produce huge text and a narrow one can't produce tiny
                // text. The balloon is the thing that adapts, not the font.
                val standardSp = standardFontSizeSp
                    .takeIf { it.isFinite() && it > 0f }
                    ?.coerceIn(effectiveMinFontSp, effectiveMaxFontSp)
                    ?: 12f
                val customSizeSp = bubble.customFontSizeSp?.takeIf { it.isFinite() && it > 0f }
                val scaledStandardSp = (standardSp * globalFontScale)
                    .takeIf { it.isFinite() && it > 0f }
                    ?.coerceIn(effectiveMinFontSp, standardSp)
                    ?: standardSp
                var finalFontSizeSp = customSizeSp ?: scaledStandardSp

                fun measureWordWidth(fontSp: Float): Float = words.maxOfOrNull { word ->
                    textMeasurer.measure(
                        text = AnnotatedString(word),
                        style = TextStyle(
                            fontSize = fontSp.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                    ).size.width.toFloat()
                } ?: 0f

                fun measureTextHeight(fontSp: Float, widthPx: Float): Float = textMeasurer.measure(
                    text = AnnotatedString(displayText),
                    style = TextStyle(
                        fontSize = fontSp.sp,
                        lineHeight = (fontSp * 1.16f).sp,
                        fontWeight = FontWeight.Bold,
                        lineBreak = LineBreak.Heading,
                        hyphens = Hyphens.None,
                    ),
                    constraints = Constraints(maxWidth = widthPx.roundToInt().coerceAtLeast(1)),
                ).size.height.toFloat()

                // Widest rendered line of the wrapped text, taken from the very
                // same layout the composable draws. Used by the anti-overlap
                // pass in outline-only mode, where the box is not what the
                // reader sees: the letters are.
                fun measureTextWidth(fontSp: Float, widthPx: Float): Float {
                    val style = TextStyle(
                        fontSize = fontSp.sp,
                        lineHeight = (fontSp * 1.16f).sp,
                        fontWeight = FontWeight.Bold,
                        lineBreak = LineBreak.Heading,
                        hyphens = Hyphens.None,
                    )
                    val layout = textMeasurer.measure(
                        text = AnnotatedString(displayText),
                        style = style,
                        constraints = Constraints(maxWidth = widthPx.roundToInt().coerceAtLeast(1)),
                    )
                    var widest = 0f
                    for (line in 0 until layout.lineCount) {
                        val lineWidth = layout.getLineRight(line) - layout.getLineLeft(line)
                        if (lineWidth > widest) widest = lineWidth
                    }
                    return widest
                }

                // Never let one long word force the balloon wider than the page.
                var maxWordWidthPx = measureWordWidth(finalFontSizeSp)
                val allowedWordWidthPx = (containerWidthPx * 0.85f - bubbleHPaddingPx - ovalCurveMarginPx).coerceAtLeast(1f)
                if (!bubble.isSfx && finalFontSizeSp > effectiveMinFontSp && maxWordWidthPx > allowedWordWidthPx) {
                    val estimated = (finalFontSizeSp * (allowedWordWidthPx / maxWordWidthPx))
                        .coerceIn(effectiveMinFontSp, finalFontSizeSp)
                    finalFontSizeSp = estimated
                    maxWordWidthPx = measureWordWidth(finalFontSizeSp)
                    var guard = 0
                    while (guard++ < 6 && finalFontSizeSp > effectiveMinFontSp && maxWordWidthPx > allowedWordWidthPx) {
                        finalFontSizeSp = (finalFontSizeSp - 0.5f).coerceAtLeast(effectiveMinFontSp)
                        maxWordWidthPx = measureWordWidth(finalFontSizeSp)
                    }
                }

                val minRequiredWidthPx = maxWordWidthPx + bubbleHPaddingPx + if (exact) 0f else ovalCurveMarginPx

                val desiredWidthPx = if (isVertical) {
                    maxOf(origWidthPx * 1.10f, with(density) { 40.dp.toPx() })
                } else {
                    maxOf(origWidthPx * horizontalExpansion, with(density) { 60.dp.toPx() })
                }
                val maxWidthPx = containerWidthPx * 0.92f
                var baseWidthPx = if (exact) {
                    // The model measured the text area, so the width is the
                    // measurement itself; only a word that would be cut can
                    // widen it, and then symmetrically. A white balloon wraps
                    // that measurement in its padding instead of eating into
                    // the text area, so both styles wrap the text the same way.
                    val measuredWidthPx = if (fillMode) origWidthPx + bubbleHPaddingPx else origWidthPx
                    measuredWidthPx.coerceIn(minRequiredWidthPx.coerceAtMost(maxWidthPx), maxWidthPx)
                } else {
                    maxOf(desiredWidthPx * globalBubbleScale, minRequiredWidthPx)
                        .coerceAtMost(maxWidthPx)
                        .coerceAtLeast(minRequiredWidthPx.coerceAtMost(maxWidthPx))
                }

                // Height: keep covering the original balloon. When "fit inside"
                // is enabled, shrink the font until the translation fits instead
                // of growing the box into the neighbouring balloons.
                val coverHeightPx = if (exact) {
                    origHeightPx
                } else {
                    origHeightPx * (if (fitTextInsideBubble) 1.0f else 1.05f) * globalBubbleScale
                }
                val heightLimitPx = maxOf(24f, containerHeightPx * 0.92f)
                val effectiveMaxHeightExpansion = if (exact) 1.0f else maxHeightExpansion
                val maxHeightPx = (coverHeightPx * effectiveMaxHeightExpansion).coerceIn(24f, heightLimitPx)

                // The text is laid out inside the horizontal padding, so the
                // measured width must exclude it or the real rendered height is
                // underestimated and the last lines get clipped.
                var contentWidthPx = (baseWidthPx - bubbleHPaddingPx).coerceAtLeast(1f)
                var measuredTextHeightPx = measureTextHeight(finalFontSizeSp, contentWidthPx) + bubbleVPaddingPx

                if (exact && !bubble.isSfx && measuredTextHeightPx > heightLimitPx) {
                    // A long translation inside the narrow box of a vertical
                    // Japanese line is taller than the page, and the old code
                    // simply cut it. Widen the box first, keeping it centred on
                    // the measured text, and only then reduce the letters.
                    var guard = 0
                    while (guard++ < 16 && measuredTextHeightPx > heightLimitPx && baseWidthPx < maxWidthPx) {
                        baseWidthPx = (baseWidthPx * 1.25f).coerceAtMost(maxWidthPx)
                        contentWidthPx = (baseWidthPx - bubbleHPaddingPx).coerceAtLeast(1f)
                        measuredTextHeightPx = measureTextHeight(finalFontSizeSp, contentWidthPx) + bubbleVPaddingPx
                    }
                    if (measuredTextHeightPx > heightLimitPx && finalFontSizeSp > MIN_FIT_FONT_SP) {
                        var lo = MIN_FIT_FONT_SP
                        var hi = finalFontSizeSp
                        repeat(7) {
                            val mid = (lo + hi) / 2f
                            val h = measureTextHeight(mid, contentWidthPx) + bubbleVPaddingPx
                            if (h <= heightLimitPx) lo = mid else hi = mid
                        }
                        finalFontSizeSp = lo
                        measuredTextHeightPx = measureTextHeight(finalFontSizeSp, contentWidthPx) + bubbleVPaddingPx
                    }
                }

                // Only shrink, and only when the text would otherwise be cut:
                // the standard size is the ceiling for every balloon.
                if (fitTextInsideBubble && customSizeSp == null && !bubble.isSfx && !exact && measuredTextHeightPx > coverHeightPx && finalFontSizeSp > effectiveMinFontSp) {
                    var lo = effectiveMinFontSp
                    var hi = finalFontSizeSp
                    repeat(7) {
                        val mid = (lo + hi) / 2f
                        val h = measureTextHeight(mid, contentWidthPx) + bubbleVPaddingPx
                        if (h <= coverHeightPx) lo = mid else hi = mid
                    }
                    finalFontSizeSp = lo
                    measuredTextHeightPx = measureTextHeight(finalFontSizeSp, contentWidthPx) + bubbleVPaddingPx
                }

                val actualHeightPx = if (exact) {
                    maxOf(coverHeightPx, measuredTextHeightPx)
                } else if (dynamicBubbleSize) {
                    maxOf(coverHeightPx, measuredTextHeightPx).coerceIn(24f, maxHeightPx)
                } else {
                    coverHeightPx.coerceIn(24f, maxHeightPx)
                }

                // Outline-only lettering has no balloon: the only thing that can
                // bump into the neighbour is the written text, so the anti-overlap
                // pass uses the measured text block (centred inside the box)
                // instead of the whole rectangle. That keeps it gentle and leaves
                // the letters almost touching instead of a whole box apart.
                var collisionWidthPx = baseWidthPx
                var collisionHeightPx = actualHeightPx
                if (!fillMode && !bubble.isSfx && displayText.isNotEmpty()) {
                    val textWidthPx = measureTextWidth(
                        finalFontSizeSp,
                        (baseWidthPx - bubbleHPaddingPx).coerceAtLeast(1f),
                    )
                    if (textWidthPx > 1f) {
                        collisionWidthPx = textWidthPx.coerceAtMost(baseWidthPx)
                        collisionHeightPx = (measuredTextHeightPx - bubbleVPaddingPx)
                            .coerceIn(1f, actualHeightPx)
                    }
                }

                val isManual = bubble.offsetX != 0f || bubble.offsetY != 0f
                val initialLeft = (bubbleCenterX - baseWidthPx / 2f)
                    .coerceIn(0f, (containerWidthPx - baseWidthPx).coerceAtLeast(0f))
                val initialTop = (bubbleCenterY - actualHeightPx / 2f)
                    .coerceIn(0f, (containerHeightPx - actualHeightPx).coerceAtLeast(0f))

                BubbleLayoutItem(
                    id = bubble.id,
                    displayText = displayText,
                    left = initialLeft,
                    top = initialTop,
                    originLeft = initialLeft,
                    originTop = initialTop,
                    baseWidthPx = baseWidthPx,
                    baseHeightPx = actualHeightPx,
                    minRequiredWidthPx = minRequiredWidthPx,
                    baseCenterX = bubbleCenterX,
                    baseCenterY = bubbleCenterY,
                    fontSizeSp = finalFontSizeSp,
                    isVertical = isVertical,
                    collisionWidthPx = collisionWidthPx,
                    collisionHeightPx = collisionHeightPx,
                    collisionInsetX = (baseWidthPx - collisionWidthPx) / 2f,
                    collisionInsetY = (actualHeightPx - collisionHeightPx) / 2f,
                    // Only the bubbles the user moved stay anchored. The model's
                    // exact boxes do take part in the anti-overlap pass, because
                    // a long translation grows past the measured text and would
                    // otherwise cover the neighbouring balloon.
                    isManuallyPositioned = isManual,
                )
            }

            // Nudge auto-positioned balloons even in touch mode; balloons the
            // user has already moved are anchored and stay put.
            if (preventCollisions && initialList.size > 1) {
                resolveBubbleCollisions(
                    bubbles = initialList,
                    containerWidth = containerWidthPx,
                    containerHeight = containerHeightPx,
                    gapPx = collisionGapPx,
                    iterations = collisionIterations,
                    maxShiftRatio = maxCollisionShift,
                )
            }
            initialList.associateBy { it.id }
        }

        visibleBubbles.forEach { bubble ->
            val layout = bubbleLayouts[bubble.id]
            if (layout != null) {
                DynamicBubbleView(
                    bubble = bubble,
                    layout = layout,
                    textMeasurer = textMeasurer,
                    containerWidthPx = containerWidthPx,
                    containerHeightPx = containerHeightPx,
                    bubbleOpacity = bubbleOpacity,
                    dynamicBubbleSize = dynamicBubbleSize,
                    bubbleShape = bubbleShape,
                    bubbleStyle = bubbleStyle,
                    bubblePadding = bubblePadding,
                    exactPlacement = exactPlacement,
                    borderThickness = borderThickness,
                    outlineWidth = outlineWidth,
                    isManipulationEnabled = isManipulationEnabled,
                    onBubbleUpdated = onBubbleUpdated,
                )
            }
        }

        if (debugMode) {
            val debugEntries = remember(visibleBubbles, bubbleLayouts, offsetX, offsetY, scaleX, scaleY) {
                visibleBubbles.mapNotNull { bubble ->
                    val layout = bubbleLayouts[bubble.id] ?: return@mapNotNull null
                    val rawL = offsetX + bubble.boundingBox.left * scaleX
                    val rawT = offsetY + bubble.boundingBox.top * scaleY
                    val rawW = bubble.boundingBox.width() * scaleX
                    val rawH = bubble.boundingBox.height() * scaleY
                    val rawCx = rawL + rawW / 2f
                    val rawCy = rawT + rawH / 2f
                    BubbleLayoutDebugInfo(
                        id = bubble.id,
                        rawScreenLeft = rawL,
                        rawScreenTop = rawT,
                        rawScreenWidth = rawW,
                        rawScreenHeight = rawH,
                        finalScreenLeft = layout.left,
                        finalScreenTop = layout.top,
                        finalScreenWidth = layout.baseWidthPx,
                        finalScreenHeight = layout.baseHeightPx,
                        shiftDx = layout.centerX - rawCx,
                        shiftDy = layout.centerY - rawCy,
                        fontSizeSp = layout.fontSizeSp,
                    )
                }
            }
            if (onDebugSnapshot != null) {
                val snapshot = remember(
                    debugEntries,
                    bitmapWidth,
                    bitmapHeight,
                    containerWidthPx,
                    containerHeightPx,
                    fitMode,
                    displayedWidth,
                    displayedHeight,
                    offsetX,
                    offsetY,
                    scaleX,
                    scaleY,
                ) {
                    PageLayoutDebugSnapshot(
                        renderedBitmapWidth = bitmapWidth,
                        renderedBitmapHeight = bitmapHeight,
                        containerWidth = containerWidthPx,
                        containerHeight = containerHeightPx,
                        fitMode = fitMode.name,
                        displayedWidth = displayedWidth,
                        displayedHeight = displayedHeight,
                        offsetX = offsetX,
                        offsetY = offsetY,
                        scaleX = scaleX,
                        scaleY = scaleY,
                        bubbles = debugEntries,
                    )
                }
                SideEffect {
                    onDebugSnapshot(snapshot)
                }
            }

            val redStrokePx = with(density) { 2.dp.toPx() }
            val cyanStrokePx = with(density) { 1.5.dp.toPx() }
            val yellowStrokePx = with(density) { 1.5.dp.toPx() }
            Canvas(modifier = Modifier.fillMaxSize()) {
                for (entry in debugEntries) {
                    // Red: raw AI / OCR bounding box mapped directly to image coordinates
                    drawRect(
                        color = Color(0xFFE53935),
                        topLeft = Offset(entry.rawScreenLeft, entry.rawScreenTop),
                        size = Size(entry.rawScreenWidth.coerceAtLeast(1f), entry.rawScreenHeight.coerceAtLeast(1f)),
                        style = Stroke(width = redStrokePx),
                    )
                    // Cyan: final rendered box after padding, sizing, and collision solver
                    drawRect(
                        color = Color(0xFF00E5FF),
                        topLeft = Offset(entry.finalScreenLeft, entry.finalScreenTop),
                        size = Size(entry.finalScreenWidth.coerceAtLeast(1f), entry.finalScreenHeight.coerceAtLeast(1f)),
                        style = Stroke(width = cyanStrokePx),
                    )
                    // Yellow connector when the program shifted the bubble
                    if (hypot(entry.shiftDx.toDouble(), entry.shiftDy.toDouble()) > 2.0) {
                        drawLine(
                            color = Color(0xFFFFEA00),
                            start = Offset(
                                entry.rawScreenLeft + entry.rawScreenWidth / 2f,
                                entry.rawScreenTop + entry.rawScreenHeight / 2f,
                            ),
                            end = Offset(
                                entry.finalScreenLeft + entry.finalScreenWidth / 2f,
                                entry.finalScreenTop + entry.finalScreenHeight / 2f,
                            ),
                            strokeWidth = yellowStrokePx,
                        )
                    }
                }
            }

            for (entry in debugEntries) {
                Box(
                    modifier = Modifier
                        .offset {
                            IntOffset(
                                entry.rawScreenLeft.roundToInt().coerceAtLeast(0),
                                (entry.rawScreenTop - 16f).roundToInt().coerceAtLeast(0),
                            )
                        }
                        .background(Color(0xCCE53935), RoundedCornerShape(3.dp))
                        .padding(horizontal = 3.dp, vertical = 1.dp),
                ) {
                    Text(
                        text = "#${entry.id}",
                        color = Color.White,
                        fontSize = 8.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }

            val shiftedCount = remember(debugEntries) {
                debugEntries.count { hypot(it.shiftDx.toDouble(), it.shiftDy.toDouble()) > 2.0 }
            }
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .background(Color(0xCC000000), RoundedCornerShape(6.dp))
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            ) {
                Text(
                    text = buildString {
                        if (!debugHeader.isNullOrBlank()) appendLine(debugHeader)
                        append("Img:${bitmapWidth}x${bitmapHeight} | Bubbles:${debugEntries.size} | Shifted:$shiftedCount")
                        append("\nRED=AI/OCR raw | CYAN=App final | YEL=Shift")
                    },
                    color = Color.White,
                    fontSize = 9.sp,
                    lineHeight = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

@Composable
private fun DynamicBubbleView(
    bubble: TranslatedBubble,
    layout: BubbleLayoutItem,
    textMeasurer: TextMeasurer,
    containerWidthPx: Float,
    containerHeightPx: Float,
    bubbleOpacity: Float,
    dynamicBubbleSize: Boolean,
    bubbleShape: String,
    bubbleStyle: String,
    bubblePadding: String,
    exactPlacement: Boolean,
    borderThickness: Float,
    outlineWidth: Float,
    isManipulationEnabled: Boolean,
    onBubbleUpdated: (TranslatedBubble) -> Unit,
) {
    val density = LocalDensity.current
    val currentBubble by rememberUpdatedState(bubble)
    val currentOnBubbleUpdated by rememberUpdatedState(onBubbleUpdated)

    var liveOffsetX by remember(bubble.id) { mutableFloatStateOf(bubble.offsetX) }
    var liveOffsetY by remember(bubble.id) { mutableFloatStateOf(bubble.offsetY) }
    var liveWidthScale by remember(bubble.id) { mutableFloatStateOf(bubble.widthScale) }
    var liveHeightScale by remember(bubble.id) { mutableFloatStateOf(bubble.heightScale) }

    LaunchedEffect(bubble.offsetX, bubble.offsetY, bubble.widthScale, bubble.heightScale) {
        liveOffsetX = bubble.offsetX
        liveOffsetY = bubble.offsetY
        liveWidthScale = bubble.widthScale
        liveHeightScale = bubble.heightScale
    }

    val displayText = layout.displayText

    val exact = exactPlacement && bubble.exactBox
    var measuredHeightPx by remember(displayText, liveWidthScale, layout.fontSizeSp, dynamicBubbleSize) {
        mutableFloatStateOf(layout.baseHeightPx)
    }

    val liveWidthPx = (layout.baseWidthPx * liveWidthScale).coerceAtLeast(layout.minRequiredWidthPx)
    val liveHeightPx = if (exact || dynamicBubbleSize) {
        measuredHeightPx * liveHeightScale
    } else {
        layout.baseHeightPx * liveHeightScale
    }.coerceAtLeast(20f)

    // Use the resolved position (after anti-collision) instead of the raw OCR
    // centre, otherwise the collision solver has no visible effect.
    val currentCenterX = layout.centerX + with(density) { liveOffsetX.dp.toPx() }
    val currentCenterY = layout.centerY + with(density) { liveOffsetY.dp.toPx() }

    // Onomatopoeia is not a balloon: it gets no background, and it is always
    // lettered horizontally so it can be read, even when the original SFX ran
    // vertically down the page. The box is then sized to the longest word
    // instead of to the (often tall and narrow) box the model returned.
    val strokePx = with(density) {
        val effectiveWidth = if (exact) outlineWidth.coerceAtLeast(5f) else outlineWidth
        effectiveWidth.dp.toPx()
    }.coerceAtLeast(1f)
    // Same standard size as the balloons: never derived from the box area.
    val safeFontSp = layout.fontSizeSp.takeIf { it.isFinite() && it > 0f } ?: 12f
    val sfxMinWidthPx = with(density) { 22.dp.toPx() }
    val boxWidthPx = if (bubble.isSfx) {
        // Measured, not estimated: a word is never broken in half, which would
        // make a short sound effect impossible to read.
        val sfxTextStyle = TextStyle(fontSize = safeFontSp.sp, fontWeight = FontWeight.Bold)
        val longestWordPx = displayText.split(' ')
            .filter { it.isNotBlank() }
            .maxOfOrNull { word ->
                textMeasurer.measure(AnnotatedString(word), sfxTextStyle).size.width.toFloat()
            }
            ?.plus(strokePx * 2f) ?: 0f
        val maxWidthPx = minOf(containerWidthPx * 0.6f, with(density) { 200.dp.toPx() })
            .coerceAtLeast(sfxMinWidthPx)
        longestWordPx.coerceIn(sfxMinWidthPx, maxWidthPx)
    } else {
        liveWidthPx
    }
    // Room for up to three horizontal lines; the box itself stays transparent.
    val boxHeightPx = if (bubble.isSfx) {
        with(density) { (safeFontSp * 1.16f * 3f).sp.toPx() }
    } else {
        liveHeightPx
    }

    val boxLeft = (currentCenterX - boxWidthPx / 2f).coerceIn(0f, (containerWidthPx - boxWidthPx).coerceAtLeast(0f))
    val boxTop = (currentCenterY - boxHeightPx / 2f).coerceIn(0f, (containerHeightPx - boxHeightPx).coerceAtLeast(0f))

    val targetWidthDp = with(density) { boxWidthPx.toDp() }
    val targetHeightDp = with(density) { boxHeightPx.toDp() }

    val bubbleShapeDrawable = when (bubbleShape) {
        TranslatorSettings.SHAPE_OVAL -> RoundedCornerShape(percent = 45)
        TranslatorSettings.SHAPE_ROUNDED -> RoundedCornerShape(8.dp)
        TranslatorSettings.SHAPE_BORDERLESS -> RoundedCornerShape(percent = 45)
        else -> RoundedCornerShape(percent = 45)
    }

    val outlineMode = bubbleStyle == TranslatorSettings.STYLE_OUTLINE
    // The balloon is a skin, not a layout: "white balloon" fills the measured
    // box, "outline only" leaves the page untouched and relies on the white
    // stroke around the letters. The box is the same in both.
    val balloonVisible = !outlineMode && !bubble.isSfx

    val borderModifier = when {
        // No balloon at all: neither for onomatopoeia nor for the thick white
        // text outline mode.
        !balloonVisible -> {
            Modifier
        }
        bubbleShape == TranslatorSettings.SHAPE_BORDERLESS || borderThickness <= 0.05f -> {
            Modifier
        }
        else -> {
            Modifier.border(borderThickness.dp, Color.Black.copy(alpha = 0.85f), bubbleShapeDrawable)
        }
    }

    // Dragging is the only edit left: no outline marks the movable balloons, no
    // edge or pinch resizing, and a tap no longer opens the balloon editor. The
    // balloon keeps its measured size and only its position changes.
    val touchModifier = if (isManipulationEnabled) {
        Modifier.pointerInput(bubble.id, isManipulationEnabled) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)

                var totalDragDistance = 0f

                while (true) {
                    val event = awaitPointerEvent()
                    val activePointers = event.changes.filter { it.pressed }
                    if (activePointers.isEmpty()) break

                    val change = activePointers.first()
                    val dragDelta = change.position - change.previousPosition
                    totalDragDistance += dragDelta.getDistance()

                    liveOffsetX += dragDelta.x / density.density
                    liveOffsetY += dragDelta.y / density.density
                    change.consume()
                }

                // A tap (barely any movement) is not an edit any more: only a
                // real drag is stored.
                if (totalDragDistance >= 8f * density.density) {
                    currentOnBubbleUpdated(
                        currentBubble.copy(
                            offsetX = liveOffsetX,
                            offsetY = liveOffsetY,
                        ),
                    )
                }
            }
        }
    } else {
        // Never intercept page taps unless the user explicitly enabled the
        // touch manipulation mode from the translation settings.
        Modifier
    }

    val (rawHPadDp, rawVPadDp) = when (bubblePadding) {
        TranslatorSettings.PADDING_COMPACT -> Pair(6.dp, 3.dp)
        TranslatorSettings.PADDING_SPACIOUS -> Pair(14.dp, 8.dp)
        else -> Pair(9.dp, 5.dp)
    }
    // The layout reserved the full padding when it measured the text, so the
    // render has to use the same one: a smaller padding here would draw wider
    // lines than were measured and push the last line out of the balloon.
    val hPadDp = if (outlineMode) 0.dp else rawHPadDp
    val vPadDp = if (outlineMode) 0.dp else rawVPadDp

    val contentFontSp = safeFontSp
    val textStyle = TextStyle(
        fontSize = contentFontSp.sp,
        lineHeight = (contentFontSp * 1.16f).sp,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
        lineBreak = LineBreak.Heading,
        hyphens = Hyphens.None,
    )
    val maxLines = when {
        // A sound word is short: more lines would overflow the small box.
        bubble.isSfx -> 3
        exact || dynamicBubbleSize -> Int.MAX_VALUE
        else -> 14
    }

    Box(
        modifier = Modifier
            .offset { IntOffset(boxLeft.roundToInt(), boxTop.roundToInt()) }
            .width(targetWidthDp)
            .then(
                if (exact || (dynamicBubbleSize && !bubble.isSfx)) {
                    // At least the measured height (so the original balloon is
                    // covered), but allowed to grow if the text needs more room.
                    // The box stays centred on the balloon while it grows, so it
                    // expands upwards and downwards at the same time.
                    Modifier.heightIn(min = targetHeightDp)
                } else {
                    Modifier.height(targetHeightDp)
                },
            )
            .onSizeChanged { size ->
                if (!bubble.isSfx && size.height > 0) {
                    measuredHeightPx = size.height.toFloat()
                }
            }
            .then(
                if (balloonVisible) {
                    Modifier.background(Color.White.copy(alpha = bubbleOpacity), bubbleShapeDrawable)
                } else {
                    Modifier
                },
            )
            .then(borderModifier)
            .then(touchModifier)
            .padding(
                horizontal = if (bubble.isSfx) 0.dp else hPadDp,
                vertical = if (bubble.isSfx) 0.dp else vPadDp,
            ),
        contentAlignment = Alignment.Center,
    ) {
        // A translucent balloon no longer hides the art, so the letters keep
        // their white halo to stay readable over it.
        if (outlineMode || bubble.isSfx || bubbleOpacity < 0.99f) {
            // The letters are drawn twice, a thick stroke first and the fill on
            // top, so the translation stays readable over the artwork.
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text = displayText,
                    color = if (bubble.isSfx) Color.Black else Color.White,
                    style = textStyle.copy(
                        drawStyle = Stroke(
                            width = strokePx,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round,
                        ),
                    ),
                    softWrap = true,
                    maxLines = maxLines,
                )
                Text(
                    text = displayText,
                    color = if (bubble.isSfx) Color.White else Color.Black,
                    style = textStyle,
                    softWrap = true,
                    maxLines = maxLines,
                )
            }
        } else {
            Text(
                text = displayText,
                color = Color.Black,
                style = textStyle,
                softWrap = true,
                maxLines = maxLines,
            )
        }
    }
}

private class BubbleLayoutItem(
    val id: Int,
    val displayText: String,
    var left: Float,
    var top: Float,
    val originLeft: Float,
    val originTop: Float,
    val baseWidthPx: Float,
    val baseHeightPx: Float,
    val minRequiredWidthPx: Float,
    val baseCenterX: Float,
    val baseCenterY: Float,
    val fontSizeSp: Float,
    val isVertical: Boolean,
    /** Rectangle the anti-overlap pass compares: the text block, not the box. */
    val collisionWidthPx: Float,
    val collisionHeightPx: Float,
    val collisionInsetX: Float,
    val collisionInsetY: Float,
    val isManuallyPositioned: Boolean,
) {
    val width get() = baseWidthPx
    val height get() = baseHeightPx
    val right get() = left + width
    val bottom get() = top + height
    val centerX get() = left + width / 2f
    val centerY get() = top + height / 2f

    // The collision rectangle travels with the bubble, inset by the empty space
    // between the box and the letters drawn inside it.
    val collisionLeft get() = left + collisionInsetX
    val collisionTop get() = top + collisionInsetY
    val collisionRight get() = collisionLeft + collisionWidthPx
    val collisionBottom get() = collisionTop + collisionHeightPx
    val collisionCenterX get() = collisionLeft + collisionWidthPx / 2f
    val collisionCenterY get() = collisionTop + collisionHeightPx / 2f
}

/**
 * Separates balloons that overlap after the translation has been laid out.
 *
 * The old version only moved its internal layout copies, so nothing changed on
 * screen. The renderer now follows [BubbleLayoutItem.left]/[BubbleLayoutItem.top].
 * This solver separates each colliding pair along the axis that needs the least
 * movement, falls back to the other axis when a container edge blocks it, keeps
 * manually edited balloons fixed, and limits how far a balloon may drift from
 * its detected position.
 */
private fun resolveBubbleCollisions(
    bubbles: List<BubbleLayoutItem>,
    containerWidth: Float,
    containerHeight: Float,
    gapPx: Float,
    iterations: Int = 40,
    maxShiftRatio: Float = 0.30f,
) {
    if (bubbles.size < 2 || iterations <= 0) return

    val shiftRatio = maxShiftRatio.coerceIn(0.05f, 0.60f)
    val maxShiftX = containerWidth * shiftRatio
    val maxShiftY = containerHeight * shiftRatio

    repeat(iterations) {
        var moved = false

        for (i in bubbles.indices) {
            for (j in i + 1 until bubbles.size) {
                val a = bubbles[i]
                val b = bubbles[j]

                // Penetration including the requested breathing gap.
                val overlapX = minOf(a.collisionRight, b.collisionRight) - maxOf(a.collisionLeft, b.collisionLeft) + gapPx
                val overlapY = minOf(a.collisionBottom, b.collisionBottom) - maxOf(a.collisionTop, b.collisionTop) + gapPx
                if (overlapX <= 0f || overlapY <= 0f) continue

                val canMoveA = !a.isManuallyPositioned
                val canMoveB = !b.isManuallyPositioned
                if (!canMoveA && !canMoveB) continue

                val shareA = when {
                    canMoveA && canMoveB -> 0.5f
                    canMoveA -> 1f
                    else -> 0f
                }
                val shareB = 1f - shareA

                val moveHorizontally = overlapX <= overlapY

                if (moveHorizontally) {
                    val direction = if (a.collisionCenterX <= b.collisionCenterX) -1f else 1f
                    a.left += direction * overlapX * shareA
                    b.left -= direction * overlapX * shareB
                } else {
                    val direction = if (a.collisionCenterY <= b.collisionCenterY) -1f else 1f
                    a.top += direction * overlapY * shareA
                    b.top -= direction * overlapY * shareB
                }

                clampBubble(a, containerWidth, containerHeight, maxShiftX, maxShiftY)
                clampBubble(b, containerWidth, containerHeight, maxShiftX, maxShiftY)

                // If a container edge or the drift budget blocked the first
                // correction, finish the separation on the other axis.
                val remainingX = minOf(a.collisionRight, b.collisionRight) - maxOf(a.collisionLeft, b.collisionLeft) + gapPx
                val remainingY = minOf(a.collisionBottom, b.collisionBottom) - maxOf(a.collisionTop, b.collisionTop) + gapPx
                if (remainingX > 0f && remainingY > 0f) {
                    if (moveHorizontally) {
                        val direction = if (a.collisionCenterY <= b.collisionCenterY) -1f else 1f
                        a.top += direction * remainingY * shareA
                        b.top -= direction * remainingY * shareB
                    } else {
                        val direction = if (a.collisionCenterX <= b.collisionCenterX) -1f else 1f
                        a.left += direction * remainingX * shareA
                        b.left -= direction * remainingX * shareB
                    }
                    clampBubble(a, containerWidth, containerHeight, maxShiftX, maxShiftY)
                    clampBubble(b, containerWidth, containerHeight, maxShiftX, maxShiftY)
                }

                moved = true
            }
        }

        if (!moved) return
    }
}

private fun clampBubble(
    bubble: BubbleLayoutItem,
    containerWidth: Float,
    containerHeight: Float,
    maxShiftX: Float,
    maxShiftY: Float,
) {
    val maxLeft = (containerWidth - bubble.width).coerceAtLeast(0f)
    val minLeft = (bubble.originLeft - maxShiftX).coerceIn(0f, maxLeft)
    val limitLeft = (bubble.originLeft + maxShiftX).coerceIn(minLeft, maxLeft)
    bubble.left = bubble.left.coerceIn(minLeft, limitLeft)

    val maxTop = (containerHeight - bubble.height).coerceAtLeast(0f)
    val minTop = (bubble.originTop - maxShiftY).coerceIn(0f, maxTop)
    val limitTop = (bubble.originTop + maxShiftY).coerceIn(minTop, maxTop)
    bubble.top = bubble.top.coerceIn(minTop, limitTop)
}
