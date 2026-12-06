package com.hippo.ehviewer.translator

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.system.measureTimeMillis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * A translation failure that keeps the untouched API reply, so the reader can
 * show exactly what the server or the model answered instead of a fixed text.
 */
class TranslationFailure(
    message: String,
    val rawResponse: String,
) : Exception(message)

object PageTranslator {
    /**
     * Round-robin cursor over the API keys. Each request starts on the key after
     * the previous one, so two pages running at the same time never share a key.
     */
    private val keyCursor = AtomicInteger(0)
    private val activeGeminiKeyIndex = AtomicInteger(0)
    private val activeOthersKeyIndex = AtomicInteger(0)

    fun resetActiveKeys() {
        activeGeminiKeyIndex.set(0)
        activeOthersKeyIndex.set(0)
    }

    /**
     * One slot per API key. The keys split the pages between them instead of
     * standing by as a backup, so five keys translate five pages at once.
     */
    private val slotLock = Any()
    private var slotCount = 0
    private var slots = Semaphore(1)
    private val annotationSlots = Semaphore(2)

    private fun slotsFor(keys: Int): Semaphore = synchronized(slotLock) {
        val wanted = keys.coerceAtLeast(1)
        if (wanted != slotCount) {
            slotCount = wanted
            slots = Semaphore(wanted)
        }
        slots
    }

    /** Reported before each expensive step so the UI can show what is running. */
    enum class Phase { VISION, }

    private const val VISION_JPEG_QUALITY = 100
    private const val GEMINI_READ_TIMEOUT_MS = 15_000
    private const val GEMINI_VISION_READ_TIMEOUT_MS = 60_000
    private const val MAX_EXTRA_BUBBLES = 4

    /**
     * The full answer allowance of the model (reasoning included). Asking for
     * all of it means a page is never cut short, so no second request is needed
     * to finish a reply that ran out of room.
     */
    private const val MAX_OUTPUT_TOKENS = 65_536

    /** Older models cap the answer lower; a rejected limit falls back to this. */
    private const val FALLBACK_OUTPUT_TOKENS = 8_192

    /** A long sentence marked as SFX is a model slip: draw it as a normal balloon. */
    private const val MAX_SFX_LENGTH = 24

    suspend fun translatePage(
        pageIndex: Int,
        bitmap: Bitmap,
        sourceLang: String = "Japanese",
        secondarySourceLangs: String = "",
        targetLang: String = "English",
        systemPrompt: String = TranslatorSettings.DEFAULT_SYSTEM_PROMPT,
        userPrompt: String = "",
        geminiApiKeys: List<String> = emptyList(),
        geminiModel: String = TranslatorSettings.DEFAULT_GEMINI_MODEL,
        thinkingLevel: String = TranslatorSettings.THINKING_MINIMAL,
        othersAiUseAsMain: Boolean = false,
        othersAiAllowModelFallback: Boolean = true,
        othersAiModels: List<String> = emptyList(),
        geminiUseAsFallback: Boolean = false,
        othersAiUseAsFallback: Boolean = false,
        othersAiBaseUrl: String = "",
        othersAiApiKeys: List<String> = emptyList(),
        othersAiModel: String = "",
        othersAiThinkingLevel: String = TranslatorSettings.THINKING_MINIMAL,
        othersAiSystemPrompt: String = TranslatorSettings.DEFAULT_SYSTEM_PROMPT,
        othersAiUserPrompt: String = "",
        ocrFallbackEnabled: Boolean = false,
        ocrUseOthersAiForRejectedText: Boolean = false,
        ocrSystemPrompt: String = TranslatorSettings.DEFAULT_OCR_SYSTEM_PROMPT,
        ocrUserPrompt: String = "",
        singleApiBatch: Boolean = false,
        batchSize: Int = 3,
        useCoordinateRuler: Boolean = false,
        onPhase: (Phase) -> Unit = {},
    ): PageTranslation = withContext(Dispatchers.Default) {
        val effectiveOthersModel = othersAiModel.ifBlank { othersAiModels.firstOrNull().orEmpty() }
        val canUseOthersAi = othersAiBaseUrl.isNotBlank() &&
            othersAiApiKeys.isNotEmpty() &&
            (othersAiModels.isNotEmpty() || effectiveOthersModel.isNotBlank())
        val canUseGemini = geminiApiKeys.isNotEmpty()

        if (othersAiUseAsMain) {
            if (!canUseOthersAi && !(geminiUseAsFallback && canUseGemini)) {
                error("No API keys configured for Others AI: add them in Translation settings.")
            }
        } else {
            val canUseOthersAiFallback = othersAiUseAsFallback && canUseOthersAi
            if (!canUseGemini && !canUseOthersAiFallback) {
                error("No Gemini API key: add one in the translation settings.")
            }
        }

        var bubbles: List<TranslatedBubble> = emptyList()
        var finalVisionResult: VisionResult? = null
        var engineUsed = if (othersAiUseAsMain) "Others AI ($effectiveOthersModel)" else "Gemini"
        var ocrTimeMs = 0L

        suspend fun readPage(): VisionResult = translateWithGeminiVision(
            bitmap = bitmap,
            sourceLang = sourceLang,
            secondarySourceLangs = secondarySourceLangs,
            targetLang = targetLang,
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            apiKeys = geminiApiKeys,
            model = geminiModel,
            thinkingLevel = thinkingLevel,
            singleApiBatch = singleApiBatch,
            batchSize = batchSize,
            useCoordinateRuler = useCoordinateRuler,
        )

        var fallbackType: String? = null
        var resolvedModelNumber: Int? = null

        suspend fun runOcrFallback(textWithOthersAiFirst: Boolean): VisionResult {
            fallbackType = PageTranslation.FALLBACK_OCR
            val ocrStart = System.currentTimeMillis()
            val ocrBlocks = OcrManager.extractTextBlocks(bitmap)
            ocrTimeMs = System.currentTimeMillis() - ocrStart
            if (ocrBlocks.isEmpty()) {
                engineUsed = "Google OCR (No text)"
                return VisionResult(emptyList())
            }
            var translatedTexts: List<String>? = null
            var ocrRawReply = ""
            var textEngine = if (textWithOthersAiFirst) "Others AI Text ($effectiveOthersModel)" else "Gemini Text"

            if (textWithOthersAiFirst) {
                try {
                    val othersTexts = translateOcrTextsWithOthersAi(
                        blocks = ocrBlocks,
                        sourceLang = sourceLang,
                        secondarySourceLangs = secondarySourceLangs,
                        targetLang = targetLang,
                        systemPrompt = ocrSystemPrompt,
                        userPrompt = ocrUserPrompt,
                        baseUrl = othersAiBaseUrl,
                        apiKeys = othersAiApiKeys,
                        model = effectiveOthersModel,
                        thinkingLevel = othersAiThinkingLevel,
                        singleApiBatch = singleApiBatch,
                        batchSize = batchSize,
                        onRawResponse = { ocrRawReply = it },
                    )
                    if (ocrUseOthersAiForRejectedText && canUseGemini &&
                        othersTexts.isNotEmpty() && othersTexts.all { isReject(it) }
                    ) {
                        translatedTexts = translateOcrTextsWithGemini(
                            blocks = ocrBlocks,
                            sourceLang = sourceLang,
                            secondarySourceLangs = secondarySourceLangs,
                            targetLang = targetLang,
                            systemPrompt = ocrSystemPrompt,
                            userPrompt = ocrUserPrompt,
                            apiKeys = geminiApiKeys,
                            model = geminiModel,
                            thinkingLevel = thinkingLevel,
                            singleApiBatch = singleApiBatch,
                            batchSize = batchSize,
                            onRawResponse = { ocrRawReply = it },
                        )
                        textEngine = "Gemini Text"
                    } else {
                        translatedTexts = othersTexts
                    }
                } catch (textEx: Exception) {
                    if (ocrUseOthersAiForRejectedText && canUseGemini) {
                        translatedTexts = translateOcrTextsWithGemini(
                            blocks = ocrBlocks,
                            sourceLang = sourceLang,
                            secondarySourceLangs = secondarySourceLangs,
                            targetLang = targetLang,
                            systemPrompt = ocrSystemPrompt,
                            userPrompt = ocrUserPrompt,
                            apiKeys = geminiApiKeys,
                            model = geminiModel,
                            thinkingLevel = thinkingLevel,
                            singleApiBatch = singleApiBatch,
                            batchSize = batchSize,
                            onRawResponse = { ocrRawReply = it },
                        )
                        textEngine = "Gemini Text"
                    } else {
                        throw textEx
                    }
                }
            } else {
                try {
                    val geminiTexts = translateOcrTextsWithGemini(
                        blocks = ocrBlocks,
                        sourceLang = sourceLang,
                        secondarySourceLangs = secondarySourceLangs,
                        targetLang = targetLang,
                        systemPrompt = ocrSystemPrompt,
                        userPrompt = ocrUserPrompt,
                        apiKeys = geminiApiKeys,
                        model = geminiModel,
                        thinkingLevel = thinkingLevel,
                        singleApiBatch = singleApiBatch,
                        batchSize = batchSize,
                        onRawResponse = { ocrRawReply = it },
                    )
                    if (ocrUseOthersAiForRejectedText && canUseOthersAi &&
                        geminiTexts.isNotEmpty() && geminiTexts.all { isReject(it) }
                    ) {
                        translatedTexts = translateOcrTextsWithOthersAi(
                            blocks = ocrBlocks,
                            sourceLang = sourceLang,
                            secondarySourceLangs = secondarySourceLangs,
                            targetLang = targetLang,
                            systemPrompt = ocrSystemPrompt,
                            userPrompt = ocrUserPrompt,
                            baseUrl = othersAiBaseUrl,
                            apiKeys = othersAiApiKeys,
                            model = effectiveOthersModel,
                            thinkingLevel = othersAiThinkingLevel,
                            singleApiBatch = singleApiBatch,
                            batchSize = batchSize,
                            onRawResponse = { ocrRawReply = it },
                        )
                        textEngine = "Others AI Text ($effectiveOthersModel)"
                    } else {
                        translatedTexts = geminiTexts
                    }
                } catch (textEx: Exception) {
                    if (ocrUseOthersAiForRejectedText && canUseOthersAi) {
                        translatedTexts = translateOcrTextsWithOthersAi(
                            blocks = ocrBlocks,
                            sourceLang = sourceLang,
                            secondarySourceLangs = secondarySourceLangs,
                            targetLang = targetLang,
                            systemPrompt = ocrSystemPrompt,
                            userPrompt = ocrUserPrompt,
                            baseUrl = othersAiBaseUrl,
                            apiKeys = othersAiApiKeys,
                            model = effectiveOthersModel,
                            thinkingLevel = othersAiThinkingLevel,
                            singleApiBatch = singleApiBatch,
                            batchSize = batchSize,
                            onRawResponse = { ocrRawReply = it },
                        )
                        textEngine = "Others AI Text ($effectiveOthersModel)"
                    } else {
                        throw textEx
                    }
                }
            }

            val bubblesList = mutableListOf<TranslatedBubble>()
            for (i in ocrBlocks.indices) {
                val block = ocrBlocks[i]
                val trans = translatedTexts?.getOrNull(i).orEmpty()
                if (trans.isBlank() || isReject(trans)) continue
                val clipped = Rect(block.boundingBox).apply {
                    left = left.coerceIn(0, bitmap.width)
                    top = top.coerceIn(0, bitmap.height)
                    right = right.coerceIn(0, bitmap.width)
                    bottom = bottom.coerceIn(0, bitmap.height)
                }
                if (clipped.width() < 4 || clipped.height() < 4) continue
                bubblesList += TranslatedBubble(
                    id = bubblesList.size,
                    originalText = block.text,
                    translatedText = cleanMangaText(trans),
                    boundingBox = clipped,
                    exactBox = true,
                    rawBox = "ocr:[${block.boundingBox.left},${block.boundingBox.top},${block.boundingBox.right},${block.boundingBox.bottom}]",
                )
            }
            engineUsed = "Google OCR + $textEngine"
            return VisionResult(
                bubbles = bubblesList,
                rawResponse = "OCR payload:\n${buildOcrPayloadJson(ocrBlocks)}\n\nModel reply:\n$ocrRawReply",
                coordScaleInfo = "ocr-rect",
                sentWidth = bitmap.width,
                sentHeight = bitmap.height,
            )
        }

        val transTime = measureTimeMillis {
            onPhase(Phase.VISION)
            val result = if (othersAiUseAsMain) {
                val modelsToTry = if (othersAiAllowModelFallback && othersAiModels.isNotEmpty()) {
                    othersAiModels
                } else if (effectiveOthersModel.isNotBlank()) {
                    listOf(effectiveOthersModel)
                } else {
                    emptyList()
                }

                var successResult: VisionResult? = null
                var lastOthersException: Exception? = null

                for ((idx, modelCandidate) in modelsToTry.withIndex()) {
                    try {
                        val openAiRes = translateWithOpenAiVision(
                            bitmap = bitmap,
                            sourceLang = sourceLang,
                            secondarySourceLangs = secondarySourceLangs,
                            targetLang = targetLang,
                            systemPrompt = othersAiSystemPrompt,
                            userPrompt = othersAiUserPrompt,
                            baseUrl = othersAiBaseUrl,
                            apiKeys = othersAiApiKeys,
                            model = modelCandidate,
                            thinkingLevel = othersAiThinkingLevel,
                            singleApiBatch = singleApiBatch,
                            batchSize = batchSize,
                            useCoordinateRuler = useCoordinateRuler,
                        )
                        val num = if (othersAiModels.isNotEmpty()) {
                            val found = othersAiModels.indexOf(modelCandidate)
                            if (found >= 0) found + 1 else idx + 1
                        } else {
                            1
                        }
                        resolvedModelNumber = num
                        engineUsed = "Others AI #$num ($modelCandidate)"
                        successResult = openAiRes
                        break
                    } catch (e: Exception) {
                        lastOthersException = e
                    }
                }

                if (successResult != null) {
                    successResult
                } else {
                    resolvedModelNumber = null
                    if (geminiUseAsFallback && canUseGemini) {
                        try {
                            val geminiResult = readPage()
                            engineUsed = "Gemini (${geminiModel.removePrefix("gemini-")})"
                            fallbackType = PageTranslation.FALLBACK_GEMINI
                            geminiResult
                        } catch (geminiEx: Exception) {
                            if (ocrFallbackEnabled && OcrManager.isModelAvailable()) {
                                runOcrFallback(textWithOthersAiFirst = true)
                            } else {
                                throw geminiEx
                            }
                        }
                    } else if (ocrFallbackEnabled && OcrManager.isModelAvailable()) {
                        runOcrFallback(textWithOthersAiFirst = true)
                    } else {
                        throw lastOthersException ?: TranslationFailure("No models available for Others AI", "")
                    }
                }
            } else if (geminiApiKeys.isNotEmpty()) {
                try {
                    val geminiResult = readPage()
                    engineUsed = "Gemini (${geminiModel.removePrefix("gemini-")})"
                    geminiResult
                } catch (e: Exception) {
                    val canUseFallback = othersAiUseAsFallback && canUseOthersAi
                    if (isGeminiImageRejected(e)) {
                        if (ocrFallbackEnabled && OcrManager.isModelAvailable()) {
                            runOcrFallback(textWithOthersAiFirst = false)
                        } else if (canUseFallback) {
                            fallbackType = PageTranslation.FALLBACK_OTHER_AI
                            val fallbackResult = translateWithOpenAiVision(
                                bitmap = bitmap,
                                sourceLang = sourceLang,
                                secondarySourceLangs = secondarySourceLangs,
                                targetLang = targetLang,
                                systemPrompt = othersAiSystemPrompt,
                                userPrompt = othersAiUserPrompt,
                                baseUrl = othersAiBaseUrl,
                                apiKeys = othersAiApiKeys,
                                model = effectiveOthersModel,
                                thinkingLevel = othersAiThinkingLevel,
                                singleApiBatch = singleApiBatch,
                                batchSize = batchSize,
                                useCoordinateRuler = useCoordinateRuler,
                            )
                            engineUsed = "Others AI ($effectiveOthersModel)"
                            fallbackResult
                        } else {
                            throw e
                        }
                    } else if (canUseFallback) {
                        fallbackType = PageTranslation.FALLBACK_OTHER_AI
                        val fallbackResult = translateWithOpenAiVision(
                            bitmap = bitmap,
                            sourceLang = sourceLang,
                            secondarySourceLangs = secondarySourceLangs,
                            targetLang = targetLang,
                            systemPrompt = othersAiSystemPrompt,
                            userPrompt = othersAiUserPrompt,
                            baseUrl = othersAiBaseUrl,
                            apiKeys = othersAiApiKeys,
                            model = effectiveOthersModel,
                            thinkingLevel = othersAiThinkingLevel,
                            singleApiBatch = singleApiBatch,
                            batchSize = batchSize,
                            useCoordinateRuler = useCoordinateRuler,
                        )
                        engineUsed = "Others AI ($effectiveOthersModel)"
                        fallbackResult
                    } else {
                        throw e
                    }
                }
            } else {
                val fallbackResult = translateWithOpenAiVision(
                    bitmap = bitmap,
                    sourceLang = sourceLang,
                    secondarySourceLangs = secondarySourceLangs,
                    targetLang = targetLang,
                    systemPrompt = othersAiSystemPrompt,
                    userPrompt = othersAiUserPrompt,
                    baseUrl = othersAiBaseUrl,
                    apiKeys = othersAiApiKeys,
                    model = effectiveOthersModel,
                    thinkingLevel = othersAiThinkingLevel,
                    singleApiBatch = singleApiBatch,
                    batchSize = batchSize,
                    useCoordinateRuler = useCoordinateRuler,
                )
                engineUsed = "Others AI ($effectiveOthersModel)"
                fallbackResult
            }
            bubbles = result.bubbles
            finalVisionResult = result
        }

        PageTranslation(
            pageIndex = pageIndex,
            bubbles = bubbles,
            ocrDurationMs = ocrTimeMs,
            translateDurationMs = transTime,
            totalDurationMs = transTime,
            engineName = engineUsed,
            bitmapWidth = bitmap.width,
            bitmapHeight = bitmap.height,
            modelNumber = resolvedModelNumber,
            fallbackType = fallbackType,
            rawModelResponse = finalVisionResult?.rawResponse,
            coordScaleInfo = finalVisionResult?.coordScaleInfo,
            sentWidth = finalVisionResult?.sentWidth ?: bitmap.width,
            sentHeight = finalVisionResult?.sentHeight ?: bitmap.height,
        )
    }

    private fun cleanMangaText(text: String): String = text
        .replace("\\n", " ")
        .replace("\\r", " ")
        .replace(Regex("[\\r\\n]+"), " ")
        .replace(Regex("([¿¡])\\s+"), "$1")
        .replace(Regex("\\s+([!?,.:;])"), "$1")
        .replace(Regex("\\s+"), " ")
        .trim()

    /**
     * The model is told to answer "REJECT" for a balloon it cannot read. Such
     * balloons are dropped instead of being drawn with unreadable glyphs.
     */
    private fun isReject(text: String): Boolean {
        val normalized = text.trim().trim('"', '\'', '[', ']', '.', '!', ':', ' ')
        if (normalized.equals("REJECT", ignoreCase = true)) return true
        // Tolerate "REJECT: reason" and similar qualifiers.
        return normalized.startsWith("REJECT", ignoreCase = true) &&
            normalized.length > 6 &&
            !normalized[6].isLetterOrDigit()
    }

    /** A reasoning model answers slower; the socket must wait for it. */
    private fun readTimeoutFor(thinkingLevel: String, baseMs: Int): Int = when (thinkingLevel) {
        TranslatorSettings.THINKING_HIGH -> maxOf(baseMs, 180_000)
        TranslatorSettings.THINKING_MEDIUM -> maxOf(baseMs, 120_000)
        TranslatorSettings.THINKING_LOW -> maxOf(baseMs, 90_000)
        else -> baseMs
    }

    /**
     * Requests the reasoning budget chosen in the settings. The REST API spells
     * the levels in upper case; older models answer 400 to an unknown field and
     * [postGemini] retries the same key without it.
     */
    private fun JSONObject.putThinkingConfig(level: String) {
        put(
            "thinkingConfig",
            JSONObject().apply { put("thinkingLevel", level.uppercase()) },
        )
    }

    private fun postGemini(
        apiKeys: List<String>,
        model: String,
        request: JSONObject,
        readTimeoutMs: Int,
        singleApiBatch: Boolean = false,
    ): JSONObject {
        if (apiKeys.isEmpty()) error("No API keys available")

        var lastError: Exception? = null
        val totalKeys = apiKeys.size
        val generationConfig = request.optJSONObject("generationConfig")
        // Older models reject thinkingConfig as an unknown field. Retry the
        // same key once without it instead of failing the whole page.
        var retriedWithoutThinking = generationConfig?.has("thinkingConfig") != true
        // A model with a smaller cap rejects the full allowance; the same key is
        // asked once more with a limit it accepts instead of failing the page.
        var retriedSmallerOutput = false
        val askedOutputTokens = generationConfig?.optInt("maxOutputTokens", 0) ?: 0

        val startKey = if (singleApiBatch) {
            activeGeminiKeyIndex.get().mod(totalKeys)
        } else {
            keyCursor.getAndIncrement().mod(totalKeys)
        }
        var attempt = 0
        while (attempt < totalKeys) {
            val keyIndex = (startKey + attempt).mod(totalKeys)
            val urlString = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=${apiKeys[keyIndex]}"
            val conn = (URI.create(urlString).toURL().openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json")
                connectTimeout = 15_000
                readTimeout = readTimeoutMs
                doOutput = true
            }

            try {
                conn.outputStream.use { os ->
                    os.write(request.toString().toByteArray(Charsets.UTF_8))
                }

                val responseCode = conn.responseCode
                if (responseCode == 200) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    return JSONObject(body)
                }

                val errorText = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                // Keep the body verbatim: the reader shows it as the reason.
                lastError = TranslationFailure(
                    message = "Gemini API ($responseCode)",
                    rawResponse = errorText.ifBlank { "HTTP $responseCode" },
                )
                if (responseCode == 400 && !retriedWithoutThinking &&
                    errorText.contains("thinking", ignoreCase = true)
                ) {
                    retriedWithoutThinking = true
                    generationConfig?.remove("thinkingConfig")
                    // Same key, same attempt, smaller request.
                    continue
                }
                if (responseCode == 400 && !retriedSmallerOutput &&
                    askedOutputTokens > FALLBACK_OUTPUT_TOKENS &&
                    errorText.replace("_", "").contains("maxoutputtokens", ignoreCase = true)
                ) {
                    retriedSmallerOutput = true
                    generationConfig?.put("maxOutputTokens", FALLBACK_OUTPUT_TOKENS)
                    continue
                }
                if (singleApiBatch) {
                    activeGeminiKeyIndex.compareAndSet(keyIndex, (keyIndex + 1).mod(totalKeys))
                }
                // A malformed request or an unknown model fails the same way
                // with every key: don't burn the timeout once per key.
                if (responseCode in 400..499 && responseCode != 429) break
            } catch (e: Exception) {
                lastError = e
                if (singleApiBatch) {
                    activeGeminiKeyIndex.compareAndSet(keyIndex, (keyIndex + 1).mod(totalKeys))
                }
            } finally {
                conn.disconnect()
            }
            attempt++
        }

        throw lastError ?: TranslationFailure(
            message = "Gemini API request failed",
            rawResponse = "No response from the API",
        )
    }

    /** The user's extra instructions, formatted and trimmed; empty when unset. */
    private fun formatUserPrompt(
        userPrompt: String,
        sourceLang: String,
        secondarySourceLangs: String,
        targetLang: String,
    ): String = if (userPrompt.isBlank()) {
        ""
    } else {
        TranslatorSettings.formatGeminiPrompt(
            template = userPrompt,
            sourceLang = sourceLang,
            targetLang = targetLang,
            secondarySourceLangs = secondarySourceLangs,
            appendSecondaryIfMissing = false,
        ).trim()
    }

    /** The translator's rules travel outside the conversation, as the system prompt. */
    private fun systemInstruction(
        systemPrompt: String,
        sourceLang: String,
        secondarySourceLangs: String,
        targetLang: String,
    ): JSONObject = JSONObject().apply {
        val text = TranslatorSettings.formatGeminiPrompt(
            template = systemPrompt,
            sourceLang = sourceLang,
            targetLang = targetLang,
            secondarySourceLangs = secondarySourceLangs,
            appendSecondaryIfMissing = true,
        )
        put(
            "parts",
            JSONArray().apply {
                put(JSONObject().apply { put("text", text) })
            },
        )
    }

    private fun candidateText(root: JSONObject): String {
        val blockReason = root.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
        if (blockReason.isNotBlank()) {
            throw TranslationFailure("Gemini blocked the image", root.toString())
        }

        val candidate = root.optJSONArray("candidates")?.optJSONObject(0)
            ?: throw TranslationFailure("Gemini returned no answer", root.toString())
        val parts = candidate.optJSONObject("content")?.optJSONArray("parts")
            ?: throw TranslationFailure("Gemini returned an empty answer", root.toString())

        val builder = StringBuilder()
        for (i in 0 until parts.length()) {
            parts.optJSONObject(i)?.optString("text")?.let(builder::append)
        }

        val text = builder.toString().trim()
        if (text.isEmpty()) {
            // The raw reply carries the finishReason (SAFETY, RECITATION, ...).
            throw TranslationFailure("Gemini returned an empty answer", root.toString())
        }
        return text
    }

    private class VisionResult(
        val bubbles: List<TranslatedBubble>,
        val rawResponse: String? = null,
        val coordScaleInfo: String? = null,
        val sentWidth: Int = 0,
        val sentHeight: Int = 0,
    )

    private class VisionEntry(
        val source: String?,
        val translated: String,
        val rect: Rect?,
        val isSfx: Boolean = false,
        val fromExtra: Boolean = false,
        val rawBox: String? = null,
    )

    private data class EncodedVisionImage(
        val base64: String,
        val sentWidth: Int,
        val sentHeight: Int,
    )

    private data class RawBox(val y1: Float, val x1: Float, val y2: Float, val x2: Float) {
        fun format(): String = if (maxOf(y1, x1, y2, x2) <= 1.05f) {
            "[%.3f,%.3f,%.3f,%.3f]".format(y1, x1, y2, x2)
        } else {
            "[${y1.roundToInt()},${x1.roundToInt()},${y2.roundToInt()},${x2.roundToInt()}]"
        }
    }

    /** One complete `{…}` of a model answer, with where it sits in the reply. */
    private class ReplyEntry(val start: Int, val end: Int, val value: JSONObject)

    private fun JSONObject.extractRawBox(): RawBox? {
        val arr = optJSONArray("box") ?: optJSONArray("box_2d") ?: optJSONArray("bbox") ?: return null
        if (arr.length() < 4) return null
        val v0 = arr.optDouble(0, Double.NaN).toFloat()
        val v1 = arr.optDouble(1, Double.NaN).toFloat()
        val v2 = arr.optDouble(2, Double.NaN).toFloat()
        val v3 = arr.optDouble(3, Double.NaN).toFloat()
        if (v0.isNaN() || v1.isNaN() || v2.isNaN() || v3.isNaN()) return null
        return RawBox(y1 = v0, x1 = v1, y2 = v2, x2 = v3)
    }

    private fun detectCoordinateScale(
        rawBoxes: List<RawBox>,
        sentWidth: Int,
        sentHeight: Int,
    ): Pair<Float, Float> {
        if (rawBoxes.isEmpty()) return 1000f to 1000f
        var maxX = 0f
        var maxY = 0f
        for (b in rawBoxes) {
            maxX = maxOf(maxX, b.x1, b.x2)
            maxY = maxOf(maxY, b.y1, b.y2)
        }
        val maxGlobal = maxOf(maxX, maxY)
        val looksLikePixels = (maxX > 1100f && sentWidth > 1100) || (maxY > 1100f && sentHeight > 1100)
        return when {
            maxGlobal <= 1.05f -> 1f to 1f
            looksLikePixels -> sentWidth.coerceAtLeast(1).toFloat() to sentHeight.coerceAtLeast(1).toFloat()
            else -> 1000f to 1000f
        }
    }

    private fun RawBox.toPixelRect(
        scaleX: Float,
        scaleY: Float,
        bitmapWidth: Int,
        bitmapHeight: Int,
    ): Rect? {
        val normX1 = (minOf(x1, x2) / scaleX).coerceIn(0f, 1f)
        val normY1 = (minOf(y1, y2) / scaleY).coerceIn(0f, 1f)
        val normX2 = (maxOf(x1, x2) / scaleX).coerceIn(0f, 1f)
        val normY2 = (maxOf(y1, y2) / scaleY).coerceIn(0f, 1f)
        val left = (normX1 * bitmapWidth).roundToInt().coerceIn(0, bitmapWidth)
        val top = (normY1 * bitmapHeight).roundToInt().coerceIn(0, bitmapHeight)
        val right = (normX2 * bitmapWidth).roundToInt().coerceIn(0, bitmapWidth)
        val bottom = (normY2 * bitmapHeight).roundToInt().coerceIn(0, bitmapHeight)
        if (right <= left || bottom <= top) return null
        return Rect(left, top, right, bottom)
    }

    /**
     * Waits for a free key before touching the page. Every key works on one page
     * at a time, so the pages the reader queues translate in parallel, one per
     * key, and no request competes with another for the same quota.
     */
    private suspend fun translateWithGeminiVision(
        bitmap: Bitmap,
        sourceLang: String,
        secondarySourceLangs: String = "",
        targetLang: String,
        systemPrompt: String,
        userPrompt: String = "",
        apiKeys: List<String>,
        model: String,
        thinkingLevel: String,
        singleApiBatch: Boolean = false,
        batchSize: Int = 3,
        useCoordinateRuler: Boolean = false,
    ): VisionResult = slotsFor(if (singleApiBatch) batchSize else apiKeys.size).withPermit {
        translateWithGeminiVisionOnKey(
            bitmap = bitmap,
            sourceLang = sourceLang,
            secondarySourceLangs = secondarySourceLangs,
            targetLang = targetLang,
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            apiKeys = apiKeys,
            model = model,
            thinkingLevel = thinkingLevel,
            singleApiBatch = singleApiBatch,
            useCoordinateRuler = useCoordinateRuler,
        )
    }

    /**
     * Sends the whole page to the vision model, which reads the text, measures
     * every balloon and letters the translation in a single call.
     */
    private suspend fun translateWithGeminiVisionOnKey(
        bitmap: Bitmap,
        sourceLang: String,
        secondarySourceLangs: String = "",
        targetLang: String,
        systemPrompt: String,
        userPrompt: String = "",
        apiKeys: List<String>,
        model: String,
        thinkingLevel: String,
        singleApiBatch: Boolean = false,
        useCoordinateRuler: Boolean = false,
    ): VisionResult = withContext(Dispatchers.IO) {
        val encodedImage = encodeVisionImage(bitmap, useCoordinateRuler)
        val imageBase64 = encodedImage.base64

        suspend fun callModel(): JSONObject {
            val requestJson = JSONObject().apply {
                val parts = JSONArray().apply {
                    // The page is the user turn: the image, then any extra instructions.
                    put(
                        JSONObject().apply {
                            put(
                                "inline_data",
                                JSONObject().apply {
                                    put("mime_type", "image/jpeg")
                                    put("data", imageBase64)
                                },
                            )
                        },
                    )
                    formatUserPrompt(userPrompt, sourceLang, secondarySourceLangs, targetLang)
                        .takeIf { it.isNotEmpty() }
                        ?.let { extra ->
                            put(JSONObject().apply { put("text", extra) })
                        }
                }
                put(
                    "contents",
                    JSONArray().apply {
                        put(
                            JSONObject().apply {
                                put("role", "user")
                                put("parts", parts)
                            },
                        )
                    },
                )
                val defaultPrompt = if (useCoordinateRuler) {
                    TranslatorSettings.DEFAULT_RULER_SYSTEM_PROMPT
                } else {
                    TranslatorSettings.DEFAULT_SYSTEM_PROMPT
                }
                val effectiveSystemPrompt = systemPrompt.ifBlank { defaultPrompt }
                put(
                    "systemInstruction",
                    systemInstruction(effectiveSystemPrompt, sourceLang, secondarySourceLangs, targetLang),
                )
                put(
                    "generationConfig",
                    JSONObject().apply {
                        put("temperature", 0.1)
                        put("responseMimeType", "application/json")
                        // Thinking is charged to this same limit, so the whole
                        // allowance is requested instead of a per-level share.
                        put("maxOutputTokens", MAX_OUTPUT_TOKENS)
                        putThinkingConfig(thinkingLevel)
                    },
                )
                put(
                    "safetySettings",
                    JSONArray().apply {
                        listOf(
                            "HARM_CATEGORY_HARASSMENT",
                            "HARM_CATEGORY_HATE_SPEECH",
                            "HARM_CATEGORY_SEXUALLY_EXPLICIT",
                            "HARM_CATEGORY_DANGEROUS_CONTENT",
                            "HARM_CATEGORY_CIVIC_INTEGRITY",
                        ).forEach { category ->
                            put(
                                JSONObject().apply {
                                    put("category", category)
                                    put("threshold", "BLOCK_NONE")
                                },
                            )
                        }
                    },
                )
            }
            return postGemini(
                apiKeys = apiKeys,
                model = model,
                request = requestJson,
                readTimeoutMs = readTimeoutFor(thinkingLevel, GEMINI_VISION_READ_TIMEOUT_MS),
                singleApiBatch = singleApiBatch,
            )
        }

        parseVisionResult(
            raw = candidateText(callModel()),
            width = bitmap.width,
            height = bitmap.height,
            maxExtras = MAX_EXTRA_BUBBLES * 2,
            sentWidth = encodedImage.sentWidth,
            sentHeight = encodedImage.sentHeight,
        )
    }

    internal fun buildOcrPayloadJson(blocks: List<OcrTextBlock>): String {
        val array = JSONArray()
        blocks.forEachIndexed { index, block ->
            val obj = JSONObject().apply {
                put("id", index)
                put("text", block.text)
                if (block.nearbyIndices.isNotEmpty()) {
                    put("nearby", JSONArray(block.nearbyIndices))
                }
            }
            array.put(obj)
        }
        return array.toString()
    }

    private suspend fun translateOcrTextsWithGemini(
        blocks: List<OcrTextBlock>,
        sourceLang: String,
        secondarySourceLangs: String = "",
        targetLang: String,
        systemPrompt: String,
        userPrompt: String,
        apiKeys: List<String>,
        model: String,
        thinkingLevel: String,
        singleApiBatch: Boolean = false,
        batchSize: Int = 3,
        onRawResponse: (String) -> Unit = {},
    ): List<String> = slotsFor(if (singleApiBatch) batchSize else apiKeys.size).withPermit {
        withContext(Dispatchers.IO) {
            val textsJson = buildOcrPayloadJson(blocks)
            val userPromptFormatted = formatUserPrompt(userPrompt, sourceLang, secondarySourceLangs, targetLang)
            val promptText = if (userPromptFormatted.isNotBlank()) {
                "$textsJson\n\nAdditional instructions:\n$userPromptFormatted"
            } else {
                textsJson
            }

            val requestJson = JSONObject().apply {
                put(
                    "contents",
                    JSONArray().apply {
                        put(
                            JSONObject().apply {
                                put("role", "user")
                                put(
                                    "parts",
                                    JSONArray().apply {
                                        put(JSONObject().apply { put("text", promptText) })
                                    },
                                )
                            },
                        )
                    },
                )
                val effectiveSystemPrompt = systemPrompt.ifBlank { TranslatorSettings.DEFAULT_OCR_SYSTEM_PROMPT }
                put(
                    "systemInstruction",
                    systemInstruction(effectiveSystemPrompt, sourceLang, secondarySourceLangs, targetLang),
                )
                put(
                    "generationConfig",
                    JSONObject().apply {
                        put("temperature", 0.1)
                        put("responseMimeType", "application/json")
                        put("maxOutputTokens", MAX_OUTPUT_TOKENS)
                        putThinkingConfig(thinkingLevel)
                    },
                )
                put(
                    "safetySettings",
                    JSONArray().apply {
                        listOf(
                            "HARM_CATEGORY_HARASSMENT",
                            "HARM_CATEGORY_HATE_SPEECH",
                            "HARM_CATEGORY_SEXUALLY_EXPLICIT",
                            "HARM_CATEGORY_DANGEROUS_CONTENT",
                            "HARM_CATEGORY_CIVIC_INTEGRITY",
                        ).forEach { category ->
                            put(
                                JSONObject().apply {
                                    put("category", category)
                                    put("threshold", "BLOCK_NONE")
                                },
                            )
                        }
                    },
                )
            }

            val responseJson = postGemini(
                apiKeys = apiKeys,
                model = model,
                request = requestJson,
                readTimeoutMs = readTimeoutFor(thinkingLevel, GEMINI_READ_TIMEOUT_MS),
                singleApiBatch = singleApiBatch,
            )
            val raw = candidateText(responseJson)
            onRawResponse(raw)
            parseOcrTranslations(raw, blocks.size)
        }
    }

    private suspend fun translateOcrTextsWithOthersAi(
        blocks: List<OcrTextBlock>,
        sourceLang: String,
        secondarySourceLangs: String = "",
        targetLang: String,
        systemPrompt: String,
        userPrompt: String,
        baseUrl: String,
        apiKeys: List<String>,
        model: String,
        thinkingLevel: String,
        singleApiBatch: Boolean = false,
        batchSize: Int = 3,
        onRawResponse: (String) -> Unit = {},
    ): List<String> = slotsFor(if (singleApiBatch) batchSize else apiKeys.size).withPermit {
        withContext(Dispatchers.IO) {
            val endpoint = resolveOpenAiEndpoint(baseUrl)
            val effectiveSystemPrompt = systemPrompt.ifBlank { TranslatorSettings.DEFAULT_OCR_SYSTEM_PROMPT }
            val formattedSysPrompt = TranslatorSettings.formatGeminiPrompt(
                template = effectiveSystemPrompt,
                sourceLang = sourceLang,
                targetLang = targetLang,
                secondarySourceLangs = secondarySourceLangs,
                appendSecondaryIfMissing = true,
            )
            val userPromptFormatted = formatUserPrompt(userPrompt, sourceLang, secondarySourceLangs, targetLang)
            val textsJson = buildOcrPayloadJson(blocks)
            val promptText = if (userPromptFormatted.isNotBlank()) {
                "$textsJson\n\nAdditional instructions:\n$userPromptFormatted"
            } else {
                textsJson
            }

            val requestJson = JSONObject().apply {
                put("model", model.trim())
                put(
                    "messages",
                    JSONArray().apply {
                        put(
                            JSONObject().apply {
                                put("role", "system")
                                put("content", formattedSysPrompt)
                            },
                        )
                        put(
                            JSONObject().apply {
                                put("role", "user")
                                put("content", promptText)
                            },
                        )
                    },
                )
                put("temperature", 0.1)
                put("max_tokens", 16384)
                when (thinkingLevel) {
                    TranslatorSettings.THINKING_LOW -> put("reasoning_effort", "low")
                    TranslatorSettings.THINKING_MEDIUM -> put("reasoning_effort", "medium")
                    TranslatorSettings.THINKING_HIGH -> put("reasoning_effort", "high")
                }
            }

            val responseJson = postOpenAi(
                endpoint = endpoint,
                apiKeys = apiKeys,
                request = requestJson,
                readTimeoutMs = readTimeoutFor(thinkingLevel, GEMINI_READ_TIMEOUT_MS),
                singleApiBatch = singleApiBatch,
            )
            val content = extractOpenAiContent(responseJson)
            onRawResponse(content)
            parseOcrTranslations(content, blocks.size)
        }
    }

    private fun parseOcrTranslations(raw: String, expectedCount: Int): List<String> {
        val text = stripCodeFences(raw).trim()
        val jsonArray = runCatching { JSONArray(text) }.getOrNull()
            ?: run {
                val start = text.indexOf('[')
                val end = text.lastIndexOf(']')
                if (start != -1 && end > start) {
                    runCatching { JSONArray(text.substring(start, end + 1)) }.getOrNull()
                } else {
                    null
                }
            }
            ?: run {
                runCatching {
                    val obj = JSONObject(text)
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val arr = obj.optJSONArray(keys.next())
                        if (arr != null) return@runCatching arr
                    }
                    null
                }.getOrNull()
            }
            ?: throw TranslationFailure("The model reply is not a valid JSON array", raw)

        val result = mutableListOf<String>()
        for (i in 0 until expectedCount) {
            val translated = if (i < jsonArray.length()) {
                cleanMangaText(jsonArray.optString(i, ""))
            } else {
                ""
            }
            result.add(translated)
        }
        return result
    }

    private suspend fun encodeVisionImage(
        bitmap: Bitmap,
        useCoordinateRuler: Boolean = false,
    ): EncodedVisionImage {
        val base64 = if (useCoordinateRuler) {
            annotationSlots.withPermit {
                val annotated = try {
                    annotateWithCoordinateRuler(bitmap)
                } catch (_: OutOfMemoryError) {
                    error("Not enough memory to prepare the image")
                }
                try {
                    compressBitmapToBase64(annotated)
                } finally {
                    annotated.recycle()
                }
            }
        } else {
            compressBitmapToBase64(bitmap)
        }
        return EncodedVisionImage(
            base64 = base64,
            sentWidth = bitmap.width,
            sentHeight = bitmap.height,
        )
    }

    private fun compressBitmapToBase64(bitmap: Bitmap): String = ByteArrayOutputStream().use { stream ->
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, VISION_JPEG_QUALITY, stream)) {
            error("No se pudo comprimir la imagen")
        }
        Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
    }

    private fun annotateWithCoordinateRuler(bitmap: Bitmap): Bitmap {
        val width = bitmap.width
        val height = bitmap.height
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        canvas.drawBitmap(bitmap, 0f, 0f, null)
        drawCoordinateRuler(canvas, width, height)
        return output
    }

    /**
     * Low-noise 0..1000 coordinate ruler: faint 100-unit hairlines, short 50-unit
     * edge ticks, and compact semi-transparent border labels so vision models can
     * anchor box_2d without cluttering speech bubbles or artwork.
     */
    private fun drawCoordinateRuler(canvas: Canvas, width: Int, height: Int) {
        val w = width.toFloat()
        val h = height.toFloat()
        val majorLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(1f, w / 1200f)
            color = 0x1F2962FF
        }
        for (value in 100..900 step 100) {
            val x = w * value / 1000f
            val y = h * value / 1000f
            canvas.drawLine(x, 0f, x, h, majorLine)
            canvas.drawLine(0f, y, w, y, majorLine)
        }

        val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(1f, w / 900f)
            color = 0x552962FF
        }
        val tickLen = max(6f, min(w, h) / 110f)
        for (value in 50..950 step 50) {
            val x = w * value / 1000f
            val y = h * value / 1000f
            canvas.drawLine(x, 0f, x, tickLen, tickPaint)
            canvas.drawLine(x, h - tickLen, x, h, tickPaint)
            canvas.drawLine(0f, y, tickLen, y, tickPaint)
            canvas.drawLine(w - tickLen, y, w, y, tickPaint)
        }

        val backing = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xAAFFFFFF.toInt() }
        val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xDD101010.toInt()
            textSize = max(9f, w / 95f)
            isFakeBoldText = true
        }
        val pad = label.textSize * 0.2f
        val boxHeight = label.textSize + pad * 2
        for (value in 100..900 step 100) {
            val text = value.toString()
            val boxWidth = label.measureText(text) + pad * 2
            val x = (w * value / 1000f - boxWidth / 2f).coerceIn(0f, (w - boxWidth).coerceAtLeast(0f))
            val y = (h * value / 1000f - boxHeight / 2f).coerceIn(0f, (h - boxHeight).coerceAtLeast(0f))
            drawRulerLabel(canvas, backing, label, text, x, 0f, boxWidth, boxHeight)
            drawRulerLabel(canvas, backing, label, text, 0f, y, boxWidth, boxHeight)
            if (value % 200 == 0) {
                drawRulerLabel(canvas, backing, label, text, x, h - boxHeight, boxWidth, boxHeight)
                drawRulerLabel(canvas, backing, label, text, w - boxWidth, y, boxWidth, boxHeight)
            }
        }
    }

    private fun drawRulerLabel(
        canvas: Canvas,
        backing: Paint,
        labelPaint: Paint,
        text: String,
        left: Float,
        top: Float,
        boxWidth: Float,
        boxHeight: Float,
    ) {
        canvas.drawRect(left, top, left + boxWidth, top + boxHeight, backing)
        val baseline = top + boxHeight / 2f - (labelPaint.ascent() + labelPaint.descent()) / 2f
        canvas.drawText(text, left + (boxWidth - labelPaint.measureText(text)) / 2f, baseline, labelPaint)
    }

    private fun parseVisionResult(
        raw: String,
        width: Int,
        height: Int,
        maxExtras: Int = MAX_EXTRA_BUBBLES,
        sentWidth: Int = width,
        sentHeight: Int = height,
    ): VisionResult {
        val root = readReply(raw)
        val entries = mutableListOf<VisionEntry>()

        // Pre-extract all raw boxes to auto-detect coordinate scale for this page.
        val rawBoxesByIndex = HashMap<Int, RawBox>()
        run {
            val arr = findVisionArray(root) ?: JSONArray()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                obj.extractRawBox()?.let { rawBoxesByIndex[i] = it }
            }
            val extrasArr = root.optJSONArray("extra") ?: root.optJSONArray("extras") ?: JSONArray()
            for (i in 0 until extrasArr.length()) {
                val obj = extrasArr.optJSONObject(i) ?: continue
                obj.extractRawBox()?.let { rawBoxesByIndex[-(i + 1)] = it }
            }
        }
        val (coordScaleX, coordScaleY) = detectCoordinateScale(
            rawBoxes = rawBoxesByIndex.values.toList(),
            sentWidth = sentWidth,
            sentHeight = sentHeight,
        )
        val coordScaleLabel = when {
            coordScaleX <= 1.05f && coordScaleY <= 1.05f -> "0..1"
            coordScaleX == 1000f && coordScaleY == 1000f -> "0..1000"
            else -> "pixels (${coordScaleX.roundToInt()}x${coordScaleY.roundToInt()})"
        }

        val extras = root.optJSONArray("extra") ?: root.optJSONArray("extras") ?: JSONArray()
        val bubbleArray = findVisionArray(root)
            ?: if (extras.length() == 0) {
                throw TranslationFailure("The model returned no bubbles", raw)
            } else {
                JSONArray()
            }
        for (i in 0 until bubbleArray.length()) {
            val item = bubbleArray.optJSONObject(i) ?: continue
            val translated = readText(item)
            if (translated.isBlank()) continue
            if (isReject(translated)) {
                // Explicit rejection: this balloon is never drawn.
                entries += VisionEntry(null, "", null)
                continue
            }
            val rawBox = rawBoxesByIndex[i]
            entries += VisionEntry(
                source = readSource(item),
                translated = translated,
                rect = rawBox?.toPixelRect(coordScaleX, coordScaleY, width, height)
                    ?: readNormalizedRect(item, width, height),
                isSfx = readSfx(item) && translated.trim().length <= MAX_SFX_LENGTH,
                rawBox = rawBox?.format(),
            )
        }

        var extraCount = 0
        for (i in 0 until extras.length()) {
            if (extraCount >= maxExtras) break
            val item = extras.optJSONObject(i) ?: continue
            val translated = readText(item)
            if (translated.isBlank() || isReject(translated)) continue
            val rawBox = rawBoxesByIndex[-(i + 1)]
            val rect = rawBox?.toPixelRect(coordScaleX, coordScaleY, width, height)
                ?: readNormalizedRect(item, width, height)
                ?: continue
            entries += VisionEntry(
                source = readSource(item),
                translated = translated,
                rect = rect,
                isSfx = readSfx(item) && translated.trim().length <= MAX_SFX_LENGTH,
                fromExtra = true,
                rawBox = rawBox?.format(),
            )
            extraCount++
        }

        val accepted = mutableListOf<Rect>()
        val bubbles = mutableListOf<TranslatedBubble>()

        for (entry in entries) {
            if (entry.translated.isBlank()) continue

            // The model measures every balloon itself; a rectangle that does not
            // look like one is dropped instead of landing on the artwork.
            val rect = entry.rect?.takeIf { it.isPlausibleBubble(width, height) } ?: continue
            val clipped = Rect(rect.left, rect.top, rect.right, rect.bottom).apply {
                left = left.coerceIn(0, width)
                top = top.coerceIn(0, height)
                right = right.coerceIn(0, width)
                bottom = bottom.coerceIn(0, height)
            }
            if (clipped.width() < 4 || clipped.height() < 4) continue
            // Only deduplicate extra (SFX/artwork) entries against already-accepted boxes.
            if (entry.fromExtra && accepted.any { it.overlapsMostly(clipped) }) continue

            accepted += clipped
            bubbles += TranslatedBubble(
                id = bubbles.size,
                originalText = entry.source?.takeIf { it.isNotBlank() }.orEmpty(),
                translatedText = cleanMangaText(entry.translated),
                boundingBox = clipped,
                isSfx = entry.isSfx,
                // The model measures the balloon interior itself, so the box is
                // used as-is and the text is centred inside it.
                exactBox = true,
                rawBox = entry.rawBox,
            )
        }

        if (bubbles.isEmpty()) {
            // Every entry was rejected, or the answer had none: that is a valid
            // answer for a page with no readable dialogue. It is never cached, and
            // the reader asks again a couple of times before accepting it, so a
            // page the lite model skipped is not left blank.
            return VisionResult(
                bubbles = emptyList(),
                rawResponse = raw,
                coordScaleInfo = coordScaleLabel,
                sentWidth = sentWidth,
                sentHeight = sentHeight,
            )
        }

        return VisionResult(
            bubbles = bubbles,
            rawResponse = raw,
            coordScaleInfo = coordScaleLabel,
            sentWidth = sentWidth,
            sentHeight = sentHeight,
        )
    }

    /** True when both rectangles cover most of the same area. */
    private fun Rect.overlapsMostly(other: Rect): Boolean {
        val overlapX = min(right, other.right) - max(left, other.left)
        val overlapY = min(bottom, other.bottom) - max(top, other.top)
        if (overlapX <= 0 || overlapY <= 0) return false
        val overlap = overlapX.toLong() * overlapY
        val smaller = min(width().toLong() * height(), other.width().toLong() * other.height())
            .coerceAtLeast(1L)
        return overlap * 10 >= smaller * 6
    }

    private fun Rect.isPlausibleBubble(pageWidth: Int, pageHeight: Int): Boolean {
        if (width() < pageWidth * 0.008f || height() < pageHeight * 0.008f) return false
        if (width().toFloat() * height() > pageWidth.toFloat() * pageHeight * 0.35f) return false
        val aspect = width().toFloat() / height()
        return aspect in 0.08f..12f
    }

    private fun findVisionArray(root: JSONObject): JSONArray? {
        val preferred = listOf("bubbles", "panels", "boxes", "results", "translations", "items")
        preferred.firstNotNullOfOrNull { root.optJSONArray(it) }?.let { return it }
        val keys = root.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            // "extra" is not a list of numbered balloons.
            if (key.equals("extra", ignoreCase = true) || key.equals("extras", ignoreCase = true)) continue
            val value = root.opt(key)
            if (value is JSONArray) return value
        }
        // A single balloon returned without the wrapper object.
        if (root.has("ids") || root.has("id")) return JSONArray().put(root)
        return null
    }

    private fun readText(item: JSONObject): String = listOf("text", "translated", "translation", "es")
        .firstNotNullOfOrNull { key -> item.optString(key).takeIf { it.isNotBlank() } }
        ?: ""

    private fun readSource(item: JSONObject): String? = listOf("source", "original", "原文")
        .firstNotNullOfOrNull { key -> item.optString(key).takeIf { it.isNotBlank() } }

    /** Onomatopoeia is lettered differently: small and sideways, with no balloon. */
    private fun readSfx(item: JSONObject): Boolean {
        val kind = item.optString("kind")
            .ifBlank { item.optString("type") }
            .trim()
            .lowercase()
        return kind == "sfx" || kind == "onomatopoeia" || kind == "sound" ||
            item.optBoolean("sfx", false)
    }

    private fun readNormalizedRect(item: JSONObject, width: Int, height: Int): Rect? {
        val array = item.optJSONArray("box") ?: item.optJSONArray("bbox")
        if (array != null) return readNormalizedRect(array, width, height)
        val box = item.optJSONObject("box") ?: item.optJSONObject("bbox") ?: return null
        return readNormalizedRect(
            JSONArray().apply {
                put(box.optDouble("ymin", Double.NaN))
                put(box.optDouble("xmin", Double.NaN))
                put(box.optDouble("ymax", Double.NaN))
                put(box.optDouble("xmax", Double.NaN))
            },
            width,
            height,
        )
    }

    /** Reads the normalised [ymin, xmin, ymax, xmax] rectangle a model returns. */
    private fun readNormalizedRect(array: JSONArray?, width: Int, height: Int): Rect? {
        if (array == null || array.length() < 4) return null
        val values = DoubleArray(4) { i -> array.optDouble(i, Double.NaN) }
        if (values.any { it.isNaN() }) return null

        fun px(value: Double, size: Int): Int = (value / 1000.0 * size).roundToInt().coerceIn(0, size)

        val top = px(min(values[0], values[2]), height)
        val bottom = px(max(values[0], values[2]), height)
        val left = px(min(values[1], values[3]), width)
        val right = px(max(values[1], values[3]), width)
        if (right - left < width * 0.01f || bottom - top < height * 0.01f) return null
        if (right - left > width * 0.95f && bottom - top > height * 0.95f) return null
        return Rect(left, top, right, bottom)
    }

    /**
     * Reads the answer into the `{"bubbles": […], "extra": […]}` wrapper the
     * rest of the parser expects.
     *
     * A lite model sometimes repeats a closing brace, wraps the list in an array
     * or gets its answer cut by the token limit. Slicing the text from the first
     * `{` to the last `}` turned any of those into a failed page, so the answer
     * is walked instead: every entry object that arrived complete is kept, the
     * unbalanced rest is dropped, and the entries are rebuilt in page order.
     */
    private fun readReply(raw: String): JSONObject {
        val text = stripCodeFences(raw)
        if (text.startsWith("{")) {
            runCatching { JSONObject(text) }.getOrNull()?.let { return it }
        } else {
            runCatching { JSONArray(text) }.getOrNull()?.let { return JSONObject().put("bubbles", it) }
        }

        val repaired = escapeControlCharsInsideStrings(text)
        val found = mutableListOf<ReplyEntry>()
        val open = ArrayDeque<Int>()
        var inString = false
        var escaped = false
        for (index in repaired.indices) {
            val ch = repaired[index]
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{' -> open.addLast(index)
                '}' -> open.removeLastOrNull()?.let { start ->
                    parseEntry(repaired.substring(start, index + 1))?.let { entry ->
                        found += ReplyEntry(start, index, entry)
                    }
                }
            }
        }
        if (found.isEmpty()) {
            // Nothing entry-shaped, but the wrapper may still be a complete JSON
            // object wrapped in prose: keep the old slice as a last resort.
            val start = text.indexOf('{')
            val end = text.lastIndexOf('}')
            if (start != -1 && end > start) {
                runCatching { JSONObject(text.substring(start, end + 1)) }.getOrNull()?.let { return it }
            }
            throw TranslationFailure("The model reply is not valid JSON", raw)
        }

        // An object that merely holds other entries (the wrapper, or a box object
        // the model nested) is not a balloon: only the innermost entries count.
        val entries = found.filter { entry ->
            found.none { other ->
                other !== entry && other.start > entry.start && other.end < entry.end
            }
        }

        val bubbles = JSONArray()
        val extras = JSONArray()
        for (entry in entries.map { it.value }) {
            if (readSfx(entry)) extras.put(entry) else bubbles.put(entry)
        }
        return JSONObject().apply {
            put("bubbles", bubbles)
            put("extra", extras)
        }
    }

    /** One `{…}` slice of the answer, or null when it is not a balloon entry. */
    private fun parseEntry(slice: String): JSONObject? {
        val cleaned = slice.replace(Regex(",\\s*([}\\]])"), "$1")
        val entry = runCatching { JSONObject(cleaned) }.getOrNull() ?: return null
        val hasBox = entry.has("box") || entry.has("box_2d") || entry.has("bbox") ||
            entry.has("ids") || entry.has("box_ids")
        if (!hasBox) return null
        val hasText = readText(entry).isNotBlank() || !readSource(entry).isNullOrBlank()
        return entry.takeIf { hasText }
    }

    private fun stripCodeFences(raw: String): String {
        var text = raw.trim()
        if (text.startsWith("```")) {
            text = text.substringAfter('\n', text)
            text = text.substringBeforeLast("```", text)
        }
        return text.trim()
    }

    /**
     * A raw newline or tab inside a string is enough to make the JSON unreadable.
     * The characters are escaped in place instead of failing the page.
     */
    private fun escapeControlCharsInsideStrings(text: String): String {
        val out = StringBuilder(text.length + 16)
        var inString = false
        var escaped = false
        for (ch in text) {
            if (!inString) {
                out.append(ch)
                if (ch == '"') inString = true
                continue
            }
            when {
                escaped -> {
                    out.append(ch)
                    escaped = false
                }
                ch == '\\' -> {
                    out.append(ch)
                    escaped = true
                }
                ch == '"' -> {
                    out.append(ch)
                    inString = false
                }
                ch == '\n' -> out.append("\\n")
                ch == '\r' -> out.append("\\r")
                ch == '\t' -> out.append("\\t")
                ch < ' ' -> out.append(' ')
                else -> out.append(ch)
            }
        }
        return out.toString()
    }

    private fun containsJapanese(str: String): Boolean = str.any { ch ->
        ch in '\u3040'..'\u309F' || ch in '\u30A0'..'\u30FF' || ch in '\u4E00'..'\u9FAF'
    }

    private fun isGeminiImageRejected(e: Exception): Boolean {
        val message = e.message.orEmpty()
        val raw = (e as? TranslationFailure)?.rawResponse.orEmpty()
        val combined = "$message $raw"
        return combined.contains("blocked", ignoreCase = true) ||
            combined.contains("SAFETY", ignoreCase = true) ||
            combined.contains("PROHIBITED_CONTENT", ignoreCase = true) ||
            combined.contains("blockReason", ignoreCase = true) ||
            combined.contains("IMAGE_SAFETY", ignoreCase = true) ||
            combined.contains("SPII", ignoreCase = true)
    }

    private suspend fun translateWithOpenAiVision(
        bitmap: Bitmap,
        sourceLang: String,
        secondarySourceLangs: String = "",
        targetLang: String,
        systemPrompt: String,
        userPrompt: String = "",
        baseUrl: String,
        apiKeys: List<String>,
        model: String,
        thinkingLevel: String,
        singleApiBatch: Boolean = false,
        batchSize: Int = 3,
        useCoordinateRuler: Boolean = false,
    ): VisionResult = slotsFor(if (singleApiBatch) batchSize else apiKeys.size).withPermit {
        withContext(Dispatchers.IO) {
            val encodedImage = encodeVisionImage(bitmap, useCoordinateRuler)
            val imageBase64 = encodedImage.base64

            val endpoint = resolveOpenAiEndpoint(baseUrl)
            val defaultPrompt = if (useCoordinateRuler) {
                TranslatorSettings.DEFAULT_RULER_SYSTEM_PROMPT
            } else {
                TranslatorSettings.DEFAULT_SYSTEM_PROMPT
            }
            val effectiveSystemPrompt = systemPrompt.ifBlank { defaultPrompt }
            val formattedSysPrompt = TranslatorSettings.formatGeminiPrompt(
                template = effectiveSystemPrompt,
                sourceLang = sourceLang,
                targetLang = targetLang,
                secondarySourceLangs = secondarySourceLangs,
                appendSecondaryIfMissing = true,
            )
            val userInstructionText = formatUserPrompt(userPrompt, sourceLang, secondarySourceLangs, targetLang)

            val userContentArray = JSONArray().apply {
                val textPrompt = if (userInstructionText.isNotBlank()) {
                    "Translate all manga text on this page.\nAdditional instructions: $userInstructionText"
                } else {
                    "Translate all manga text on this page."
                }
                put(
                    JSONObject().apply {
                        put("type", "text")
                        put("text", textPrompt)
                    },
                )
                put(
                    JSONObject().apply {
                        put("type", "image_url")
                        put(
                            "image_url",
                            JSONObject().apply {
                                put("url", "data:image/jpeg;base64,$imageBase64")
                            },
                        )
                    },
                )
            }

            val requestJson = JSONObject().apply {
                put("model", model.trim())
                put(
                    "messages",
                    JSONArray().apply {
                        put(
                            JSONObject().apply {
                                put("role", "system")
                                put("content", formattedSysPrompt)
                            },
                        )
                        put(
                            JSONObject().apply {
                                put("role", "user")
                                put("content", userContentArray)
                            },
                        )
                    },
                )
                put("temperature", 0.1)
                put("max_tokens", 16384)
                when (thinkingLevel) {
                    TranslatorSettings.THINKING_LOW -> put("reasoning_effort", "low")
                    TranslatorSettings.THINKING_MEDIUM -> put("reasoning_effort", "medium")
                    TranslatorSettings.THINKING_HIGH -> put("reasoning_effort", "high")
                }
            }

            val responseJson = postOpenAi(
                endpoint = endpoint,
                apiKeys = apiKeys,
                request = requestJson,
                readTimeoutMs = readTimeoutFor(thinkingLevel, GEMINI_VISION_READ_TIMEOUT_MS),
                singleApiBatch = singleApiBatch,
            )

            val content = extractOpenAiContent(responseJson)
            parseVisionResult(
                raw = content,
                width = bitmap.width,
                height = bitmap.height,
                maxExtras = MAX_EXTRA_BUBBLES * 2,
                sentWidth = encodedImage.sentWidth,
                sentHeight = encodedImage.sentHeight,
            )
        }
    }

    fun resolveOpenAiEndpoint(baseUrl: String): String {
        val clean = baseUrl.trim().trimEnd('/')
        if (clean.isBlank()) return ""
        return when {
            clean.endsWith("/chat/completions") -> clean
            clean.endsWith("/v1") || clean.endsWith("/v1beta") -> "$clean/chat/completions"
            else -> "$clean/v1/chat/completions"
        }
    }

    private fun extractOpenAiContent(root: JSONObject): String {
        val choices = root.optJSONArray("choices")
            ?: throw TranslationFailure("Others AI returned no choices", root.toString())
        if (choices.length() == 0) {
            throw TranslationFailure("Others AI returned empty choices", root.toString())
        }
        val choice = choices.optJSONObject(0)
            ?: throw TranslationFailure("Others AI returned invalid choice", root.toString())
        val message = choice.optJSONObject("message")
            ?: throw TranslationFailure("Others AI returned no message", root.toString())

        val rawContent = if (message.isNull("content")) "" else message.optString("content", "").trim()
        val content = if (rawContent.equals("null", ignoreCase = true)) "" else rawContent

        val rawReasoning = if (message.isNull("reasoning_content")) "" else message.optString("reasoning_content", "").trim()
        val reasoning = if (rawReasoning.equals("null", ignoreCase = true)) "" else rawReasoning

        if (content.isNotEmpty()) {
            return content
        }
        if (reasoning.isNotEmpty()) {
            return reasoning
        }

        val finishReason = choice.optString("finish_reason")
        if (finishReason.equals("length", ignoreCase = true)) {
            throw TranslationFailure(
                "El modelo agotó los tokens durante el razonamiento (finish_reason: length)",
                root.toString(),
            )
        }

        throw TranslationFailure("Others AI returned empty content", root.toString())
    }

    private fun postOpenAi(
        endpoint: String,
        apiKeys: List<String>,
        request: JSONObject,
        readTimeoutMs: Int,
        singleApiBatch: Boolean = false,
    ): JSONObject {
        if (apiKeys.isEmpty()) error("No API keys available for Others AI")
        var lastError: Exception? = null
        val totalKeys = apiKeys.size
        val startKey = if (singleApiBatch) {
            activeOthersKeyIndex.get().mod(totalKeys)
        } else {
            keyCursor.getAndIncrement().mod(totalKeys)
        }
        var attempt = 0
        while (attempt < totalKeys) {
            val keyIndex = (startKey + attempt).mod(totalKeys)
            val conn = (URI.create(endpoint).toURL().openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer ${apiKeys[keyIndex]}")
                connectTimeout = 15_000
                readTimeout = readTimeoutMs
                doOutput = true
            }

            try {
                conn.outputStream.use { os ->
                    os.write(request.toString().toByteArray(Charsets.UTF_8))
                }
                val responseCode = conn.responseCode
                if (responseCode == 200) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    return JSONObject(body)
                }
                val errorText = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                val responseMsg = if (responseCode == 404 && errorText.contains("404 page not found", ignoreCase = true)) {
                    "${errorText.trim()} (Verifica el modelo y la Base URL. En proveedores como NVIDIA se requiere el prefijo, ej: mistralai/...)"
                } else {
                    errorText.ifBlank { "HTTP $responseCode" }
                }
                lastError = TranslationFailure(
                    message = "Others AI API ($responseCode)",
                    rawResponse = responseMsg,
                )
                if (responseCode == 400 && request.has("reasoning_effort")) {
                    request.remove("reasoning_effort")
                    continue
                }
                if (singleApiBatch) {
                    activeOthersKeyIndex.compareAndSet(keyIndex, (keyIndex + 1).mod(totalKeys))
                }
                if (responseCode in 400..499 && responseCode != 429) break
            } catch (e: Exception) {
                lastError = e
                if (singleApiBatch) {
                    activeOthersKeyIndex.compareAndSet(keyIndex, (keyIndex + 1).mod(totalKeys))
                }
            } finally {
                conn.disconnect()
            }
            attempt++
        }
        throw lastError ?: TranslationFailure(
            message = "Others AI API request failed",
            rawResponse = "No response from the API",
        )
    }

    suspend fun testOpenAiConnection(
        baseUrl: String,
        apiKeys: List<String>,
        model: String,
    ): Result<String> = withContext(Dispatchers.IO) {
        val cleanBaseUrl = baseUrl.trim().trimEnd('/')
        if (cleanBaseUrl.isBlank()) {
            return@withContext Result.failure(IllegalStateException("No has ingresado la Base URL"))
        }
        if (apiKeys.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("No has ingresado ninguna clave de API"))
        }
        val cleanModel = model.trim()
        if (cleanModel.isBlank()) {
            return@withContext Result.failure(IllegalStateException("No has ingresado el modelo"))
        }

        var successCount = 0
        val errors = mutableListOf<String>()

        for ((index, key) in apiKeys.withIndex()) {
            runCatching {
                val requestJson = JSONObject().apply {
                    put("model", cleanModel)
                    put(
                        "messages",
                        JSONArray().apply {
                            put(
                                JSONObject().apply {
                                    put("role", "user")
                                    put("content", "Reply with 'OK'.")
                                },
                            )
                        },
                    )
                    put("max_tokens", 50)
                }
                val endpoint = resolveOpenAiEndpoint(cleanBaseUrl)
                val url = URI.create(endpoint).toURL()
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Authorization", "Bearer $key")
                    connectTimeout = 8000
                    readTimeout = 8000
                    doOutput = true
                }
                conn.outputStream.use { os ->
                    os.write(requestJson.toString().toByteArray(Charsets.UTF_8))
                }
                if (conn.responseCode == 200) {
                    successCount++
                } else {
                    val err = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: "Error ${conn.responseCode}"
                    val hint = if (conn.responseCode == 404 && err.contains("404 page not found", ignoreCase = true)) {
                        " (Verifica que el modelo incluya el prefijo del creador, ej: 'mistralai/$cleanModel' o 'nvidia/$cleanModel')"
                    } else {
                        ""
                    }
                    errors.add("Key #${index + 1}: ${err.trim()}$hint")
                }
                conn.disconnect()
            }.onFailure {
                errors.add("Key #${index + 1}: ${it.message}")
            }
        }

        if (successCount > 0) {
            Result.success("$successCount of ${apiKeys.size} keys work with $cleanModel")
        } else {
            Result.failure(IllegalStateException(errors.joinToString("\n")))
        }
    }

    suspend fun testGeminiConnection(apiKeys: List<String>, model: String): Result<String> = withContext(Dispatchers.IO) {
        if (apiKeys.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("No has ingresado ninguna clave de API"))
        }

        var successCount = 0
        val errors = mutableListOf<String>()

        for ((index, key) in apiKeys.withIndex()) {
            runCatching {
                val prompt = "Reply with 'OK'."
                val requestJson = JSONObject().apply {
                    val parts = JSONArray().apply {
                        put(JSONObject().apply { put("text", prompt) })
                    }
                    val contents = JSONArray().apply {
                        put(JSONObject().apply { put("parts", parts) })
                    }
                    put("contents", contents)
                }
                val urlString = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key"
                val url = URI.create(urlString).toURL()
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json")
                    connectTimeout = 8000
                    readTimeout = 8000
                    doOutput = true
                }
                conn.outputStream.use { os ->
                    os.write(requestJson.toString().toByteArray(Charsets.UTF_8))
                }
                if (conn.responseCode == 200) {
                    successCount++
                } else {
                    val err = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: "Error ${conn.responseCode}"
                    errors.add("Key #${index + 1}: $err")
                }
            }.onFailure {
                errors.add("Key #${index + 1}: ${it.message}")
            }
        }

        if (successCount > 0) {
            Result.success("$successCount of ${apiKeys.size} keys work with $model")
        } else {
            Result.failure(IllegalStateException(errors.joinToString("\n")))
        }
    }
}
