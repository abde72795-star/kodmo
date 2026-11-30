package eu.kanade.tachiyomi.ui.reader.translate.flow

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class BatchCodecTest {

    @Test
    fun `encode then decode returns the same texts in order`() {
        val texts = listOf("Where were you?", "I was looking\nfor you.", "x")
        val packed = BatchCodec.encode(texts)
        BatchCodec.decode(packed, 3) shouldBe listOf("Where were you?", "I was looking for you.", "x")
    }

    @Test
    fun `a reply with a lost, repeated or reordered marker is rejected`() {
        BatchCodec.decode("⟦1⟧ a\n⟦3⟧ c", 3) shouldBe null
        BatchCodec.decode("⟦2⟧ b\n⟦1⟧ a", 2) shouldBe null
        BatchCodec.decode("⟦1⟧ a\n⟦1⟧ a", 2) shouldBe null
        BatchCodec.decode("no markers at all", 2) shouldBe null
    }

    @Test
    fun `markers survive spacing changes made by an engine`() {
        BatchCodec.decode("⟦ 1 ⟧ uno\n⟦2⟧dos", 2) shouldBe listOf("uno", "dos")
    }

    @Test
    fun `long text is split at sentence ends and nothing is lost`() {
        val text = "One two three. Four five six. Seven eight nine. Ten eleven twelve."
        val parts = TextSplitter.split(text, 30)
        parts.all { it.length <= 30 } shouldBe true
        parts.joinToString(" ") shouldBe text
        TextSplitter.split("short", 30) shouldBe listOf("short")
        TextSplitter.split("a".repeat(100), 30).joinToString("") shouldBe "a".repeat(100)
    }
}
