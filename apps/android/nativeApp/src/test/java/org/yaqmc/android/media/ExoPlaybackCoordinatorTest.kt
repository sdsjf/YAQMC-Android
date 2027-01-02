package org.yaqmc.android.media

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExoPlaybackCoordinatorTest {
    @Test
    fun `stale stop cannot clear a newer load queued before main drains`() {
        val coordinator = ExoPlaybackCoordinator()
        val first = coordinator.beginLoad(1L)
        assertTrue(coordinator.applyLoadOnMain(first))

        val stopEpoch = coordinator.beginStop()
        val second = coordinator.beginLoad(2L)

        assertNull(coordinator.applyStopOnMain(stopEpoch))
        assertTrue(coordinator.applyLoadOnMain(second))
        assertEquals(2L, coordinator.activeStreamId)
        assertEquals(2L, coordinator.streamIdForProgressReport())
    }

    @Test
    fun `progress report is suppressed while a replacement load is pending`() {
        val coordinator = ExoPlaybackCoordinator()
        val first = coordinator.beginLoad(1L)
        assertTrue(coordinator.applyLoadOnMain(first))
        assertEquals(1L, coordinator.streamIdForProgressReport())

        val second = coordinator.beginLoad(2L)
        assertNull(coordinator.streamIdForProgressReport())

        assertTrue(coordinator.applyLoadOnMain(second))
        assertEquals(2L, coordinator.streamIdForProgressReport())
    }

    @Test
    fun `queued commands from previous epoch are rejected after stop or replacement`() {
        val coordinator = ExoPlaybackCoordinator()
        val first = coordinator.beginLoad(1L)
        assertTrue(coordinator.applyLoadOnMain(first))
        assertTrue(coordinator.isCurrent(first.epoch))

        val stopEpoch = coordinator.beginStop()
        assertFalse(coordinator.isCurrent(first.epoch))
        assertTrue(coordinator.isCurrent(stopEpoch))

        val second = coordinator.beginLoad(2L)
        assertFalse(coordinator.isCurrent(first.epoch))
        assertFalse(coordinator.isCurrent(stopEpoch))
        assertTrue(coordinator.isCurrent(second.epoch))
        assertFalse(coordinator.applyLoadOnMain(first))
    }

    @Test
    fun `genuine stop returns previous stream id and clears active stream`() {
        val coordinator = ExoPlaybackCoordinator()
        val first = coordinator.beginLoad(7L)
        assertTrue(coordinator.applyLoadOnMain(first))

        val stopEpoch = coordinator.beginStop()
        assertEquals(7L, coordinator.applyStopOnMain(stopEpoch))
        assertEquals(0L, coordinator.activeStreamId)
        assertNull(coordinator.streamIdForProgressReport())
    }

    @Test
    fun `concurrent background loads and stops allocate unique monotonic epochs`() {
        val coordinator = ExoPlaybackCoordinator()
        val threads = 6
        val iterations = 200
        val pool = Executors.newFixedThreadPool(threads)
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        val epochs = Collections.synchronizedSet(mutableSetOf<Long>())
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())

        try {
            val futures = (0 until threads).map { worker ->
                pool.submit {
                    try {
                        ready.countDown()
                        start.await(5, TimeUnit.SECONDS)
                        var last = 0L
                        repeat(iterations) { index ->
                            val epoch = if ((worker + index) % 2 == 0) {
                                coordinator.beginLoad((worker * 1_000 + index + 1).toLong()).epoch
                            } else {
                                coordinator.beginStop()
                            }
                            assertTrue(epoch > last, "epoch $epoch did not advance past $last")
                            assertTrue(epochs.add(epoch), "duplicate epoch $epoch")
                            last = epoch
                        }
                    } catch (error: Throwable) {
                        errors += error
                    }
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        assertTrue(errors.isEmpty(), "unexpected errors: $errors")
        assertEquals(threads * iterations, epochs.size)
        assertEquals((threads * iterations).toLong(), coordinator.currentEpoch())
    }
}
