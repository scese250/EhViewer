package com.hippo.ehviewer.translator

import android.content.Context
import android.graphics.Rect
import com.ehviewer.core.util.logcat
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
 * Stored as one small JSON file per gallery inside `filesDir/translation-cache/galleries/`,
 * so saving a translated page only writes that single gallery (~50 KB, a few ms) instead of
 * re-serializing thousands of pages across all galleries. Existing monolithic
 * `translation-cache.json` files are migrated automatically on startup without data loss.
 */
object TranslationCache {
    private const val LEGACY_FILE_NAME = "translation-cache.json"
    private const val GALLERIES_DIR_NAME = "galleries"
    private const val VERSION = 1
    private const val SAVE_DELAY_MS = 50L

    data class Stats(
        val pages: Int,
        val bytes: Long,
        val lastLoadError: String? = null,
        val lastSaveError: String? = null,
    )

    private val mapLock = Any()
    private val diskLock = Any()

    /**
     * In-memory cache keyed by bucket ID (e.g. "gallery_<gid>" or "archive_<hash>"),
     * mapping pageIndex -> PageTranslation.
     */
    private val buckets = mutableMapOf<String, MutableMap<Int, PageTranslation>>()
    private val loadedBuckets = mutableSetOf<String>()
    private val dirtyBuckets = mutableSetOf<String>()
    private val bucketPageCounts = mutableMapOf<String, Int>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var saveJob: Job? = null

    @Volatile
    private var cacheDir: File? = null

    @Volatile
    private var galleriesDir: File? = null

    @Volatile
    private var migrationLatch: CountDownLatch? = null

    @Volatile
    var lastLoadError: String? = null
        private set

    @Volatile
    var lastSaveError: String? = null
        private set

    /** Initializes cache directories and migrates legacy monolithic cache if present. */
    fun initialize(context: Context) {
        if (cacheDir != null) return
        val base = File(context.filesDir, "translation-cache").apply { mkdirs() }
        val gDir = File(base, GALLERIES_DIR_NAME).apply { mkdirs() }
        val hasLegacy = File(base, LEGACY_FILE_NAME).exists() ||
            File(base, "$LEGACY_FILE_NAME.tmp").exists() ||
            File(base, "$LEGACY_FILE_NAME.bak").exists()
        val latch = if (hasLegacy) CountDownLatch(1) else null
        synchronized(mapLock) {
            if (cacheDir != null) return
            cacheDir = base
            galleriesDir = gDir
            migrationLatch = latch
        }
        scope.launch {
            try {
                if (hasLegacy) {
                    migrateLegacyIfNeeded(base, gDir)
                }
            } finally {
                latch?.countDown()
                migrationLatch = null
            }
            indexExistingBuckets(gDir)
        }
    }

    private fun bucketIdFor(gallery: String, gidFallback: Long? = null): String {
        if (gidFallback != null) return "gallery_$gidFallback"
        if (gallery.startsWith("gallery:")) {
            val parts = gallery.split(':')
            if (parts.size >= 2 && parts[1].isNotEmpty()) {
                return "gallery_${parts[1]}"
            }
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(gallery.toByteArray(Charsets.UTF_8))
        val hex = digest.take(12).joinToString("") { "%02x".format(it) }
        return "archive_$hex"
    }

    private fun fileForBucket(bucketId: String): File? = galleriesDir?.let { File(it, "$bucketId.json") }

    private fun ensureBucketLoaded(bucketId: String): MutableMap<Int, PageTranslation> {
        migrationLatch?.await(5, TimeUnit.SECONDS)
        synchronized(mapLock) {
            if (bucketId in loadedBuckets) {
                return buckets.getOrPut(bucketId) { mutableMapOf() }
            }
        }
        val file = fileForBucket(bucketId)
        val loaded = if (file != null) loadBucketFile(file) else emptyMap()
        synchronized(mapLock) {
            val existing = buckets.getOrPut(bucketId) { mutableMapOf() }
            if (bucketId !in loadedBuckets) {
                // Keep any in-memory writes that happened concurrently over disk data.
                for ((pageIdx, trans) in loaded) {
                    if (pageIdx !in existing) existing[pageIdx] = trans
                }
                loadedBuckets.add(bucketId)
                bucketPageCounts[bucketId] = existing.size
            }
            return existing
        }
    }

    fun get(
        gallery: String,
        pageIndex: Int,
        currentBitmapWidth: Int = 0,
        currentBitmapHeight: Int = 0,
        gidFallback: Long? = null,
    ): PageTranslation? {
        val bucketId = bucketIdFor(gallery, gidFallback)
        ensureBucketLoaded(bucketId)
        val cached = synchronized(mapLock) { buckets[bucketId]?.get(pageIndex) } ?: return null
        if (currentBitmapWidth <= 0 || currentBitmapHeight <= 0) return cached
        val rescaled = cached.bubbles.rescaleIfNeeded(
            cachedWidth = cached.bitmapWidth,
            cachedHeight = cached.bitmapHeight,
            currentWidth = currentBitmapWidth,
            currentHeight = currentBitmapHeight,
        )
        return if (rescaled === cached.bubbles) cached else cached.copy(bubbles = rescaled)
    }

    fun put(gallery: String, pageIndex: Int, translation: PageTranslation, gidFallback: Long? = null) {
        val bucketId = bucketIdFor(gallery, gidFallback)
        ensureBucketLoaded(bucketId)
        synchronized(mapLock) {
            val map = buckets.getOrPut(bucketId) { mutableMapOf() }
            map[pageIndex] = translation
            bucketPageCounts[bucketId] = map.size
            dirtyBuckets.add(bucketId)
            scheduleSaveLocked()
        }
    }

    fun remove(gallery: String, pageIndex: Int, gidFallback: Long? = null) {
        val bucketId = bucketIdFor(gallery, gidFallback)
        ensureBucketLoaded(bucketId)
        synchronized(mapLock) {
            val map = buckets[bucketId] ?: return
            if (map.remove(pageIndex) != null) {
                bucketPageCounts[bucketId] = map.size
                dirtyBuckets.add(bucketId)
                scheduleSaveLocked()
            }
        }
    }

    fun removeAll(gallery: String, gidFallback: Long? = null) {
        val bucketId = bucketIdFor(gallery, gidFallback)
        synchronized(mapLock) {
            buckets.remove(bucketId)
            loadedBuckets.add(bucketId)
            bucketPageCounts.remove(bucketId)
            dirtyBuckets.add(bucketId)
            scheduleSaveLocked()
        }
    }

    /** Cached pages of a gallery, used to hydrate the reader instantly. */
    fun snapshot(gallery: String, gidFallback: Long? = null): Map<Int, PageTranslation> {
        val bucketId = bucketIdFor(gallery, gidFallback)
        ensureBucketLoaded(bucketId)
        return synchronized(mapLock) {
            buckets[bucketId]?.toMap().orEmpty()
        }
    }

    /**
     * Pages stored and bytes on disk. Non-blocking for the main thread.
     */
    fun stats(): Stats {
        val gDir = galleriesDir
        val totalPages = synchronized(mapLock) {
            bucketPageCounts.values.sum()
        }
        val totalBytes = gDir?.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".json") }
            ?.sumOf { it.length() }
            ?: 0L
        return Stats(
            pages = totalPages,
            bytes = totalBytes,
            lastLoadError = lastLoadError,
            lastSaveError = lastSaveError,
        )
    }

    /** Flushes any pending unsaved gallery files to disk immediately on Dispatchers.IO. */
    fun flush() {
        val hasDirty = synchronized(mapLock) { dirtyBuckets.isNotEmpty() }
        if (!hasDirty || galleriesDir == null) return
        scope.launch {
            drainSaves()
        }
    }

    /** Deletes every stored page, for every gallery. */
    fun clearAll() {
        val base: File?
        val gDir: File?
        synchronized(mapLock) {
            buckets.clear()
            loadedBuckets.clear()
            dirtyBuckets.clear()
            bucketPageCounts.clear()
            saveJob?.cancel()
            saveJob = null
            base = cacheDir
            gDir = galleriesDir
        }
        scope.launch {
            synchronized(diskLock) {
                gDir?.listFiles()?.forEach { it.delete() }
                base?.let { dir ->
                    File(dir, LEGACY_FILE_NAME).delete()
                    File(dir, "$LEGACY_FILE_NAME.tmp").delete()
                    File(dir, "$LEGACY_FILE_NAME.bak").delete()
                }
            }
        }
    }

    private fun scheduleSaveLocked() {
        if (galleriesDir == null) return
        if (saveJob?.isActive == true) return
        saveJob = scope.launch {
            delay(SAVE_DELAY_MS)
            drainSaves()
        }
    }

    private fun drainSaves() {
        while (true) {
            val nextBucket = synchronized(mapLock) {
                val id = dirtyBuckets.firstOrNull() ?: return
                dirtyBuckets.remove(id)
                id to buckets[id]?.toMap().orEmpty()
            }
            writeBucket(nextBucket.first, nextBucket.second)
        }
    }

    private fun writeBucket(bucketId: String, pages: Map<Int, PageTranslation>) {
        val target = fileForBucket(bucketId) ?: return
        synchronized(diskLock) {
            runCatching {
                target.parentFile?.mkdirs()
                if (pages.isEmpty()) {
                    target.delete()
                    File(target.parentFile, "$bucketId.json.tmp").delete()
                    lastSaveError = null
                    return@runCatching
                }
                val encoded = encodeBucket(bucketId, pages)
                val tmp = File(target.parentFile, "$bucketId.json.tmp")
                tmp.writeText(encoded)
                if (!tmp.renameTo(target)) {
                    target.writeText(encoded)
                    tmp.delete()
                }
                lastSaveError = null
            }.onFailure {
                lastSaveError = it.message ?: it.javaClass.simpleName
                logcat("TranslationCache", it)
            }
        }
    }

    private fun migrateLegacyIfNeeded(base: File, gDir: File) {
        val candidates = listOf(
            File(base, LEGACY_FILE_NAME),
            File(base, "$LEGACY_FILE_NAME.tmp"),
            File(base, "$LEGACY_FILE_NAME.bak"),
        ).filter { it.exists() && it.length() > 0L }
        if (candidates.isEmpty()) return

        var lastError: Throwable? = null
        var migrated = false
        for (candidate in candidates) {
            val grouped = runCatching {
                val text = synchronized(diskLock) { candidate.readText() }
                val root = JSONObject(text)
                if (root.optInt("version") != VERSION) error("Unsupported cache version ${root.optInt("version")}")
                val array = root.optJSONArray("entries") ?: error("Missing entries array")
                val byBucket = HashMap<String, MutableMap<Int, PageTranslation>>()
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val gallery = item.optString("g")
                    if (gallery.isEmpty()) continue
                    val translation = decode(item) ?: continue
                    val bucketId = bucketIdFor(gallery)
                    byBucket.getOrPut(bucketId) { mutableMapOf() }[translation.pageIndex] = translation
                }
                byBucket
            }.onFailure {
                lastError = it
                logcat("TranslationCache", it)
            }.getOrNull()

            if (grouped != null) {
                for ((bucketId, pages) in grouped) {
                    val existing = loadBucketFile(File(gDir, "$bucketId.json"))
                    val merged = HashMap<Int, PageTranslation>(existing.size + pages.size)
                    merged.putAll(pages)
                    merged.putAll(existing)
                    writeBucket(bucketId, merged)
                    synchronized(mapLock) {
                        bucketPageCounts[bucketId] = merged.size
                        if (bucketId in loadedBuckets) {
                            val mem = buckets.getOrPut(bucketId) { mutableMapOf() }
                            for ((p, t) in pages) {
                                if (p !in mem) mem[p] = t
                            }
                            bucketPageCounts[bucketId] = mem.size
                        }
                    }
                }
                migrated = true
                lastLoadError = null
                break
            }
        }

        if (migrated) {
            synchronized(diskLock) {
                File(base, LEGACY_FILE_NAME).delete()
                File(base, "$LEGACY_FILE_NAME.tmp").delete()
                File(base, "$LEGACY_FILE_NAME.bak").delete()
            }
        } else if (lastError != null) {
            lastLoadError = lastError?.let { it.message ?: it.javaClass.simpleName }
        }
    }

    private fun indexExistingBuckets(gDir: File) {
        val files = gDir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return
        for (file in files) {
            val bucketId = file.name.removeSuffix(".json")
            val count = runCatching {
                val text = synchronized(diskLock) { file.readText() }
                val root = JSONObject(text)
                root.optJSONArray("entries")?.length() ?: 0
            }.getOrDefault(0)
            synchronized(mapLock) {
                if (bucketId !in bucketPageCounts) {
                    bucketPageCounts[bucketId] = count
                }
            }
        }
    }

    private fun loadBucketFile(target: File): Map<Int, PageTranslation> {
        val tmp = target.parentFile?.let { File(it, "${target.name}.tmp") }
        val candidates = listOfNotNull(target, tmp).filter { it.exists() && it.length() > 0L }
        if (candidates.isEmpty()) return emptyMap()
        for (candidate in candidates) {
            val loaded = runCatching {
                val text = synchronized(diskLock) { candidate.readText() }
                val root = JSONObject(text)
                if (root.optInt("version") != VERSION) error("Unsupported cache version ${root.optInt("version")}")
                val array = root.optJSONArray("entries") ?: error("Missing entries array")
                val map = HashMap<Int, PageTranslation>(array.length())
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val translation = decode(item) ?: continue
                    map[translation.pageIndex] = translation
                }
                map
            }.onFailure {
                lastLoadError = it.message ?: it.javaClass.simpleName
                logcat("TranslationCache", it)
            }.getOrNull()
            if (loaded != null) return loaded
        }
        return emptyMap()
    }

    private fun Float.safeDouble(default: Double): Double {
        val d = toDouble()
        return if (d.isFinite()) d else default
    }

    private fun encodeBucket(bucketId: String, pages: Map<Int, PageTranslation>): String {
        val array = JSONArray()
        pages.forEach { (pageIndex, translation) ->
            array.put(
                JSONObject().apply {
                    put("g", bucketId)
                    put("p", pageIndex)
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
                                        put("ws", bubble.widthScale.safeDouble(1.0))
                                        put("hs", bubble.heightScale.safeDouble(1.0))
                                        bubble.customFontSizeSp?.takeIf { it.isFinite() && it > 0f }?.let {
                                            put("fs", it.toDouble())
                                        }
                                        put("ox", bubble.offsetX.safeDouble(0.0))
                                        put("oy", bubble.offsetY.safeDouble(0.0))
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
                widthScale = bubble.optDouble("ws", 1.0).toFloat()
                    .takeIf { it.isFinite() && it > 0f } ?: 1f,
                heightScale = bubble.optDouble("hs", 1.0).toFloat()
                    .takeIf { it.isFinite() && it > 0f } ?: 1f,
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
