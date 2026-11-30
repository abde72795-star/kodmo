package eu.kanade.tachiyomi.ui.reader.translate.flow

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class BatchPlannerTest {

    private val roomy = EngineLimits(maxItems = 1_000, maxChars = 1_000_000, maxItemChars = 1_000_000)

    private fun page(chapter: String, index: Int, count: Int, text: String = "line") =
        (0 until count).map { TextItem(chapter, index, it, "$text $index.$it", 0, it * 10, 100, it * 10 + 8, it) }

    @Test
    fun `the three levels really change the size of the requests`() {
        val items = page("c1", 0, 40)
        BatchPlanner.plan(items, BatchLevel.SMALL, roomy).map { it.items.size } shouldBe listOf(6, 6, 6, 6, 6, 6, 4)
        BatchPlanner.plan(items, BatchLevel.MEDIUM, roomy).map { it.items.size } shouldBe listOf(24, 16)
        BatchPlanner.plan(items, BatchLevel.LARGE, roomy).map { it.items.size } shouldBe listOf(40)
    }

    @Test
    fun `the levels also decide how many neighbouring pages share a request`() {
        val items = (0 until 4).flatMap { page("c1", it, 5) }
        BatchPlanner.plan(items, BatchLevel.SMALL, roomy).map { it.pages } shouldBe listOf(listOf(0), listOf(1), listOf(2), listOf(3))
        BatchPlanner.plan(items, BatchLevel.MEDIUM, roomy).map { it.pages } shouldBe listOf(listOf(0, 1), listOf(2, 3))
        BatchPlanner.plan(items, BatchLevel.LARGE, roomy).map { it.pages } shouldBe listOf(listOf(0, 1, 2, 3))
    }

    @Test
    fun `reading order and ids are kept even when the input is shuffled`() {
        val ordered = (0 until 3).flatMap { page("c1", it, 4) }
        val shuffled = ordered.shuffled(java.util.Random(7))
        val planned = BatchPlanner.plan(shuffled, BatchLevel.LARGE, roomy).flatMap { it.items }
        planned.map { it.id } shouldBe ordered.map { it.id }
        planned.map { it.id }.toSet().size shouldBe planned.size
    }

    @Test
    fun `the engine limit wins when it is smaller than the level`() {
        val items = page("c1", 0, 40)
        val tight = EngineLimits(maxItems = 10, maxChars = 1_000_000, maxItemChars = 100)
        BatchPlanner.plan(items, BatchLevel.LARGE, tight).map { it.items.size } shouldBe listOf(10, 10, 10, 10)
        val short = EngineLimits(maxItems = 1_000, maxChars = 60, maxItemChars = 100)
        BatchPlanner.plan(items, BatchLevel.LARGE, short).all { it.chars <= 60 } shouldBe true
    }

    @Test
    fun `chapters are never mixed and unrelated far apart pages are not merged`() {
        val items = page("c1", 0, 2) + page("c2", 1, 2) + page("c1", 9, 2)
        val batches = BatchPlanner.plan(items, BatchLevel.LARGE, roomy)
        batches.map { b -> b.items.map { it.chapterKey }.distinct() } shouldBe listOf(listOf("c1"), listOf("c1"), listOf("c2"))
        batches.map { it.pages } shouldBe listOf(listOf(0), listOf(9), listOf(1))
    }

    @Test
    fun `the example dialogue of the brief goes out as one request with ids and order intact`() {
        val lines = listOf("Where were you?", "I was looking for you.", "I waited for you for a long time.", "I cannot explain what happened now.")
        val items = lines.mapIndexed { i, t -> TextItem("c1", 0, i, t, 0, i * 20, 50, i * 20 + 15, i) }
        val batches = BatchPlanner.plan(items, BatchLevel.MEDIUM, roomy)
        batches.size shouldBe 1
        batches[0].items.map { it.text } shouldBe lines
        batches[0].items.map { it.order } shouldBe listOf(0, 1, 2, 3)
    }

    @Test
    fun `empty input and unknown ids`() {
        BatchPlanner.plan(emptyList(), BatchLevel.LARGE, roomy) shouldBe emptyList()
        BatchLevel.fromId("nonsense") shouldBe BatchLevel.MEDIUM
        SpeedLevel.fromId("nonsense") shouldBe SpeedLevel.MEDIUM
        (BatchLevel.SMALL.maxChars < BatchLevel.MEDIUM.maxChars && BatchLevel.MEDIUM.maxChars < BatchLevel.LARGE.maxChars) shouldBe true
        (SpeedLevel.SLOW.maxConcurrent < SpeedLevel.FAST.maxConcurrent && SpeedLevel.SLOW.minIntervalMs > SpeedLevel.FAST.minIntervalMs) shouldBe true
    }
}
