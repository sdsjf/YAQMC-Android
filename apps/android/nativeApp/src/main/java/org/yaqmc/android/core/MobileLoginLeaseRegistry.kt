package org.yaqmc.android.core

/** A process-owned lease; Activity recreation must not end an external authorization. */
internal class MobileLoginLeaseRegistry(
    private val schedule: (Runnable, Long) -> Unit,
    private val unschedule: (Runnable) -> Unit,
    private val heartbeat: (Attempt, (String?, String?, String?) -> Unit) -> Unit,
    private val now: () -> Long,
    private val event: (Attempt, String, String?) -> Unit = { _, _, _ -> },
) {
    data class Attempt(
        val attemptId: String,
        val providerId: String,
        val ownerLeaseId: String,
        val deadlineMs: Long,
    )

    private val lock = Any()
    private val attempts = mutableMapOf<Pair<String, String>, Attempt>()
    private val tasks = mutableMapOf<Pair<String, String>, Runnable>()
    private fun key(attempt: Attempt) = attempt.providerId to attempt.attemptId

    fun hasProvider(providerId: String) = synchronized(lock) {
        attempts.values.any { it.providerId == providerId }
    }

    fun adopt(attempt: Attempt) {
        val removedTasks: List<Runnable>
        val initialTask: Runnable
        synchronized(lock) {
            val attemptKey = key(attempt)
            val current = attempts[attemptKey]
            if (current != null && current.ownerLeaseId == attempt.ownerLeaseId) return
            val obsoleteKeys = attempts.entries
                .filter { it.value.providerId == attempt.providerId }
                .map { it.key }
            removedTasks = obsoleteKeys.mapNotNull { obsoleteKey ->
                attempts.remove(obsoleteKey)
                tasks.remove(obsoleteKey)
            }
            attempts[attemptKey] = attempt
            initialTask = Runnable { renew(attempt) }
            tasks[attemptKey] = initialTask
        }
        removedTasks.forEach(unschedule)
        event(attempt, "owner-attached", null)
        schedule(initialTask, 0)
    }

    fun lifecycle(state: String) {
        val snapshot = synchronized(lock) { attempts.values.toList() }
        snapshot.forEach { event(it, "lifecycle", state) }
    }

    private fun renew(attempt: Attempt) {
        val expiredTask: Runnable?
        val shouldHeartbeat: Boolean
        synchronized(lock) {
            val attemptKey = key(attempt)
            if (attempts[attemptKey] !== attempt) return
            if (now() >= attempt.deadlineMs) {
                attempts.remove(attemptKey)
                expiredTask = tasks.remove(attemptKey)
                shouldHeartbeat = false
            } else {
                expiredTask = null
                shouldHeartbeat = true
            }
        }
        if (!shouldHeartbeat) {
            expiredTask?.let(unschedule)
            event(attempt, "owner-deadline", null)
            return
        }
        heartbeat(attempt) { state, id, lease ->
            // A response queued before a retry must never revive the previous owner.
            val previousTask: Runnable?
            val nextTask: Runnable?
            val nextDelay: Long
            var finishedState: String? = null
            synchronized(lock) {
                val attemptKey = key(attempt)
                if (attempts[attemptKey] !== attempt) return@heartbeat
                when {
                    state == null -> {
                        previousTask = tasks.remove(attemptKey)
                        nextTask = Runnable { renew(attempt) }
                        tasks[attemptKey] = nextTask
                        nextDelay = 1_000L
                    }
                    state in ACTIVE_STATES && id == attempt.attemptId && lease == attempt.ownerLeaseId -> {
                        previousTask = tasks.remove(attemptKey)
                        nextTask = Runnable { renew(attempt) }
                        tasks[attemptKey] = nextTask
                        nextDelay = 2_000L
                    }
                    else -> {
                        attempts.remove(attemptKey)
                        previousTask = tasks.remove(attemptKey)
                        nextTask = null
                        nextDelay = 0L
                        finishedState = state
                    }
                }
            }
            previousTask?.let(unschedule)
            if (nextTask != null) {
                schedule(nextTask, nextDelay)
            } else {
                event(attempt, "owner-finished", finishedState)
            }
        }
    }

    companion object {
        val ACTIVE_STATES = setOf("starting-login", "waiting-for-scan", "waiting-for-confirmation")
    }
}
