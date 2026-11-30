package eu.kanade.tachiyomi.ui.reader.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class PaddleOcrMathTest {

    @Test
    fun `dictionary is read from yml including space and dash items`() {
        val yml = """
            PostProcess:
              name: CTCLabelDecode
              character_dict:
              - a
              - '''
              - "\""
              - -
              -${' '}
              - b
            Other: 1
        """.trimIndent()
        PaddleOcrMath.parseDictionary(yml) shouldBe listOf("a", "'", "\"", "-", " ", "b")
    }

    @Test
    fun `ctc decode drops blanks and repeats`() {
        val dict = listOf("a", "b")
        fun step(c: Int) = FloatArray(4).also { it[c] = 0.9f }
        // blank a a blank a b b -> "aab"
        val (text, conf) = PaddleOcrMath.ctcDecode(arrayOf(step(0), step(1), step(1), step(0), step(1), step(2), step(2)), dict)
        text shouldBe "aab"
        (kotlin.math.abs(conf - 0.9f) < 0.001f) shouldBe true
    }

    @Test
    fun `last class is a space`() {
        val dict = listOf("a")
        val s = arrayOf(FloatArray(3).also { it[1] = 1f }, FloatArray(3).also { it[2] = 1f })
        PaddleOcrMath.ctcDecode(s, dict).first shouldBe "a "
    }

    @Test
    fun `detection finds two regions and ignores noise`() {
        val w = 40
        val h = 20
        val prob = FloatArray(w * h)
        fun fill(x0: Int, y0: Int, x1: Int, y1: Int, v: Float) {
            for (y in y0..y1) for (x in x0..x1) prob[y * w + x] = v
        }
        fill(2, 5, 12, 9, 0.9f)
        fill(25, 5, 35, 9, 0.9f)
        fill(20, 15, 20, 15, 0.9f) // single pixel noise
        val boxes = PaddleOcrMath.detectBoxes(prob, w, h)
        boxes.size shouldBe 2
        (boxes[0].left <= 2 && boxes[0].right >= 13) shouldBe true
    }

    @Test
    fun `model repository follows the language`() {
        PaddleOcrMath.recognitionRepo("ko") shouldBe "PaddlePaddle/korean_PP-OCRv5_mobile_rec_onnx"
        PaddleOcrMath.recognitionRepo("fr") shouldBe "PaddlePaddle/latin_PP-OCRv5_mobile_rec_onnx"
        PaddleOcrMath.recognitionRepo("auto") shouldBe PaddleOcrMath.DEFAULT_REC_REPO
        PaddleOcrMath.modelUrl("A/b", "x.onnx") shouldBe "https://huggingface.co/A/b/resolve/main/x.onnx"
    }
}
