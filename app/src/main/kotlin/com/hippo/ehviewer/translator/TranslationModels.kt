package com.hippo.ehviewer.translator

import android.graphics.Rect

data class TranslatedBubble(
    val id: Int = 0,
    val originalText: String,
    val translatedText: String,
    val boundingBox: Rect,
    val widthScale: Float = 1.0f,
    val heightScale: Float = 1.0f,
    val customFontSizeSp: Float? = null,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    val isVertical: Boolean? = null,
    /**
     * Onomatopoeia read from the artwork (not from a balloon). It is drawn
     * horizontally at the standard size with no white bubble, so a page full of
     * sound effects does not get covered with boxes. It is only drawn when the
     * reader has sound effects enabled.
     */
    val isSfx: Boolean = false,
    /**
     * The rectangle was measured by the vision model over the text, not derived
     * from the OCR blocks, so it can be trusted as the exact text area.
     */
    val exactBox: Boolean = false,
    /** Raw coordinate string returned by the model or OCR (for debug inspection). */
    val rawBox: String? = null,
)

data class BubbleLayoutDebugInfo(
    val id: Int,
    val rawScreenLeft: Float,
    val rawScreenTop: Float,
    val rawScreenWidth: Float,
    val rawScreenHeight: Float,
    val finalScreenLeft: Float,
    val finalScreenTop: Float,
    val finalScreenWidth: Float,
    val finalScreenHeight: Float,
    val shiftDx: Float,
    val shiftDy: Float,
    val fontSizeSp: Float,
)

data class PageLayoutDebugSnapshot(
    val renderedBitmapWidth: Int,
    val renderedBitmapHeight: Int,
    val containerWidth: Float,
    val containerHeight: Float,
    val fitMode: String,
    val displayedWidth: Float,
    val displayedHeight: Float,
    val offsetX: Float,
    val offsetY: Float,
    val scaleX: Float,
    val scaleY: Float,
    val bubbles: List<BubbleLayoutDebugInfo>,
)

data class PageTranslation(
    val pageIndex: Int,
    val bubbles: List<TranslatedBubble>,
    val ocrDurationMs: Long,
    val translateDurationMs: Long,
    val totalDurationMs: Long,
    val engineName: String = "Gemini",
    /** Width of the Bitmap used when this translation was produced. Used to rescale boxes on cache hit. */
    val bitmapWidth: Int = 0,
    /** Height of the Bitmap used when this translation was produced. Used to rescale boxes on cache hit. */
    val bitmapHeight: Int = 0,
    val modelNumber: Int? = null,
    val fallbackType: String? = null,
    /** Untouched raw reply from the model (in-memory only, not persisted to disk cache). */
    val rawModelResponse: String? = null,
    /** Coordinate scale detected while parsing boxes (e.g. "0..1000", "pixels", "ocr-rect"). */
    val coordScaleInfo: String? = null,
    val sentWidth: Int = 0,
    val sentHeight: Int = 0,
) {
    companion object {
        const val FALLBACK_OTHER_AI = "other_ai"
        const val FALLBACK_OCR = "ocr"
        const val FALLBACK_GEMINI = "gemini"
    }
}
