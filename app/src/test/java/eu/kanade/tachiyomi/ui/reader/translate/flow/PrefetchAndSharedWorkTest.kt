package eu.kanade.tachiyomi.ui.reader.translate.flow

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class PrefetchAndSharedWorkTest {

    @Test
    fun `prefetch window follows the speed level and never passes the last page`() {
        PrefetchWindow.select(shown = 3, total = 100, ahead = SpeedLevel.SLOW.prefetchPages) shouldBe listOf(4, 5)
        PrefetchWindow.select(shown = 3, total = 100, ahead = SpeedLevel.MEDIUM.prefetchPages) shouldBe listOf(4, 5, 6, 7)
        PrefetchWindow.select(shown = 3, total = 100, ahead = SpeedLevel.FAST.prefetchPages) shouldBe (4..11).toList()
        PrefetchWindow.select(shown = 8, total = 10, ahead = 8) shouldBe listOf(9)
        PrefetchWindow.select(shown = 9, total = 10, ahead = 8) shouldBe emptyList()
        PrefetchWindow.select(shown = 0, total = 0, ahead = 8) shouldBe emptyList()
    }

    @Test
    fun `two callers asking for the same page share one run`() = runTest {
        val shared = SharedWork<String, Int>(backgroundScope)
        var runs = 0
        val gate = CompletableDeferred<Unit>()
        val a = async {
            shared.run("page") {
                runs++
                gate.await()
                42
            }
        }
        val b = async {
            shared.run("page") {
                runs++
                gate.await()
                43
            }
        }
        advanceUntilIdle()
        gate.complete(Unit)
        a.await() shouldBe 42
        b.await() shouldBe 42
        runs shouldBe 1
    }

    @Test
    fun `work nobody waits for any more is cancelled`() = runTest {
        val shared = SharedWork<String, Int>(backgroundScope)
        var finished = false
        val gate = CompletableDeferred<Unit>()
        val a = async {
            shared.run("page") {
                gate.await()
                finished = true
                1
            }
        }
        advanceUntilIdle()
        a.cancel()
        advanceUntilIdle()
        gate.complete(Unit)
        advanceUntilIdle()
        finished shouldBe false
    }
}
