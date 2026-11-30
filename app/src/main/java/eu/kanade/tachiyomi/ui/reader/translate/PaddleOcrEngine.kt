package eu.kanade.tachiyomi.ui.reader.translate

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import logcat.LogPriority
import okhttp3.OkHttpClient
import okhttp3.Request
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Optional OCR with the open source PaddleOCR models (PP-OCR, Apache-2.0) run by ONNX Runtime.
 * Models are downloaded once from Hugging Face into app storage. Any failure (no network, bad model,
 * vertical text) falls back to [fallback] so the page is still read.
 */
class PaddleOcrEngine(
    private val context: Context,
    private val client: OkHttpClient,
    private val directory: File,
    private val fallback: OcrEngine,
) : OcrEngine {

    override val id = "paddle-v6-ort1.21.1"

    private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }
    private val sessions = HashMap<String, OrtSession>()
    private val dictionaries = HashMap<String, List<String>>()
    private val lock = Mutex()

    override suspend fun recognise(bitmap: Bitmap, sourceLanguage: String): List<TextBlock> {
        val blocks = try {
            lock.withLock { withIOContext { run(bitmap, sourceLanguage) } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logcat(LogPriority.WARN, e) { "PaddleOCR failed, using ML Kit" }
            null
        }
        return if (blocks.isNullOrEmpty()) fallback.recognise(bitmap, sourceLanguage) else blocks
    }

    private fun run(bitmap: Bitmap, language: String): List<TextBlock> {
        val det = session(PaddleOcrMath.DET_REPO)
        val recRepo = PaddleOcrMath.recognitionRepo(language)
        val rec = session(recRepo)
        val dictionary = dictionaries.getOrPut(recRepo) {
            PaddleOcrMath.parseDictionary(file(recRepo, "inference.yml").readText()).also {
                check(it.isNotEmpty()) { "Empty dictionary for $recRepo" }
            }
        }

        val boxes = detect(det, bitmap)
        if (boxes.isEmpty()) return emptyList()
        // Tall boxes are vertical text, which the horizontal recogniser cannot read.
        if (boxes.count { it.height > it.width * 1.5f } * 3 > boxes.size) error("Vertical text")

        val lines = ArrayList<TextBlock>()
        for (box in boxes.take(MAX_LINES)) {
            val (text, confidence) = recognise(rec, bitmap, box, dictionary)
            val clean = text.trim()
            if (clean.isEmpty() || confidence < MIN_CONFIDENCE || clean.none { it.isLetterOrDigit() }) continue
            lines.add(TextBlock(Rect(box.left, box.top, box.right, box.bottom), clean))
        }
        return PaddleOcrMath.mergeLines(lines)
    }

    private fun detect(session: OrtSession, bitmap: Bitmap): List<PaddleOcrMath.Box> {
        val scale = min(1f, DET_MAX_SIDE.toFloat() / max(bitmap.width, bitmap.height))
        val w = max(32, ceil(bitmap.width * scale / 32f).toInt() * 32)
        val h = max(32, ceil(bitmap.height * scale / 32f).toInt() * 32)
        val resized = Bitmap.createScaledBitmap(bitmap, w, h, true)
        val data = toTensorData(resized, w, h, DET_MEAN, DET_STD)
        if (resized !== bitmap) resized.recycle()
        OnnxTensor.createTensor(env, FloatBuffer.wrap(data), longArrayOf(1, 3, h.toLong(), w.toLong())).use { input ->
            session.run(mapOf(session.inputNames.first() to input)).use { out ->
                @Suppress("UNCHECKED_CAST")
                val map = (out[0].value as Array<Array<Array<FloatArray>>>)[0][0]
                val prob = FloatArray(w * h)
                for (y in 0 until h) System.arraycopy(map[y], 0, prob, y * w, w)
                val sx = bitmap.width.toFloat() / w
                val sy = bitmap.height.toFloat() / h
                return PaddleOcrMath.detectBoxes(prob, w, h).map {
                    PaddleOcrMath.Box(
                        (it.left * sx).roundToInt().coerceIn(0, bitmap.width),
                        (it.top * sy).roundToInt().coerceIn(0, bitmap.height),
                        (it.right * sx).roundToInt().coerceIn(0, bitmap.width),
                        (it.bottom * sy).roundToInt().coerceIn(0, bitmap.height),
                    )
                }.filter { it.width > 2 && it.height > 2 }
            }
        }
    }

    private fun recognise(
        session: OrtSession,
        bitmap: Bitmap,
        box: PaddleOcrMath.Box,
        dictionary: List<String>,
    ): Pair<String, Float> {
        val crop = Bitmap.createBitmap(bitmap, box.left, box.top, box.width, box.height)
        val w = (REC_HEIGHT * crop.width.toFloat() / crop.height).roundToInt().coerceIn(16, REC_MAX_WIDTH)
        val resized = Bitmap.createScaledBitmap(crop, w, REC_HEIGHT, true)
        val data = toTensorData(resized, w, REC_HEIGHT, REC_MEAN, REC_STD)
        if (resized !== crop) resized.recycle()
        crop.recycle()
        OnnxTensor.createTensor(env, FloatBuffer.wrap(data), longArrayOf(1, 3, REC_HEIGHT.toLong(), w.toLong()))
            .use { input ->
                session.run(mapOf(session.inputNames.first() to input)).use { out ->
                    @Suppress("UNCHECKED_CAST")
                    val scores = (out[0].value as Array<Array<FloatArray>>)[0]
                    return PaddleOcrMath.ctcDecode(scores, dictionary)
                }
            }
    }

    /** CHW float data in BGR order (the channel order PaddleOCR was trained with), normalised with [mean]/[std]. */
    private fun toTensorData(bitmap: Bitmap, w: Int, h: Int, mean: FloatArray, std: FloatArray): FloatArray {
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val plane = w * h
        val out = FloatArray(3 * plane)
        for (i in 0 until plane) {
            val p = pixels[i]
            val b = (p and 0xFF) / 255f
            val g = ((p shr 8) and 0xFF) / 255f
            val r = ((p shr 16) and 0xFF) / 255f
            out[i] = (b - mean[0]) / std[0]
            out[plane + i] = (g - mean[1]) / std[1]
            out[2 * plane + i] = (r - mean[2]) / std[2]
        }
        return out
    }

    private fun session(repo: String): OrtSession = sessions.getOrPut(repo) {
        OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(2)
            env.createSession(file(repo, "inference.onnx").absolutePath, options)
        }
    }

    /** Uses bundled assets when present; otherwise downloads each model once into app storage. */
    private fun file(repo: String, name: String): File {
        val target = File(directory, "${repo.substringAfter('/')}/$name")
        if (target.length() > 0) return target
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "$name.part")
        val bundledAsset = when {
            repo == PaddleOcrMath.DET_REPO && name == "inference.onnx" -> "paddle/models/det/inference.onnx"
            repo == PaddleOcrMath.DEFAULT_REC_REPO -> "paddle/models/rec/$name"
            else -> null
        }
        val copiedFromAssets = bundledAsset?.let { asset ->
            runCatching {
                context.assets.open(asset).use { input ->
                    tmp.outputStream().use { input.copyTo(it) }
                }
            }.isSuccess
        } == true
        if (!copiedFromAssets) {
            val request = Request.Builder().url(PaddleOcrMath.modelUrl(repo, name)).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("Model download failed: HTTP ${response.code} ($repo)")
                val body = response.body
                tmp.outputStream().use { body.byteStream().copyTo(it) }
            }
        }
        target.delete()
        check(tmp.renameTo(target)) { "Could not store model $repo" }
        return target
    }

    private companion object {
        const val DET_MAX_SIDE = 960
        const val REC_HEIGHT = 48
        const val REC_MAX_WIDTH = 1600
        const val MAX_LINES = 80
        const val MIN_CONFIDENCE = 0.5f
        val DET_MEAN = floatArrayOf(0.406f, 0.456f, 0.485f)
        val DET_STD = floatArrayOf(0.225f, 0.224f, 0.229f)
        val REC_MEAN = floatArrayOf(0.5f, 0.5f, 0.5f)
        val REC_STD = floatArrayOf(0.5f, 0.5f, 0.5f)
    }
}
