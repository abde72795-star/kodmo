package eu.kanade.tachiyomi.ui.reader.translate.flow

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class RequestSchedulerTest {

    private fun TestScope.scheduler(level: SpeedLevel) = RequestScheduler(
        scope = backgroundScope,
        maxConcurrent = { level.maxConcurrent },
        minIntervalMs = { level.minIntervalMs },
        now = { currentTime },
    )

    /** Runs 8 jobs of 1000 ms each and reports (peak concurrency, start times). */
    private suspend fun TestScope.drive(level: SpeedLevel): Pair<Int, List<Long>> {
        val s = scheduler(level)
        val starts = java.util.Collections.synchronizedList(ArrayList<Long>())
        (0 until 8).map { i ->
            async {
                s.submit({ i }) {
                    starts.add(currentTime)
                    delay(1000)
                }
            }
        }.awaitAll()
        return s.peakInFlight to starts.sorted()
    }

    @Test
    fun `slow runs one request at a time with long gaps`() = runTest {
        val (peak, starts) = drive(SpeedLevel.SLOW)
        peak shouldBe 1
        starts.zipWithNext { a, b -> b - a }.all { it >= SpeedLevel.SLOW.minIntervalMs } shouldBe true
    }

    @Test
    fun `fast runs several together and finishes sooner than slow`() = runTest {
        val t0 = currentTime
        val (slowPeak, _) = drive(SpeedLevel.SLOW)
        val slowTime = currentTime - t0
        val t1 = currentTime
        val (fastPeak, fastStarts) = drive(SpeedLevel.FAST)
        val fastTime = currentTime - t1
        (fastPeak > slowPeak) shouldBe true
        fastPeak shouldBe SpeedLevel.FAST.maxConcurrent
        (fastTime < slowTime) shouldBe true
        fastStarts.zipWithNext { a, b -> b - a }.all { it >= SpeedLevel.FAST.minIntervalMs } shouldBe true
    }

    @Test
    fun `the page nearest to the reader goes first`() = runTest {
        val s = scheduler(SpeedLevel.SLOW)
        val order = java.util.Collections.synchronizedList(ArrayList<Int>())
        val blocker = async { s.submit({ 0 }) { delay(100) } }
        advanceUntilIdle()
        val jobs = listOf(9, 3, 6, 1).map { p -> async { s.submit({ p }) { order.add(p) } } }
        (jobs + blocker).awaitAll()
        order shouldBe listOf(1, 3, 6, 9)
    }

    @Test
    fun `changing the level applies to the next request`() = runTest {
        var level = SpeedLevel.SLOW
        val s = RequestScheduler(backgroundScope, { level.maxConcurrent }, { level.minIntervalMs }, { currentTime })
        s.submit({ 0 }) { delay(10) }
        level = SpeedLevel.FAST
        (0 until 4).map { async { s.submit({ 0 }) { delay(500) } } }.awaitAll()
        s.peakInFlight shouldBe SpeedLevel.FAST.maxConcurrent
    }

    @Test
    fun `a caller that gives up removes its queued job`() = runTest {
        val s = scheduler(SpeedLevel.SLOW)
        val blocker = async { s.submit({ 0 }) { delay(5000) } }
        advanceUntilIdle()
        var ran = false
        val waiting = async { s.submit({ 1 }) { ran = true } }
        advanceUntilIdle()
        waiting.cancel()
        advanceUntilIdle()
        blocker.await()
        advanceUntilIdle()
        ran shouldBe false
        s.pending() shouldBe 0
    }
}
