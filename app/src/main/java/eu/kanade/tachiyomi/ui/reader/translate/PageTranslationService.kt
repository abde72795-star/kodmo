package eu.kanade.tachiyomi.ui.reader.translate

import android.app.Application
import android.graphics.Bitmap
import com.hippo.unifile.UniFile
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Build
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.ui.reader.translate.ai.AiProfileStore
import eu.kanade.tachiyomi.ui.reader.translate.font.FontStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import logcat.LogPriority
import okio.Buffer
import okio.BufferedSource
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min

/**
 * Entry point of the page translation pipeline:
 * cache lookup, OCR, translation through the selected provider, rendering, cache write.
 * The original page is never modified.
 */
object PageTranslationService {

    sealed interface Status {
        data object Idle : Status
        enum class Stage { OCR, TRANSLATING, RENDERING }
        data class Working(val pages: Int, val stage: Stage = Stage.OCR) : Status
        data class Done(val cached: Boolean) : Status
        data class Failed(val message: String) : Status
    }

    private val application: Application by injectLazy()
    private val preferences: TranslationPreferences by injectLazy()
    private val textStyle: TextStylePreferences by injectLazy()
    private val fonts: FontStore by injectLazy()
    private val profiles: AiProfileStore by injectLazy()
    private val translator: TextTranslator by injectLazy()
    private val json = Json { ignoreUnknownKeys = true }

    /** Original and translated text of the page translated last, for the reader window. */
    data class RecentPage(val items: List<Pair<String, String>>, val profileName: String, val usedVision: Boolean)

    private val _recent = MutableStateFlow<RecentPage?>(null)
    val recent: StateFlow<RecentPage?> = _recent

    @Serializable
    private class StoredBlock(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val original: String,
        val translated: String,
        val id: String = "",
        val readingOrder: Int = 0,
    )

    /** Recognised text and its translation, kept apart from the drawn image so a new font needs no new request. */
    private val blocksCache: TranslatedPageCache by lazy {
        TranslatedPageCache(File(application.cacheDir, "translated_blocks"), maxBytes = { BLOCKS_CACHE_BYTES })
    }

    fun clearCaches() {
        cache.clear()
        blocksCache.clear()
    }

    private val paddleOcr by lazy { PaddleOcrEngine(application, Injekt.get<NetworkHelper>().client, File(application.filesDir, "paddle_ocr"), mlKitOcr) }
    private val mlKitOcr by lazy { MlKitOcrEngine() }
    private val automaticOcr: OcrEngine get() = paddleOcr

    /** Read the preference for each page so changing OCR takes effect without restarting the reader. */
    private val ocr: OcrEngine
        get() = when (OcrEngineMode.fromId(preferences.ocrEngine().get())) {
            OcrEngineMode.AUTO -> automaticOcr
            OcrEngineMode.PADDLE -> paddleOcr
            OcrEngineMode.MLKIT -> mlKitOcr
        }

    val cache: TranslatedPageCache by lazy {
        TranslatedPageCache(
            directory = File(application.cacheDir, "translated_pages"),
            maxBytes = { preferences.cacheMaxMb().get().toLong() * 1024L * 1024L },
        )
    }

    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status: StateFlow<Status> = _status

    private val running = MutableStateFlow(0)

    private val prefetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefetching = ConcurrentHashMap.newKeySet<String>()
    private val visibleWaiters = AtomicInteger()
    private data class DownloadPrefetchRequest(
        val file: File,
        val key: String,
        val deleteAfter: Boolean = false,
    )
    private val downloadPrefetchQueue = Channel<DownloadPrefetchRequest>(Channel.UNLIMITED)
    private val downloadPrefetchSeen = ConcurrentHashMap.newKeySet<String>()

    private val downloadPrefetchWorker = prefetchScope.launch {
        for (request in downloadPrefetchQueue) {
            try {
                if (!preferences.enabled().get() || !preferences.pretranslateDownloads().get() || !request.file.isFile) {
                    downloadPrefetchSeen.remove(request.key)
                    continue
                }
                val bytes = withIOContext { request.file.readBytes() }
                if (bytes.isEmpty() || translateBytes(bytes, publishStatus = false) == null) {
                    downloadPrefetchSeen.remove(request.key)
                }
                val pause = when (preferences.translationSpeed().get().coerceIn(0, 2)) {
                    0 -> 0L
                    1 -> 180L
                    else -> 500L
                }
                if (pause > 0L) delay(pause)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                downloadPrefetchSeen.remove(request.key)
                logcat(LogPriority.WARN, e) { "Could not pretranslate downloaded chapter page" }
            } finally {
                if (request.deleteAfter) request.file.delete()
            }
        }
    }

    /** Copy downloaded pages into a temporary queue so archive cleanup cannot race pretranslation. */
    fun prefetchDownloaded(file: UniFile) {
        if (!preferences.enabled().get() || !preferences.pretranslateDownloads().get() || !file.isFile) return
        val key = listOf(
            file.uri.toString(),
            file.name.orEmpty(),
            preferences.sourceLanguage().get(),
            preferences.targetLanguage().get(),
            translator.signature(),
            preferences.epoch().get(),
        ).joinToString("|")
        if (!downloadPrefetchSeen.add(key)) return

        val queueDirectory = File(application.cacheDir, "download_translation_queue").apply { mkdirs() }
        val queuedFile = File(queueDirectory, "${TranslatedPageCache.sha256(key)}.img")
        try {
            queuedFile.delete()
            file.openInputStream().use { input ->
                queuedFile.outputStream().use { output -> input.copyTo(output) }
            }
            if (!queuedFile.isFile || queuedFile.length() == 0L ||
                downloadPrefetchQueue.trySend(DownloadPrefetchRequest(queuedFile, key, deleteAfter = true)).isFailure
            ) {
                downloadPrefetchSeen.remove(key)
                queuedFile.delete()
            }
        } catch (e: Throwable) {
            downloadPrefetchSeen.remove(key)
            queuedFile.delete()
            logcat(LogPriority.WARN, e) { "Could not queue downloaded chapter page for translation" }
        }
    }

    fun prefetchDownloaded(file: File) {
        if (!preferences.enabled().get() || !preferences.pretranslateDownloads().get() || !file.isFile) return
        val key = listOf(
            file.absolutePath,
            file.length(),
            file.lastModified(),
            preferences.sourceLanguage().get(),
            preferences.targetLanguage().get(),
            translator.signature(),
            preferences.epoch().get(),
        ).joinToString("|")
        if (!downloadPrefetchSeen.add(key)) return
        if (downloadPrefetchQueue.trySend(DownloadPrefetchRequest(file, key)).isFailure) {
            downloadPrefetchSeen.remove(key)
        }
    }

    /**
     * Translate already-downloaded pages before the reader reaches them.
     * The queue is deliberately bounded so aggressive source preloading cannot fill memory.
     */
    fun prefetch(bytes: ByteArray) {
        if (!preferences.enabled().get() || bytes.isEmpty() || prefetching.size >= maxPrefetchPages()) return
        val key = TranslatedPageCache.sha256(bytes)
        if (!prefetching.add(key)) return
        prefetchScope.launch {
            try {
                translateBytes(bytes, publishStatus = false)
            } finally {
                prefetching.remove(key)
            }
        }
    }

    fun prefetch(stream: InputStream) {
        if (!preferences.enabled().get() || prefetching.size >= maxPrefetchPages()) {
            stream.close()
            return
        }
        prefetchScope.launch {
            try {
                stream.use { prefetch(it.readBytes()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logcat(LogPriority.WARN, e) { "Could not read a page for translation prefetch" }
            }
        }
    }

    /** OCR and drawing are memory heavy: one page at a time. */
    private val gate = Semaphore(1)

    private fun maxPrefetchPages(): Int = when (preferences.translationSpeed().get().coerceIn(0, 2)) {
        0 -> 4
        1 -> 3
        else -> 1
    }

    /**
     * Returns the translated image for [source], or null when the page cannot or need not be translated
     * (the reader then shows the original). Failures are reported through [status].
     */
    suspend fun translate(source: BufferedSource): BufferedSource? {
        val bytes = withIOContext { source.peek().readByteArray() }
        return translateBytes(bytes)?.let { Buffer().write(it) }
    }

    suspend fun translateBytes(bytes: ByteArray): ByteArray? = translateBytes(bytes, publishStatus = true)

    private suspend fun translateBytes(bytes: ByteArray, publishStatus: Boolean): ByteArray? {
        if (publishStatus) {
            visibleWaiters.incrementAndGet()
            running.update { it + 1 }
            _status.value = Status.Working(running.value)
        }
        try {
            return withIOContext { run(bytes, publishStatus) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: PageTranslationException) {
            logcat(LogPriority.WARN, e) { "Page translation failed" }
            if (publishStatus) _status.value = Status.Failed(e.message ?: "Translation failed")
            return null
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "Page translation failed" }
            if (publishStatus) _status.value = Status.Failed(e.message ?: e.javaClass.simpleName)
            return null
        } finally {
            if (publishStatus) {
                visibleWaiters.decrementAndGet()
                val left = running.updateAndGet { it - 1 }
                if (left == 0 && _status.value is Status.Working) _status.value = Status.Idle
            }
        }
    }

    private suspend fun run(bytes: ByteArray, publishStatus: Boolean): ByteArray? {
        val source = preferences.sourceLanguage().get()
        val target = preferences.targetLanguage().get()
        val style = textStyle.renderStyle(target, fonts)
        val signature = translator.signature()
        val imageHash = TranslatedPageCache.sha256(bytes)
        val pageKey = TranslatedPageCache.key(imageHash, ocr.id, source, target, signature, PageRenderer.VERSION, style)
        cache.get(pageKey)?.let {
            if (publishStatus) _status.value = Status.Done(cached = true)
            return it
        }
        // Same text, new font/colour: redraw from the stored translation without asking the provider again.
        val blocksKey = TranslatedPageCache.sha256("$imageHash|${ocr.id}|$source|$target|$signature")

        if (!publishStatus) {
            while (visibleWaiters.get() > 0) delay(50)
        }
        return gate.withPermit {
            // Another request for this page may have finished while this one waited for the gate.
            cache.get(pageKey)?.let {
                if (publishStatus) _status.value = Status.Done(cached = true)
                return@withPermit it
            }
            val bitmap = decode(bytes)
            try {
                val stored = blocksCache.get(blocksKey)?.let {
                    runCatching { json.decodeFromString<List<StoredBlock>>(String(it, Charsets.UTF_8)) }.getOrNull()
                }
                val translatedBlocks: List<TranslatedBlock>
                var usedVision = false
                var profileName = ""
                if (stored != null) {
                    translatedBlocks = stored.map {
                        TranslatedBlock(Rect(it.left, it.top, it.right, it.bottom), it.original, it.translated, it.id, it.readingOrder)
                    }
                } else {
                    if (publishStatus) _status.value = Status.Working(running.value, Status.Stage.OCR)
                    val blocks = recogniseWithRetry(bitmap, source).mapIndexed { index, block ->
                        val box = block.box
                        block.copy(
                            id = "${imageHash.take(16)}:$index:${box.left}:${box.top}:${box.right}:${box.bottom}",
                            readingOrder = index,
                        )
                    }
                    if (blocks.isEmpty()) {
                        if (publishStatus) _status.value = Status.Failed("No text found in this page")
                        return@withPermit null
                    }
                    val texts = blocks.map { if (isCjk(it.text)) it.text.replace("\n", "") else it.text.replace('\n', ' ') }
                    if (publishStatus) _status.value = Status.Working(running.value, Status.Stage.TRANSLATING)
                    val outcome = translateAll(bitmap, blocks, texts, source, target)
                    usedVision = outcome.usedVision
                    profileName = outcome.profileName
                    translatedBlocks = blocks.mapIndexed { i, b ->
                        TranslatedBlock(b.box, b.text, outcome.texts[i], b.id, b.readingOrder)
                    }
                    val toStore = translatedBlocks.map {
                        StoredBlock(it.box.left, it.box.top, it.box.right, it.box.bottom, it.original, it.translated, it.id, it.readingOrder)
                    }
                    blocksCache.put(blocksKey, json.encodeToString(toStore).toByteArray(Charsets.UTF_8))
                }
                if (publishStatus) {
                    _recent.value = RecentPage(
                        translatedBlocks.map { it.original to it.translated },
                        profileName.ifBlank { profiles.defaultProfile()?.name.orEmpty() },
                        usedVision,
                    )
                }
                if (publishStatus) _status.value = Status.Working(running.value, Status.Stage.RENDERING)
                val rendered = PageRenderer.render(bitmap, translatedBlocks, style)
                val out = encode(rendered)
                cache.put(pageKey, out)
                if (publishStatus) _status.value = Status.Done(cached = false)
                out
            } finally {
                bitmap.recycle()
            }
        }
    }

    private class Outcome(val texts: List<String>, val usedVision: Boolean, val profileName: String)

    /** Sends the texts in batches; with vision, each batch carries the part of the page it belongs to. */
    private suspend fun translateAll(
        bitmap: Bitmap,
        blocks: List<TextBlock>,
        texts: List<String>,
        source: String,
        target: String,
    ): Outcome {
        val wantsVision = preferences.visionEnabled().get() && profiles.defaultProfile()?.supportsVision == true
        // Groups of indexes sent together, with the vertical band of the page they live in (vision only).
        val batchLimit = preferences.batchSize().get().coerceIn(MIN_BATCH, MAX_BATCH)
        val groupedIndexes: List<Pair<List<Int>, IntRange?>> = if (wantsVision) {
            val bandHeight = max(bitmap.width * 2, MIN_BAND_PX)
            val bands: List<Pair<List<Int>, IntRange>> = if (bitmap.height <= bandHeight * 13 / 10) {
                listOf(texts.indices.toList() to (0 until bitmap.height))
            } else {
                blocks.indices.groupBy { blocks[it].box.centerY() / bandHeight }.toSortedMap().map { (bandIndex, indexes) ->
                    indexes to (bandIndex * bandHeight until min(bitmap.height, (bandIndex + 1) * bandHeight))
                }
            }
            bands.flatMap { (indexes, range) -> indexes.chunked(batchLimit).map { it to range } }
        } else {
            texts.indices.chunked(batchLimit).map { it to null }
        }

        val speed = preferences.translationSpeed().get().coerceIn(0, 2)
        val delayBetweenBatches = when (speed) {
            0 -> 0L
            1 -> MEDIUM_BATCH_DELAY_MS
            else -> SLOW_BATCH_DELAY_MS
        }
        // Fast overlaps up to three provider batches; balanced overlaps two; slow is sequential.
        // Batch size controls the number of OCR blocks per request independently.
        val maxParallelBatches = when (speed) {
            0 -> 3
            1 -> 2
            else -> 1
        }
        val limiter = Semaphore(maxParallelBatches)
        val replies = coroutineScope {
            groupedIndexes.mapIndexed { batchIndex, (indexes, band) ->
                async {
                    if (batchIndex > 0 && delayBetweenBatches > 0L) {
                        delay(delayBetweenBatches * batchIndex)
                    }
                    limiter.withPermit {
                        val jpeg = band?.let { jpegOf(bitmap, it.first, it.last + 1) }
                        indexes to translator.translate(TranslateRequest(indexes.map { texts[it] }, source, target, jpeg))
                    }
                }
            }.awaitAll()
        }
        val result = arrayOfNulls<String>(texts.size)
        replies.forEach { (indexes, reply) ->
            indexes.forEachIndexed { n, i -> result[i] = reply.texts.getOrNull(n) }
        }
        if (result.any { it == null }) {
            throw PageTranslationException("The translation engine returned an incomplete batch; the page was not rendered")
        }
        val usedVision = replies.any { it.second.usedVision }
        val name = replies.lastOrNull()?.second?.profileName.orEmpty()
        return Outcome(result.map { it.orEmpty() }, usedVision, name)
    }

    /** A page band as JPEG, downscaled so the longest side stays within what vision models accept. */
    private fun jpegOf(bitmap: Bitmap, top: Int, bottom: Int): ByteArray {
        val band = Bitmap.createBitmap(bitmap, 0, top, bitmap.width, bottom - top)
        val longest = max(band.width, band.height)
        val scaled = if (longest > VISION_MAX_SIDE) {
            val ratio = VISION_MAX_SIDE.toFloat() / longest
            Bitmap.createScaledBitmap(band, max(1, (band.width * ratio).toInt()), max(1, (band.height * ratio).toInt()), true)
        } else {
            band
        }
        try {
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
            return out.toByteArray()
        } finally {
            if (scaled !== band) scaled.recycle()
            band.recycle()
        }
    }

    private fun isCjk(text: String) = ScriptDetector.detect(text).let {
        it == Script.JAPANESE || it == Script.CHINESE
    }

    private fun decode(bytes: ByteArray): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw PageTranslationException("Unsupported image format")
        }
        if (bounds.outWidth.toLong() * bounds.outHeight > MAX_PIXELS) {
            throw PageTranslationException("This image is too large to translate")
        }
        val options = BitmapFactory.Options().apply {
            inMutable = true
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?: throw PageTranslationException("Could not decode the image")
    }

    /** Very large lettering can defeat the recogniser, so an empty result is retried on a smaller copy. */
    private suspend fun recogniseWithRetry(bitmap: Bitmap, source: String): List<TextBlock> {
        val first = recogniseTall(bitmap, source)
        if (first.isNotEmpty() || bitmap.width < MIN_RETRY_WIDTH) return first
        val factor = 2
        val small = Bitmap.createScaledBitmap(bitmap, bitmap.width / factor, bitmap.height / factor, true)
        return try {
            recogniseTall(small, source).map { block ->
                val b = block.box
                TextBlock(Rect(b.left * factor, b.top * factor, b.right * factor, b.bottom * factor), block.text)
            }
        } finally {
            small.recycle()
        }
    }

    /** OCR in vertical strips so very long webtoon pages stay within ML Kit and memory limits. */
    private suspend fun recogniseTall(bitmap: Bitmap, source: String): List<TextBlock> {
        if (bitmap.height <= STRIP_HEIGHT + STRIP_OVERLAP) return ocr.recognise(bitmap, source)
        val all = ArrayList<TextBlock>()
        var y = 0
        while (y < bitmap.height) {
            val last = y + STRIP_HEIGHT + STRIP_OVERLAP >= bitmap.height
            val h = if (last) bitmap.height - y else STRIP_HEIGHT + STRIP_OVERLAP
            val strip = Bitmap.createBitmap(bitmap, 0, y, bitmap.width, h)
            try {
                for (block in ocr.recognise(strip, source)) {
                    val centre = block.box.centerY()
                    val keepFrom = if (y > 0) STRIP_OVERLAP / 2 else 0
                    val keepTo = if (last) h else h - STRIP_OVERLAP / 2
                    if (centre in keepFrom until keepTo) {
                        block.box.offset(0, y)
                        all.add(block)
                    }
                }
            } finally {
                strip.recycle()
            }
            if (last) break
            y += STRIP_HEIGHT
        }
        return all
    }

    private fun encode(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream(bitmap.byteCount / 8)
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            Bitmap.CompressFormat.JPEG
        }
        if (!bitmap.compress(format, 95, out)) throw PageTranslationException("Could not encode the translated page")
        return out.toByteArray()
    }

    private const val MAX_PIXELS = 40_000_000L
    private const val BLOCKS_CACHE_BYTES = 32L * 1024 * 1024
    private const val MIN_RETRY_WIDTH = 600
    private const val MIN_BATCH = 4
    private const val MAX_BATCH = 60
    private const val MEDIUM_BATCH_DELAY_MS = 180L
    private const val SLOW_BATCH_DELAY_MS = 500L
    private const val MIN_BAND_PX = 1200
    private const val VISION_MAX_SIDE = 1568
    private const val STRIP_HEIGHT = 2400
    private const val STRIP_OVERLAP = 240
}
