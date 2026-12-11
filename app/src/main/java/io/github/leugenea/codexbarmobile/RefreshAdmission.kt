package io.github.leugenea.codexbarmobile

import kotlinx.coroutines.Job

/** Owner-lane leases. A cancelled lifecycle stops authorizing reads before its release is dispatched. */
internal class RefreshLeases {
    private val leases = mutableMapOf<Any, Job?>()
    val active get() = leases.values.any { it?.isActive != false }
    val registrations get() = leases.entries.toList()

    fun acquire(token: Any, lifetime: Job?): Boolean {
        val hadLiveLease = active
        leases[token] = lifetime
        return !hadLiveLease && active
    }

    /** A release is the cleanup edge even when its Job was already cancelled off lane. */
    fun release(token: Any): Boolean? {
        if (token !in leases) return null
        leases.remove(token)
        return !active
    }

    fun clear() = leases.clear()
}

/** Order the last selection check and the synchronous admission against catalog commits. */
internal class RefreshAuthority(private val monitor: Any, private val current: () -> Boolean) {
    fun admit(action: () -> Unit): Boolean = synchronized(monitor) {
        if (!current()) return@synchronized false
        action()
        true
    }
}

/** Consult only the flight of the already-resolved account/lifetime. A draining slot is not vacant. */
internal enum class RefreshSlot { JOIN, START, DRAIN }

internal fun refreshSlot(job: Job?): RefreshSlot = when {
    job == null -> RefreshSlot.START
    job.isActive -> RefreshSlot.JOIN
    else -> RefreshSlot.DRAIN
}