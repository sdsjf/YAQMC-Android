package org.yaqmc.android.core

import org.junit.Assert.*
import org.junit.Test

class MobileLoginLeaseRegistryTest {
    private class Harness {
        var now = 0L
        val tasks = mutableListOf<Runnable>()
        val replies = mutableListOf<(String?, String?, String?) -> Unit>()
        val calls = mutableListOf<MobileLoginLeaseRegistry.Attempt>()
        val registry = MobileLoginLeaseRegistry(
            { task, _ -> tasks.add(task) }, { task -> tasks.remove(task); Unit },
            { attempt, complete -> calls.add(attempt); replies.add(complete) }, { now },
        )
        fun tick() = tasks.removeAt(0).run()
        fun attempt(id: String) = MobileLoginLeaseRegistry.Attempt(id, "qqmusic", "lease-$id", 120_000)
    }

    @Test fun `background and Activity recreation preserve a single bounded owner`() {
        val h = Harness()
        h.registry.adopt(h.attempt("a"))
        h.registry.lifecycle("background")
        h.registry.lifecycle("activity-recreated")
        h.registry.adopt(h.attempt("a"))
        assertEquals(1, h.tasks.size)
        h.tick()
        h.replies.single()("waiting-for-scan", "a", "lease-a")
        assertEquals(1, h.tasks.size)
        assertTrue(h.registry.hasProvider("qqmusic"))
    }

    @Test fun `late old heartbeat cannot replace or restart a retry`() {
        val h = Harness()
        h.registry.adopt(h.attempt("a")); h.tick()
        h.registry.adopt(h.attempt("b"))
        h.replies[0]("waiting-for-scan", "a", "lease-a")
        assertEquals(1, h.tasks.size)
        h.tick()
        assertEquals(listOf("a", "b"), h.calls.map { it.attemptId })
        h.replies[1]("authenticated", null, null)
        assertFalse(h.registry.hasProvider("qqmusic"))
        assertTrue(h.tasks.isEmpty())
    }

    @Test fun `transport failures retry only until the original attempt deadline`() {
        val h = Harness()
        h.registry.adopt(h.attempt("a")); h.tick()
        h.replies.single()(null, null, null)
        assertEquals(1, h.tasks.size)
        h.now = 120_000
        h.tick()
        assertFalse(h.registry.hasProvider("qqmusic"))
        assertEquals(1, h.calls.size)
    }

    @Test fun `different providers can use the same opaque attempt identifier`() {
        val h = Harness()
        h.registry.adopt(h.attempt("same"))
        h.registry.adopt(h.attempt("same").copy(providerId = "plugin.provider"))
        assertEquals(2, h.tasks.size)
        h.tick(); h.tick()
        assertEquals(setOf("qqmusic", "plugin.provider"), h.calls.map { it.providerId }.toSet())
        h.replies[0]("authenticated", null, null)
        assertFalse(h.registry.hasProvider("qqmusic"))
        assertTrue(h.registry.hasProvider("plugin.provider"))
    }

    @Test fun `callbacks execute outside registry lock under concurrent access`() {
        val scheduled = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        val pendingReplies = java.util.concurrent.ConcurrentLinkedQueue<(String?, String?, String?) -> Unit>()
        val errors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        val lockProbeDone = java.util.concurrent.CountDownLatch(1)
        val probeExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val now = java.util.concurrent.atomic.AtomicLong(0L)
        lateinit var registry: MobileLoginLeaseRegistry
        registry = MobileLoginLeaseRegistry(
            schedule = { task, _ -> scheduled.add(task) },
            unschedule = { task -> scheduled.remove(task) },
            heartbeat = { _, complete -> pendingReplies.add(complete) },
            now = { now.get() },
            event = { _, kind, _ ->
                if (kind == "owner-attached" && lockProbeDone.count > 0) {
                    val probe = probeExecutor.submit {
                        registry.hasProvider("qqmusic")
                        registry.lifecycle("background")
                        lockProbeDone.countDown()
                    }
                    assertTrue(lockProbeDone.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    probe.get(5, java.util.concurrent.TimeUnit.SECONDS)
                }
            },
        )
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            registry.adopt(MobileLoginLeaseRegistry.Attempt("probe", "qqmusic", "lease-probe", 120_000))
            assertEquals(0L, lockProbeDone.count)

            val workers = (0 until 4).map { worker ->
                pool.submit {
                    try {
                        repeat(150) { index ->
                            val provider = if (index % 2 == 0) "qqmusic" else "plugin.$worker"
                            val id = "attempt-$worker-$index"
                            val attempt = MobileLoginLeaseRegistry.Attempt(id, provider, "lease-$id", 120_000)
                            registry.adopt(attempt)
                            registry.hasProvider(provider)
                            registry.lifecycle("background")
                            scheduled.poll()?.run()
                            pendingReplies.poll()?.invoke(
                                if (index % 3 == 0) "waiting-for-scan" else "authenticated",
                                id,
                                "lease-$id",
                            )
                        }
                    } catch (error: Throwable) {
                        errors += error
                    }
                }
            }
            workers.forEach { it.get(10, java.util.concurrent.TimeUnit.SECONDS) }
            while (true) {
                val reply = pendingReplies.poll() ?: break
                reply("authenticated", null, null)
            }
            assertTrue("unexpected errors: $errors", errors.isEmpty())
        } finally {
            pool.shutdownNow()
            probeExecutor.shutdownNow()
        }
    }
}
