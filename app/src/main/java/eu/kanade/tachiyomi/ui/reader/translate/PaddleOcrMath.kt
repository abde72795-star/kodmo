package eu.kanade.tachiyomi.ui.reader.translate

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Pure helpers of the PaddleOCR pipeline (no Android, no ONNX), so they can be unit tested. */
object PaddleOcrMath {

    const val DET_REPO = "PaddlePaddle/PP-OCRv6_tiny_det_onnx"
    const val DEFAULT_REC_REPO = "PaddlePaddle/PP-OCRv6_tiny_rec_onnx"

    private val latinLanguages = setOf(
        "fr", "es", "de", "it", "pt", "nl", "pl", "tr", "id", "vi", "ro", "cs", "sv", "hu", "ms", "fi", "da", "no",
    )

    /** Recognition model repository for the source language ("auto", Japanese, Chinese and English use the default). */
    fun recognitionRepo(language: String): String = when {
        language == "ko" -> "PaddlePaddle/korean_PP-OCRv5_mobile_rec_onnx"
        language == "ar" -> "PaddlePaddle/arabic_PP-OCRv5_mobile_rec_onnx"
        language == "ru" || language == "uk" || language == "bg" -> "PaddlePaddle/cyrillic_PP-OCRv5_mobile_rec_onnx"
        language == "el" -> "PaddlePaddle/el_PP-OCRv5_mobile_rec_onnx"
        language == "th" -> "PaddlePaddle/th_PP-OCRv5_mobile_rec_onnx"
        language == "hi" -> "PaddlePaddle/devanagari_PP-OCRv5_mobile_rec_onnx"
        language == "ta" -> "PaddlePaddle/ta_PP-OCRv5_mobile_rec_onnx"
        language == "te" -> "PaddlePaddle/te_PP-OCRv5_mobile_rec_onnx"
        language in latinLanguages -> "PaddlePaddle/latin_PP-OCRv5_mobile_rec_onnx"
        else -> DEFAULT_REC_REPO
    }

    fun modelUrl(repo: String, file: String) = "https://huggingface.co/$repo/resolve/main/$file"

    /** Reads the `character_dict` list of a PaddleOCR `inference.yml`. */
    fun parseDictionary(yml: String): List<String> {
        val lines = yml.lines()
        val start = lines.indexOfFirst { it.trim() == "character_dict:" }
        if (start < 0) return emptyList()
        val chars = ArrayList<String>()
        for (i in start + 1 until lines.size) {
            val line = lines[i]
            val m = ITEM.matchEntire(line) ?: if (line.isBlank()) continue else break
            val item = m.groupValues[1]
            chars.add(unquote(item.drop(1)).ifEmpty { " " })
        }
        return chars
    }

    private val ITEM = Regex("""^\s*-(| .*)$""")

    private fun unquote(raw: String): String {
        if (raw.length >= 2 && raw.first() == '\'' && raw.last() == '\'') {
            return raw.substring(1, raw.length - 1).replace("''", "'")
        }
        if (raw.length >= 2 && raw.first() == '"' && raw.last() == '"') {
            return raw.substring(1, raw.length - 1).replace("\\\\", "\u0000").replace("\\\"", "\"").replace("\u0000", "\\")
        }
        return raw
    }

    /**
     * CTC greedy decoding. [scores] holds [steps] x [classes] values, class 0 is the blank,
     * class i (i >= 1) is `dictionary[i - 1]`, an extra last class is a space.
     * Returns the text and the mean confidence of the emitted characters.
     */
    fun ctcDecode(scores: Array<FloatArray>, dictionary: List<String>): Pair<String, Float> {
        val sb = StringBuilder()
        var last = -1
        var sum = 0f
        var count = 0
        for (step in scores) {
            var best = 0
            var bestValue = step[0]
            for (c in 1 until step.size) {
                if (step[c] > bestValue) {
                    bestValue = step[c]
                    best = c
                }
            }
            if (best != 0 && best != last) {
                val ch = when {
                    best - 1 < dictionary.size -> dictionary[best - 1]
                    best - 1 == dictionary.size -> " "
                    else -> ""
                }
                sb.append(ch)
                sum += bestValue
                count++
            }
            last = best
        }
        return sb.toString() to if (count == 0) 0f else sum / count
    }

    class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = right - left
        val height get() = bottom - top
    }

    /**
     * DB post-processing: threshold the probability map [prob] (width [w] x height [h], row major),
     * take 4-connected components as text regions, drop weak or tiny ones and grow each box
     * (the map only covers the shrunk core of the text).
     */
    fun detectBoxes(
        prob: FloatArray,
        w: Int,
        h: Int,
        threshold: Float = 0.3f,
        minScore: Float = 0.6f,
        unclip: Float = 1.5f,
        minSize: Int = 3,
    ): List<Box> {
        val seen = BooleanArray(w * h)
        val stack = IntArray(w * h)
        val boxes = ArrayList<Box>()
        for (start in 0 until w * h) {
            if (seen[start] || prob[start] <= threshold) continue
            var sp = 0
            stack[sp++] = start
            seen[start] = true
            var minX = w
            var minY = h
            var maxX = 0
            var maxY = 0
            var sum = 0f
            var n = 0
            while (sp > 0) {
                val p = stack[--sp]
                val x = p % w
                val y = p / w
                sum += prob[p]
                n++
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                if (x > 0) {
                    val q = p - 1
                    if (!seen[q] && prob[q] > threshold) {
                        seen[q] = true
                        stack[sp++] = q
                    }
                }
                if (x < w - 1) {
                    val q = p + 1
                    if (!seen[q] && prob[q] > threshold) {
                        seen[q] = true
                        stack[sp++] = q
                    }
                }
                if (y > 0) {
                    val q = p - w
                    if (!seen[q] && prob[q] > threshold) {
                        seen[q] = true
                        stack[sp++] = q
                    }
                }
                if (y < h - 1) {
                    val q = p + w
                    if (!seen[q] && prob[q] > threshold) {
                        seen[q] = true
                        stack[sp++] = q
                    }
                }
            }
            val bw = maxX - minX + 1
            val bh = maxY - minY + 1
            if (min(bw, bh) < minSize || sum / n < minScore) continue
            val d = (bw * bh * unclip / (2f * (bw + bh))).roundToInt()
            boxes.add(Box(max(0, minX - d), max(0, minY - d), min(w, maxX + 1 + d), min(h, maxY + 1 + d)))
        }
        return boxes
    }

    /**
     * Groups recognised text lines into speech bubbles / captions: lines that overlap horizontally,
     * follow each other closely and have similar height are joined.
     */
    fun mergeLines(lines: List<TextBlock>): List<TextBlock> {
        val groups = ArrayList<MutableList<TextBlock>>()
        for (line in lines.sortedWith(compareBy({ it.box.top }, { it.box.left }))) {
            val target = groups.firstOrNull { g -> g.any { belongs(it, line) } }
            if (target != null) target.add(line) else groups.add(mutableListOf(line))
        }
        return groups.map { g ->
            val ordered = g.sortedWith(compareBy({ it.box.top }, { it.box.left }))
            val box = android.graphics.Rect(ordered[0].box)
            ordered.forEach { box.union(it.box) }
            val text = StringBuilder()
            for (b in ordered) {
                if (text.isNotEmpty()) {
                    val cjk = b.text.first().code >= 0x2E80 || text.last().code >= 0x2E80
                    if (!cjk) text.append(' ')
                }
                text.append(b.text)
            }
            TextBlock(box, text.toString())
        }
    }

    private fun belongs(a: TextBlock, b: TextBlock): Boolean {
        val ra = a.box
        val rb = b.box
        val overlap = min(ra.right, rb.right) - max(ra.left, rb.left)
        if (overlap < 0.3f * min(ra.width(), rb.width())) return false
        val gap = max(ra.top, rb.top) - min(ra.bottom, rb.bottom)
        val ha = ra.height().coerceAtLeast(1)
        val hb = rb.height().coerceAtLeast(1)
        val ratio = max(ha, hb).toFloat() / min(ha, hb)
        return gap <= 0.9f * min(ha, hb) && ratio <= 1.7f
    }
}
