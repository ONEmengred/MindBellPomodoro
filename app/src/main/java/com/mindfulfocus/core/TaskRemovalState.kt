package com.mindfulfocus.core

import android.content.Context

/** Durable stop barrier. Only an explicit new start may enable alarms again. */
class TaskRemovalState(context: Context) {
    private val prefs = context.getSharedPreferences("task_removal", Context.MODE_PRIVATE)
    private val lock = Any()
    @Volatile private var stoppedAt = prefs.getLong("stopped_at", 0L)

    var testAlarmAt: Long
        get() = prefs.getLong("test_alarm_at", 0L)
        set(value) = synchronized(lock) {
            check(prefs.edit().putLong("test_alarm_at", value).commit())
        }

    /** A durable generation prevents an already-delivered alarm from consuming a newer test. */
    fun armTestAlarm(triggerAt: Long): Long = synchronized(lock) {
        check(!isStopped)
        val generation = prefs.getLong("test_alarm_generation", 0L) + 1L
        check(prefs.edit().putLong("test_alarm_at", triggerAt)
            .putLong("test_alarm_generation", generation).commit())
        generation
    }

    fun consumeTestAlarm(generation: Long): Boolean = synchronized(lock) {
        if (isStopped || testAlarmAt <= 0L || generation <= 0L ||
            generation != prefs.getLong("test_alarm_generation", 0L)) return@synchronized false
        check(prefs.edit().putLong("test_alarm_at", 0L).commit())
        true
    }

    val isStopped: Boolean get() = stoppedAt > 0L
    val pendingStopAt: Long
        get() = synchronized(lock) {
            if (prefs.getBoolean("settled", false)) 0L else stoppedAt
        }

    /** Journal a manual stop before Room writes, keeping its accounting cutoff across crashes. */
    fun beginSessionStop(type: SessionType, now: Long): Long = synchronized(lock) {
        val key = "session_stop_${type.name}"
        val pending = prefs.getLong(key, 0L)
        if (pending > 0L) return@synchronized pending
        val cutoff = (if (isStopped) minOf(now, stoppedAt) else now).coerceAtLeast(1L)
        check(prefs.edit().putLong(key, cutoff).commit())
        cutoff
    }

    fun pendingSessionStopAt(type: SessionType): Long = synchronized(lock) {
        prefs.getLong("session_stop_${type.name}", 0L)
    }

    fun settleSessionStop(type: SessionType) = synchronized(lock) {
        check(prefs.edit().remove("session_stop_${type.name}").commit())
    }

    /** Synchronous commit before returning from onTaskRemoved, even if the process dies next. */
    fun requestStop(now: Long) = synchronized(lock) {
        if (isStopped) return@synchronized
        stoppedAt = now.coerceAtLeast(1L)
        check(prefs.edit().putLong("stopped_at", stoppedAt).putBoolean("settled", false).commit())
    }

    fun markSettled() = synchronized(lock) {
        check(prefs.edit().putBoolean("settled", true).commit())
    }

    fun activate() = synchronized(lock) {
        check(pendingStopAt == 0L) { "Finish task-removal accounting before starting" }
        check(prefs.edit().remove("stopped_at").remove("settled").commit())
        stoppedAt = 0L
    }

    /** Recheck under the same lock so stale cleanup cannot cancel a new explicit start. */
    fun ifStopped(block: () -> Unit) = synchronized(lock) {
        if (isStopped) block()
    }

    /** Serializes non-suspending side effects against task removal. */
    fun ifActive(block: () -> Unit) = synchronized(lock) {
        if (!isStopped) block()
    }
}
