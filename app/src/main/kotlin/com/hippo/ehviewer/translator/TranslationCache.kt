package com.hippo.ehviewer.translator

import android.content.Context
import android.graphics.Rect
import com.ehviewer.core.util.logcat
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Scales the cached bounding boxes to match the current Bitmap dimensions.
 * If the dimensions match or the cached dimensions are invalid, returns this unchanged.
 */
fun List<TranslatedBubble>.rescaleIfNeeded(
    cachedWidth: Int,
    cachedHeight: Int,
    currentWidth: Int,
    currentHeight: Int,
): List<TranslatedBubble> {
    if (cachedWidth <= 0 || cachedHeight <= 0 || currentWidth <= 0 || currentHeight <= 0) return this
    if (cachedWidth == currentWidth && cachedHeight == currentHeight) return this
    val sx = currentWidth.toFloat() / cachedWidth.toFloat()
    val sy = currentHeight.toFloat() / cachedHeight.toFloat()
    fun Rect.scaleRect(): Rect = Rect(
        (left * sx).toInt().coerceIn(0, currentWidth),
        (top * sy).toInt().coerceIn(0, currentHeight),
        (right * sx).toInt().coerceIn(0, currentWidth),
        (bottom * sy).toInt().coerceIn(0, currentHeight),
    )
    return map { bubble -> bubble.copy(boundingBox = bubble.boundingBox.scaleRect()) }
}

/**
 * Process wide, disk backed cache of translated pages.
 *
 * The reader builds a fresh [ReaderTranslationState] every time the gallery is
 * opened, so a per-reader map is lost when the user goes back to the gallery
 * and enters again: every page is downloaded, OCR'd and translated once more.
 * This cache survives those trips and, because it is written to the app's own
 * storage, also survives a restart. Entries are keyed by the gallery plus the
 * page index, so two galleries never see each other's pages.
 *
 * A stored page is reused as it was saved: changing the model, the languages or
 * the prompts does not throw it away. Only the "Clear cache" button, a cache
 * file that cannot be read, or clearing the app data remove entries.
 */
object TranslationCache {
    private const val FILE_NAME = "translation-cache.json"
    private const val VERSION = 1
    private const val SAVE_DELAY_MS = 700L

    data class Stats(val pages: Int, val bytes: Long)

    private data class Key(val gallery: String, val pageIndex: Int)

    private val mapLock = Any()
    private val diskLock = Any()
    private val entries = mutableMapOf<Key, PageTranslation>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var saveJob: Job? = null
    @Volatile
    private var file: File? = null

    /** Reads the stored pages. Safe to call more than once. */
    fun initialize(context: Context) {
        if (file != null) return
        val dir = File(context.filesDir, "translation-cache").apply { mkdirs() }
        val target = File(dir, FILE_NAME)
        synchronized(mapLock) {
            if (file != null) return
            file = target
        }
        load(target)
    }

    fun get(
        gallery: String,
        pageIndex: Int,
        currentBitmapWidth: Int = 0,
        currentBitmapHeight: Int = 0,
    ): PageTranslation? {
        val cached = synchronized(mapLock) { entries[Key(gallery, pageIndex)] } ?: return null
        if (currentBitmapWidth <= 0 || currentBitmapHeight <= 0) return cached
        val rescaled = cached.bubbles.rescaleIfNeeded(
            cachedWidth = cached.bitmapWidth,
            cachedHeight = cached.bitmapHeight,
            currentWidth = currentBitmapWidth,
            currentHeight = currentBitmapHeight,
        )
        return if (rescaled === cached.bubbles) cached else cached.copy(bubbles = rescaled)
    }

    fun put(gallery: String, pageIndex: Int, translation: PageTranslation) {
        synchronized(mapLock) {
            entries[Key(gallery, pageIndex)] = translation
            scheduleSaveLocked()
        }
    }

    fun remove(gallery: String, pageIndex: Int) {
        synchronized(mapLock) {
            entries.remove(Key(gallery, pageIndex))
            scheduleSaveLocked()
        }
    }

    fun removeAll(gallery: String) {
        synchronized(mapLock) {
            entries.keys.removeAll { it.gallery == gallery }
            scheduleSaveLocked()
        }
    }

    /** Cached pages of a gallery, used to hydrate the reader instantly. */
    fun snapshot(gallery: String): Map<Int, PageTranslation> = synchronized(mapLock) {
        entries.entries
            .filter { it.key.gallery == gallery }
            .associate { it.key.pageIndex to it.value }
    }

    /**
     * Pages stored and bytes on disk. Non-blocking for the main thread: reports
     * the in-memory page count and current file size without stalling on disk I/O.
     */
    fun stats(): Stats {
        val count = synchronized(mapLock) { entries.size }
        return Stats(count, file?.length() ?: 0L)
    }

    /** Deletes every stored page, for every gallery. */
    fun clearAll() {
        val target: File?
        synchronized(mapLock) {
            entries.clear()
            saveJob?.cancel()
            saveJob = null
            target = file
        }
        scope.launch {
            synchronized(diskLock) {
                target?.delete()
            }
        }
    }

    private fun scheduleSaveLocked() {
        if (file == null) return
        saveJob?.cancel()
        saveJob = scope.launch {
            delay(SAVE_DELAY_MS)
            saveNow()
        }
    }

    private fun saveNow() {
        val target = file ?: return
        val snapshot = synchronized(mapLock) { entries.toMap() }
        synchronized(diskLock) {
            runCatching {
                val encoded = encode(snapshot)
                val tmp = File(target.parentFile, "$FILE_NAME.tmp")
                tmp.writeText(encoded)
                if (!tmp.renameTo(target)) {
                    target.writeText(encoded)
                    tmp.delete()
                }
            }.onFailure {
                logcat("TranslationCache", it)
            }
        }
    }

    private fun encode(snapshot: Map<Key, PageTranslation>): String {
        val array = JSONArray()
        snapshot.forEach { (key, translation) ->
            array.put(
                JSONObject().apply {
                    put("g", key.gallery)
                    put("p", key.pageIndex)
                    put("bw", translation.bitmapWidth)
                    put("bh", translation.bitmapHeight)
                    put("ocr", translation.ocrDurationMs)
                    put("tr", translation.translateDurationMs)
                    put("total", translation.totalDurationMs)
                    put("engine", translation.engineName)
                    translation.fallbackType?.let { put("fb", it) }
                    put(
                        "bubbles",
                        JSONArray().apply {
                            translation.bubbles.forEach { bubble ->
                                put(
                                    JSONObject().apply {
                                        put("id", bubble.id)
                                        put("ot", bubble.originalText)
                                        put("tt", bubble.translatedText)
                                        put("l", bubble.boundingBox.left)
                                        put("t", bubble.boundingBox.top)
                                        put("r", bubble.boundingBox.right)
                                        put("b", bubble.boundingBox.bottom)
                                        put("ws", bubble.widthScale.toDouble())
                                        put("hs", bubble.heightScale.toDouble())
                                        // Optional values are omitted, never stored as
                                        // null: JSONObject.has() is true for a null
                                        // and optDouble() turns it into NaN.
                                        bubble.customFontSizeSp?.let { put("fs", it.toDouble()) }
                                        put("ox", bubble.offsetX.toDouble())
                                        put("oy", bubble.offsetY.toDouble())
                                        bubble.isVertical?.let { put("iv", it) }
                                        put("sfx", bubble.isSfx)
                                        put("exact", bubble.exactBox)
                                    },
                                )
                            }
                        },
                    )
                },
            )
        }
        return JSONObject()
            .put("version", VERSION)
            .put("entries", array)
            .toString()
    }

    private fun load(target: File) {
        if (!target.exists()) return
        runCatching {
            val text = synchronized(diskLock) { target.readText() }
            val root = JSONObject(text)
            if (root.optInt("version") != VERSION) return@runCatching
            val array = root.optJSONArray("entries") ?: return@runCatching
            val loaded = HashMap<Key, PageTranslation>(array.length())
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val gallery = item.optString("g")
                if (gallery.isEmpty()) continue
                val translation = decode(item) ?: continue
                loaded[Key(gallery, translation.pageIndex)] = translation
            }
            synchronized(mapLock) {
                entries.putAll(loaded)
            }
        }.onFailure {
            logcat("TranslationCache", it)
        }
    }

    private fun decode(item: JSONObject): PageTranslation? = runCatching {
        val bubbleArray = item.optJSONArray("bubbles") ?: JSONArray()
        val bubbles = ArrayList<TranslatedBubble>(bubbleArray.length())
        for (i in 0 until bubbleArray.length()) {
            val bubble = bubbleArray.optJSONObject(i) ?: continue
            bubbles += TranslatedBubble(
                id = bubble.optInt("id", i),
                originalText = bubble.optString("ot"),
                translatedText = bubble.optString("tt"),
                boundingBox = Rect(
                    bubble.optInt("l"),
                    bubble.optInt("t"),
                    bubble.optInt("r"),
                    bubble.optInt("b"),
                ),
                // NaN/Infinity would poison every measurement in the overlay,
                // so a corrupt value falls back to the neutral one.
                widthScale = bubble.optDouble("ws", 1.0).toFloat()
                    .takeIf { it.isFinite() && it > 0f } ?: 1f,
                heightScale = bubble.optDouble("hs", 1.0).toFloat()
                    .takeIf { it.isFinite() && it > 0f } ?: 1f,
                // Older files stored a JSON null here, which reads back as NaN;
                // a NaN font size used to crash the overlay while laying out.
                customFontSizeSp = bubble.optDouble("fs").toFloat()
                    .takeIf { bubble.has("fs") && !bubble.isNull("fs") && it.isFinite() && it > 0f },
                offsetX = bubble.optDouble("ox", 0.0).toFloat().takeIf { it.isFinite() } ?: 0f,
                offsetY = bubble.optDouble("oy", 0.0).toFloat().takeIf { it.isFinite() } ?: 0f,
                isVertical = if (bubble.has("iv") && !bubble.isNull("iv")) bubble.optBoolean("iv") else null,
                isSfx = bubble.optBoolean("sfx", false),
                exactBox = bubble.optBoolean("exact", false),
            )
        }
        PageTranslation(
            pageIndex = item.optInt("p"),
            bubbles = bubbles,
            ocrDurationMs = item.optLong("ocr"),
            translateDurationMs = item.optLong("tr"),
            totalDurationMs = item.optLong("total"),
            engineName = item.optString("engine", "Gemini"),
            bitmapWidth = item.optInt("bw", 0),
            bitmapHeight = item.optInt("bh", 0),
            fallbackType = item.optString("fb").takeIf { it.isNotEmpty() },
        )
    }.getOrNull()
}
