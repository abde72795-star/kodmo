package eu.kanade.tachiyomi.ui.reader.translate.free

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test

class DeepLWebEngineTest {

    @Test
    fun `parses a list answer in the same order`() {
        val body = """{"jsonrpc":"2.0","id":1,"result":{"texts":[{"text":"Hello"},{"text":"World"}],"lang":"JA"}}"""
        DeepLWebEngine.parse(body, 2) shouldBe listOf("Hello", "World")
    }

    @Test
    fun `a wrong count or an error is rejected so the fallback engine takes over`() {
        shouldThrow<EngineException> { DeepLWebEngine.parse("""{"result":{"texts":[{"text":"a"}]}}""", 2) }
        shouldThrow<EngineException> { DeepLWebEngine.parse("""{"error":{"message":"Too many requests"}}""", 1) }
        shouldThrow<EngineException> { DeepLWebEngine.parse("not json", 1) }
    }

    @Test
    fun `the request keeps every text in order and names the languages`() {
        val body = DeepLWebEngine.payload(listOf("a", "b", "c"), "ja", "en", 1_000_001L)
        body shouldContain "\"target_lang\":\"EN-US\""
        body shouldContain "\"source_lang_user_selected\":\"JA\""
        (body.indexOf("\"a\"") < body.indexOf("\"b\"")) shouldBe true
        (body.indexOf("\"b\"") < body.indexOf("\"c\"")) shouldBe true
    }

    @Test
    fun `the engine is registered and tried as a fallback`() {
        FreeEngineIds.fallbackOrder.contains(FreeEngineIds.DEEPL_WEB) shouldBe true
    }
}
