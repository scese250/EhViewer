package com.hippo.ehviewer.translator.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.hippo.ehviewer.translator.LocalReaderTranslation
import com.hippo.ehviewer.translator.PageTranslation
import com.hippo.ehviewer.translator.rescaleIfNeeded

/**
 * Renders a page translation with the reader's current style settings and
 * reports bubble edits back to the reader state.
 */
@Composable
fun ReaderTranslationOverlay(
    pageIndex: Int,
    translation: PageTranslation,
    bitmapWidth: Int,
    bitmapHeight: Int,
    fitMode: OverlayFitMode,
    modifier: Modifier = Modifier,
) {
    val state = LocalReaderTranslation.current ?: return
    val settings = state.settings
    val scaledBubbles = remember(translation, bitmapWidth, bitmapHeight) {
        translation.bubbles.rescaleIfNeeded(
            cachedWidth = translation.bitmapWidth,
            cachedHeight = translation.bitmapHeight,
            currentWidth = bitmapWidth,
            currentHeight = bitmapHeight,
        )
    }
    val debugHeader = if (settings.debugMode) {
        "${translation.engineName} | Scale:${translation.coordScaleInfo ?: "cached"} | Trans:${translation.bitmapWidth}x${translation.bitmapHeight}"
    } else {
        null
    }

    TranslationOverlay(
        bubbles = scaledBubbles,
        bitmapWidth = bitmapWidth,
        bitmapHeight = bitmapHeight,
        // The model's boxes are always exact now: every layout option that only
        // applied to estimated boxes is gone from the settings.
        exactPlacement = true,
        globalBubbleScale = settings.globalBubbleScale,
        horizontalExpansion = 1.20f,
        globalFontScale = 1f,
        standardFontSizeSp = settings.standardFontSizeSp,
        minFontSizeSp = 5f,
        maxFontSizeSp = settings.standardFontSizeSp,
        fitTextInsideBubble = true,
        maxHeightExpansion = 1.6f,
        showSfx = settings.showSfx,
        bubbleOpacity = settings.bubbleOpacity,
        dynamicBubbleSize = true,
        bubbleOrientation = settings.bubbleOrientation,
        bubbleShape = settings.bubbleShape,
        bubbleStyle = settings.bubbleStyle,
        bubblePadding = settings.bubblePadding,
        uppercaseScanlation = settings.uppercaseScanlation,
        preventCollisions = settings.preventCollisions,
        collisionGap = settings.collisionGap,
        collisionIterations = settings.collisionIterations,
        maxCollisionShift = settings.maxCollisionShiftRatio,
        borderThickness = settings.borderThickness,
        outlineWidth = settings.outlineWidth,
        fitMode = fitMode,
        isManipulationEnabled = settings.isManipulationMode,
        debugMode = settings.debugMode,
        debugHeader = debugHeader,
        onDebugSnapshot = if (settings.debugMode) {
            { snapshot -> state.layoutDebugSnapshots[pageIndex] = snapshot }
        } else {
            null
        },
        onBubbleUpdated = { bubble -> state.updateBubble(pageIndex, bubble) },
        modifier = modifier,
    )
}
