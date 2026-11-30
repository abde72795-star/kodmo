package eu.kanade.tachiyomi.ui.reader.translate

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Build
import eu.kanade.tachiyomi.ui.reader.translate.ai.AiProfileStore
import eu.kanade.tachiyomi.ui.reader.translate.flow.BatchLevel
import eu.kanade.tachiyomi.ui.reader.translate.flow.BatchReply
import eu.kanade.tachiyomi.ui.reader.translate.flow.EngineLimits
import eu.kanade.tachiyomi.ui.reader.translate.flow.PageRef
import eu.kanade.tachiyomi.ui.reader.translate.flow.PageText
import eu.kanade.tachiyomi.ui.reader.translate.flow.RequestScheduler
import eu.kanade.tachiyomi.ui.reader.translate.flow.SharedWork
import eu.kanade.tachiyomi.ui.reader.translate.flow.SpeedLevel
import eu.kanade.tachiyomi.ui.reader.translate.flow.TranslationCoordinator
import eu.kanade.tachiyomi.ui.reader.translate.font.FontStore
import eu.kanade.tachiyomi.ui.reader.translate.free.FreeTranslator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import logcat.LogPriority
import okio.Buffer
import okio.BufferedSource
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.injectLazy
import java.io.ByteArrayOutputStream
import java.io.File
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
        data class Working(val pages: Int) : Status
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
    )

    /** Recognised text and its translation, kept apart from the drawn image so a new font needs no new request. */
    private val blocksCache: TranslatedPageCache by lazy {
        TranslatedPageCache(File(application.cacheDir, "translated_blocks"), maxBytes = { BLOCKS_CACHE_BYTES })
    }

    fun clearCaches() {
        cache.clear()
        blocksCache.clear()
    }

    private val paddleOcr by lazy { PaddleOcrEngine(application) }
    private val mlKitOcr by lazy { MlKitOcrEngine() }
    private val automaticOcr by lazy { FallbackOcrEngine(paddleOcr, mlKitOcr) }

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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val free: FreeTranslator by injectLazy()

    private val speed: SpeedLevel get() = SpeedLevel.fromId(preferences.speedLevel().get())
    private val level: BatchLevel get() = BatchLevel.fromId(preferences.batchLevel().get())

    /**
     * Network requests (all engines) wait here. The speed bar decides how many run together and how far
     * apart they start; the page nearest to the one being read always goes first.
     */
    val networkScheduler: RequestScheduler by lazy {
        RequestScheduler(scope, maxConcurrent = { speed.maxConcurrent }, minIntervalMs = { speed.minIntervalMs })
    }

    /** OCR and drawing are memory heavy: one page at a time, nearest page first. Never held while waiting for the network. */
    private val ocrGate: RequestScheduler by lazy { RequestScheduler(scope, maxConcurrent = { 1 }, minIntervalMs = { 0L }) }

    /** Gathers the text of consecutive pages into batches sized by the amount-of-text bar. */
    val coordinator: TranslationCoordinator by lazy {
        TranslationCoordinator(
            scope = scope,
            level = { level },
            limits = { if (translator.isOnline()) free.limits() else EngineLimits(MAX_BATCH, AI_BATCH_CHARS, AI_ITEM_CHARS) },
            scheduler = networkScheduler,
            execute = { texts, source, target ->
                val reply = translator.translate(TranslateRequest(texts, source, target, null))
                BatchReply(reply.texts, reply.profileName)
            },
        )
    }

    /** A page asked for by the reader and by the background preparation at once is translated only once. */
    private val sharedPages = SharedWork<String, Rendered>(scope)

    private class Rendered(val bytes: ByteArray, val cached: Boolean)

    /**
     * Returns the translated image for [source], or null when the page cannot or need not be translated
     * (the reader then shows the original). Failures are reported through [status].
     */
    suspend fun translate(source: BufferedSource, ref: PageRef? = null): BufferedSource? {
        val bytes = withIOContext { source.peek().readByteArray() }
        return translateBytes(bytes, ref)?.let { Buffer().write(it) }
    }

    /** [ref] says which page of which chapter this is, so neighbouring pages can share a request. */
    suspend fun translateBytes(bytes: ByteArray, ref: PageRef? = null, background: Boolean = false): ByteArray? {
        // Pages prepared in the background never change the status line or raise errors of their own.
        if (!background) {
            running.update { it + 1 }
            _status.value = Status.Working(running.value)
        }
        ref?.let { coordinator.pageEntered(it) }
        try {
            val result = withIOContext { run(bytes, ref) }
            if (!background) _status.value = Status.Done(result.cached)
            return result.bytes
        } catch (e: CancellationException) {
            throw e
        } catch (e: PageTranslationException) {
            logcat(LogPriority.WARN, e) { "Page translation failed" }
            if (!background) _status.value = Status.Failed(e.message ?: "Translation failed")
            return null
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "Page translation failed" }
            if (!background) _status.value = Status.Failed(e.message ?: e.javaClass.simpleName)
            return null
        } finally {
            ref?.let { coordinator.pageLeft(it) }
            if (!background) {
                val left = running.updateAndGet { it - 1 }
                if (left == 0 && _status.value is Status.Working) _status.value = Status.Idle
            }
        }
    }

    private class Keys(val source: String, val target: String, val pageKey: String, val blocksKey: String)

    private suspend fun run(bytes: ByteArray, ref: PageRef?): Rendered {
        val source = preferences.sourceLanguage().get()
        val target = preferences.targetLanguage().get()
        val style = textStyle.renderStyle(target, fonts)
        val signature = translator.signature()
        val imageHash = TranslatedPageCache.sha256(bytes)
        val pageKey = TranslatedPageCache.key(imageHash, ocr.id, source, target, signature, PageRenderer.VERSION, style)
        cache.get(pageKey)?.let { return Rendered(it, cached = true) }
        // Same text, new font/colour: redraw from the stored translation without asking the provider again.
        val blocksKey = TranslatedPageCache.sha256("$imageHash|${ocr.id}|$source|$target|$signature")
        val keys = Keys(source, target, pageKey, blocksKey)
        val pageRef = ref ?: PageRef("single:$imageHash", 0)
        return sharedPages.run(pageKey) { process(bytes, pageRef, keys, style) }
    }

    /** What the first stage (decode and OCR) found. */
    private sealed interface Prepared {
        class Cached(val bytes: ByteArray) : Prepared
        data object NoText : Prepared
        class Stored(val blocks: List<TranslatedBlock>) : Prepared
        class Fresh(val blocks: List<TextBlock>, val texts: List<String>) : Prepared
    }

    private suspend fun process(bytes: ByteArray, ref: PageRef, keys: Keys, style: RenderStyle): Rendered {
        val priority = { coordinator.distanceOf(ref.chapterKey, ref.index) }
        val wantsVision = preferences.visionEnabled().get() && profiles.defaultProfile()?.supportsVision == true
        if (wantsVision && !translator.isOnline()) {
            // Vision needs the picture while translating, so this path keeps the bitmap for the whole page.
            return ocrGate.submit(priority) { processWithVision(bytes, ref, keys, style) }
        }

        // Stage 1: decode and OCR (memory heavy, one page at a time, nearest first).
        val prepared = ocrGate.submit(priority) { recognise(bytes, keys) }
        val translatedBlocks: List<TranslatedBlock>
        var profileName = ""
        when (prepared) {
            is Prepared.Cached -> return Rendered(prepared.bytes, cached = true)
            Prepared.NoText -> throw PageTranslationException("No text found in this page")
            is Prepared.Stored -> translatedBlocks = prepared.blocks
            is Prepared.Fresh -> {
                // Stage 2: translation. No gate is held, so the next pages can be recognised meanwhile.
                val pageTexts = prepared.blocks.mapIndexed { i, b ->
                    PageText(prepared.texts[i], b.box.left, b.box.top, b.box.right, b.box.bottom)
                }
                val translation = coordinator.translate(ref, pageTexts, keys.source, keys.target)
                profileName = translation.engineName
                translatedBlocks = prepared.blocks.mapIndexed { i, b -> TranslatedBlock(b.box, b.text, translation.texts[i]) }
                storeBlocks(keys.blocksKey, translatedBlocks)
            }
        }
        _recent.value = RecentPage(
            translatedBlocks.map { it.original to it.translated },
            profileName.ifBlank { profiles.defaultProfile()?.name.orEmpty() },
            false,
        )
        // Stage 3: draw the translation on the page.
        val out = ocrGate.submit(priority) {
            val bitmap = decode(bytes)
            try {
                val rendered = PageRenderer.render(bitmap, translatedBlocks, style)
                encode(rendered).also { cache.put(keys.pageKey, it) }
            } finally {
                bitmap.recycle()
            }
        }
        return Rendered(out, cached = false)
    }

    private suspend fun recognise(bytes: ByteArray, keys: Keys): Prepared {
        cache.get(keys.pageKey)?.let { return Prepared.Cached(it) }
        val stored = blocksCache.get(keys.blocksKey)?.let {
            runCatching { json.decodeFromString<List<StoredBlock>>(String(it, Charsets.UTF_8)) }.getOrNull()
        }
        if (stored != null) {
            return Prepared.Stored(stored.map { TranslatedBlock(Rect(it.left, it.top, it.right, it.bottom), it.original, it.translated) })
        }
        val bitmap = decode(bytes)
        try {
            val blocks = recogniseWithRetry(bitmap, keys.source)
            if (blocks.isEmpty()) return Prepared.NoText
            val texts = blocks.map { if (isCjk(it.text)) it.text.replace("\n", "") else it.text.replace('\n', ' ') }
            return Prepared.Fresh(blocks, texts)
        } finally {
            bitmap.recycle()
        }
    }

    private fun storeBlocks(blocksKey: String, blocks: List<TranslatedBlock>) {
        val toStore = blocks.map { StoredBlock(it.box.left, it.box.top, it.box.right, it.box.bottom, it.original, it.translated) }
        blocksCache.put(blocksKey, json.encodeToString(toStore).toByteArray(Charsets.UTF_8))
    }

    /** The path for a vision capable AI model: the page image travels with the text, band by band. */
    private suspend fun processWithVision(bytes: ByteArray, ref: PageRef, keys: Keys, style: RenderStyle): Rendered {
        cache.get(keys.pageKey)?.let { return Rendered(it, cached = true) }
        val bitmap = decode(bytes)
        try {
            val stored = blocksCache.get(keys.blocksKey)?.let {
                runCatching { json.decodeFromString<List<StoredBlock>>(String(it, Charsets.UTF_8)) }.getOrNull()
            }
            val translatedBlocks: List<TranslatedBlock>
            var usedVision = false
            var profileName = ""
            if (stored != null) {
                translatedBlocks = stored.map { TranslatedBlock(Rect(it.left, it.top, it.right, it.bottom), it.original, it.translated) }
            } else {
                val blocks = recogniseWithRetry(bitmap, keys.source)
                if (blocks.isEmpty()) throw PageTranslationException("No text found in this page")
                val texts = blocks.map { if (isCjk(it.text)) it.text.replace("\n", "") else it.text.replace('\n', ' ') }
                val outcome = translateAllWithVision(ref, bitmap, blocks, texts, keys.source, keys.target)
                usedVision = outcome.usedVision
                profileName = outcome.profileName
                translatedBlocks = blocks.mapIndexed { i, b -> TranslatedBlock(b.box, b.text, outcome.texts[i]) }
                storeBlocks(keys.blocksKey, translatedBlocks)
            }
            _recent.value = RecentPage(
                translatedBlocks.map { it.original to it.translated },
                profileName.ifBlank { profiles.defaultProfile()?.name.orEmpty() },
                usedVision,
            )
            val rendered = PageRenderer.render(bitmap, translatedBlocks, style)
            val out = encode(rendered)
            cache.put(keys.pageKey, out)
            return Rendered(out, cached = false)
        } finally {
            bitmap.recycle()
        }
    }

    private class Outcome(val texts: List<String>, val usedVision: Boolean, val profileName: String)

    /** Vision: each request carries the part of the page its texts live in. The speed bar paces the requests. */
    private suspend fun translateAllWithVision(
        ref: PageRef,
        bitmap: Bitmap,
        blocks: List<TextBlock>,
        texts: List<String>,
        source: String,
        target: String,
    ): Outcome {
        val result = arrayOfNulls<String>(texts.size)
        var usedVision = false
        var name = ""
        val band = max(bitmap.width * 2, MIN_BAND_PX)
        val groups: List<Pair<List<Int>, IntRange>> = if (bitmap.height <= band * 13 / 10) {
            listOf(texts.indices.toList() to (0 until bitmap.height))
        } else {
            blocks.indices.groupBy { blocks[it].box.centerY() / band }.toSortedMap().map { (i, idx) ->
                idx to (i * band until min(bitmap.height, (i + 1) * band))
            }
        }
        for ((indexes, bandRange) in groups) {
            val jpeg = jpegOf(bitmap, bandRange.first, bandRange.last + 1)
            val reply = networkScheduler.submit({ coordinator.distanceOf(ref.chapterKey, ref.index) }) {
                translator.translate(TranslateRequest(indexes.map { texts[it] }, source, target, jpeg))
            }
            usedVision = usedVision || reply.usedVision
            name = reply.profileName
            indexes.forEachIndexed { n, i -> result[i] = reply.texts[n] }
        }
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
    private const val MAX_BATCH = 60
    private const val AI_BATCH_CHARS = 12_000
    private const val AI_ITEM_CHARS = 4_000
    private const val MIN_BAND_PX = 1200
    private const val VISION_MAX_SIDE = 1568
    private const val STRIP_HEIGHT = 2400
    private const val STRIP_OVERLAP = 240
}
