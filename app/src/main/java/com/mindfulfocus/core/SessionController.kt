package com.mindfulfocus.core

import android.util.Log
import com.mindfulfocus.audio.BellPlayer
import com.mindfulfocus.audio.ToneSynth
import com.mindfulfocus.audio.VibrationManager
import com.mindfulfocus.data.AppDataStore
import com.mindfulfocus.data.HistoryDao
import com.mindfulfocus.data.MeditationRecord
import com.mindfulfocus.data.PomodoroRecord
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.random.Random

/**
 * The single command surface every UI screen and the foreground service share.
 *
 * It applies [TimerEngine] transitions, persists the affected snapshot only, and
 * delivers the physical side effects (sound, vibration, history). Because it always
 * targets exactly one [SessionType] per call, the four sessions stay isolated.
 *
 * [now] is injected everywhere so it can be faked in unit tests.
 */
class SessionController(
    private val store: AppDataStore,
    private val history: HistoryDao,
    private val bellPlayer: BellPlayer,
    private val vibration: VibrationManager,
    private val synth: ToneSynth,
    private val taskRemoval: TaskRemovalState,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val random: Random = Random.Default
) {

    // ---------- observed state ----------
    fun observeSession(type: SessionType): Flow<SessionSnapshot> = flow {
        finishTaskRemoval()
        emitAll(store.observeSession(type))
    }
    fun observeAllSessions(): Flow<Map<SessionType, SessionSnapshot>> = flow {
        finishTaskRemoval()
        emitAll(store.observeAllSessions())
    }

    /**
     * Serialises everything that both reads and writes snapshots.
     *
     * The 1s service loop and [com.mindfulfocus.service.AlarmReceiver] can call
     * [tickAll] at the same instant; without this lock both would see the same
     * RUNNING snapshot and bank the same phase twice (double bell + double history row).
     */
    private val mutex = Mutex()

    val intervalBellSettings get() = store.observeIntervalBellSettings()
    val meditationSettings get() = store.observeMeditationSettings()
    val randomMindfulSettings get() = store.observeRandomMindfulSettings()
    val pomodoroSettings get() = store.observePomodoroSettings()

    // ---------- settings writers ----------
    suspend fun saveIntervalBell(s: IntervalBellSettings) = store.saveIntervalBellSettings(s)
    suspend fun saveMeditation(s: MeditationSettings) = store.saveMeditationSettings(s)
    suspend fun saveRandomMindful(s: RandomMindfulSettings) = store.saveRandomMindfulSettings(s)
    suspend fun savePomodoro(s: PomodoroSettings) = store.savePomodoroSettings(s)
    suspend fun updatePomodoroSettings(block: (PomodoroSettings) -> PomodoroSettings) =
        store.updatePomodoroSettings(block)

    // ---------- start commands ----------
    suspend fun startIntervalBell() = mutex.withLock {
        prepareNewStart()
        val s = (store.observeIntervalBellSettings().firstValue())
        store.saveSession(TimerEngine.startIntervalBell(s, now()))
    }

    suspend fun startMeditation() = mutex.withLock {
        prepareNewStart()
        val s = store.observeMeditationSettings().firstValue()
        store.saveSession(TimerEngine.startMeditation(s, now()))
        // Ring the opening bell immediately when the sitting begins.
        if (s.startBell) {
            taskRemoval.ifActive {
                try { bellPlayer.play(s.sound, s.volumePercent) } catch (_: Exception) {}
                if (s.vibrate) try { vibration.vibrate() } catch (_: Exception) {}
            }
        }
    }

    suspend fun startRandomMindful() = mutex.withLock {
        prepareNewStart()
        val s = store.observeRandomMindfulSettings().firstValue()
        store.saveSession(TimerEngine.startRandomMindful(s, now(), random))
    }

    suspend fun setPomodoroTaskName(name: String) = mutex.withLock {
        recoverTaskRemoval()
        val snap = store.session(SessionType.POMODORO)
        store.saveSession(snap.copy(taskName = name))
    }

    suspend fun startPomodoro() = mutex.withLock {
        prepareNewStart()
        val s = store.observePomodoroSettings().firstValue()
        val snap = store.session(SessionType.POMODORO)
        store.saveSession(TimerEngine.startPomodoro(s, now(), snap.taskName))
    }

    /** Start the next pomodoro phase after a boundary pause. */
    suspend fun startNextPomodoroPhase() = mutex.withLock {
        prepareNewStart()
        val snap = store.session(SessionType.POMODORO)
        val settings = store.observePomodoroSettings().firstValue()
        store.saveSession(
            TimerEngine.startPomodoroPhase(settings, snap.pomodoroPhase, snap.completedPomodoros, now(), snap.taskName)
        )
    }

    // ---------- pause / resume / stop ----------
    suspend fun pause(type: SessionType) = mutex.withLock {
        recoverTaskRemoval()
        val s = store.session(type)
        store.saveSession(TimerEngine.pause(s, now()))
    }

    suspend fun resume(type: SessionType) = mutex.withLock {
        recoverTaskRemoval()
        val s = store.session(type)
        store.saveSession(TimerEngine.resume(s, now()))
    }

    suspend fun stop(type: SessionType) = mutex.withLock {
        // Recover an interrupted stop first, without turning a retry into a new cutoff.
        val wasPending = taskRemoval.pendingSessionStopAt(type) > 0L
        recoverTaskRemoval()
        if (!wasPending) {
            val cutoff = taskRemoval.beginSessionStop(type, now())
            finishSessionStop(type, cutoff)
        }
    }

    /** Called synchronously by the service before launching durable cleanup. */
    fun requestTaskRemoval() {
        taskRemoval.requestStop(now())
        bellPlayer.stopAll()
        synth.stopAll()
        vibration.cancel()
    }

    /** Keep the service available for task-removal callbacks until the last bell ends. */
    val hasActivePlayback: Boolean get() = bellPlayer.hasActivePlayback || synth.hasActivePlayback

    suspend fun finishTaskRemoval() = mutex.withLock { recoverTaskRemoval() }

    /** A user-requested diagnostic is a new explicit alert, never an automatic restart. */
    suspend fun prepareAlertTest() = mutex.withLock { prepareNewStart() }

    private suspend fun prepareNewStart() {
        recoverTaskRemoval()
        taskRemoval.activate()
    }

    /** Replayable: history first, then snapshot reset, then settle the journal. */
    private suspend fun finishSessionStop(type: SessionType, stoppedAt: Long) {
        val snapshot = store.session(type)
        recordStoppedSnapshot(snapshot, stoppedAt)
        store.saveSession(TimerEngine.stop(snapshot))
        taskRemoval.settleSessionStop(type)
    }

    private suspend fun recordStoppedSnapshot(snapshot: SessionSnapshot, stoppedAt: Long) {
        // Reconcile a due completion before taking a partial. This also deduplicates a
        // normal tick whose history committed just before process death rolled back its snapshot.
        val result = tickSnapshot(snapshot, stoppedAt, Random(stoppedAt))
        recordDrafts(SessionAccounting.draftsForTick(snapshot, result), tickRecordId(snapshot))
        val partialId = -(stoppedAt * 16 + snapshot.type.ordinal * 2 + 1)
        recordDrafts(SessionAccounting.draftsForStop(result.snapshot, stoppedAt), partialId)
    }

    private suspend fun recoverTaskRemoval() {
        // Manual stops retain their own earlier cutoff, including if task removal arrives
        // before their Room/DataStore pair finishes committing.
        for (type in SessionType.entries) {
            val cutoff = taskRemoval.pendingSessionStopAt(type)
            if (cutoff > 0L) finishSessionStop(type, cutoff)
        }
        val stoppedAt = taskRemoval.pendingStopAt
        if (stoppedAt <= 0L) return
        val all = store.observeAllSessions().firstValue()
        for (snapshot in all.values) recordStoppedSnapshot(snapshot, stoppedAt)
        store.stopAllSessions()
        taskRemoval.markSettled()
    }

    // ---------- the tick ----------
    /**
     * Advance every RUNNING session by one tick. Returns all events produced so the
     * service can refresh notifications. Safe to call once per second and after
     * returning to foreground.
     */
    suspend fun tickAll(): List<TimerEvent> = mutex.withLock {
        recoverTaskRemoval()
        if (taskRemoval.isStopped) return@withLock emptyList()
        val t = now()
        val all = store.observeAllSessions().firstValue()
        val out = mutableListOf<TimerEvent>()

        for ((type, snap) in all) {
            if (snap.status != RunStatus.RUNNING) continue
            // Skip pomodoro phases that are waiting at a boundary (no countdown).
            if (type == SessionType.POMODORO && snap.phaseEndEpochMs <= 0L) continue

            val result = tickSnapshot(snap, t, random)

            // Commit history before advancing the snapshot. Stable IDs make a crash
            // between these stores replayable, including removal during a completed tick.
            recordDrafts(SessionAccounting.draftsForTick(snap, result), tickRecordId(snap))
            if (result.snapshot != snap) store.saveSession(result.snapshot)
            result.events.forEach { deliver(it) }
            out.addAll(result.events)
        }
        out
    }

    private suspend fun tickSnapshot(snap: SessionSnapshot, t: Long, rng: Random): TickResult {
        return when (snap.type) {
                SessionType.INTERVAL_BELL -> {
                    val s = store.observeIntervalBellSettings().firstValue()
                    TimerEngine.tick(
                        snap, t, rng,
                        intervalSettings = s,
                        intervalSound = Triple(s.sound, s.volumePercent, s.vibrate)
                    )
                }
                SessionType.MEDITATION -> {
                    val s = store.observeMeditationSettings().firstValue()
                    TimerEngine.tick(
                        snap, t, rng,
                        meditationEndBell = s.endBell,
                        medSound = Triple(s.sound, s.volumePercent, s.vibrate)
                    )
                }
                SessionType.RANDOM_MINDFUL -> {
                    val s = store.observeRandomMindfulSettings().firstValue()
                    TimerEngine.tick(
                        snap, t, rng,
                        randomSettings = s,
                        randomSound = Triple(s.sound, s.volumePercent, s.vibrate)
                    )
                }
                SessionType.POMODORO -> {
                    val s = store.observePomodoroSettings().firstValue()
                    TimerEngine.tick(
                        snap, t, rng,
                        pomodoroSettings = s,
                        pomoSound = Triple(s.sound, s.volumePercent, s.vibrate)
                    )
                }
            }
    }

    /** Preview a blind-box sound from the settings screen (点选即试听). */
    fun previewBlindSound(sound: BlindBoxSound, volumePercent: Int) {
        taskRemoval.ifActive {
            try { synth.playBlind(sound, volumePercent) } catch (e: Exception) { Log.w("ToneSynth", "play failed", e) }
        }
    }

    private fun deliver(event: TimerEvent) = taskRemoval.ifActive {
        when (event) {
            is TimerEvent.Ring -> {
                try { bellPlayer.play(event.sound, event.volumePercent) } catch (e: Exception) { Log.w("BellPlayer", "play failed", e) }
                if (event.vibrate) try { vibration.vibrate() } catch (_: Exception) {}
            }
            is TimerEvent.BlindBell -> {
                try { synth.playBlind(event.sound, event.volumePercent) } catch (e: Exception) { Log.w("ToneSynth", "play failed", e) }
                if (event.vibrate) try { vibration.vibrate() } catch (_: Exception) {}
            }
            is TimerEvent.CloseBell -> {
                try { synth.playClose(event.volumePercent) } catch (e: Exception) { Log.w("ToneSynth", "close failed", e) }
                if (event.vibrate) try { vibration.vibrate() } catch (_: Exception) {}
            }
            is TimerEvent.PhaseChanged, is TimerEvent.Finished -> { /* history is written by recordDrafts */ }
        }
    }

    // Even IDs identify completed phases, odd IDs identify task-removal partials.
    // Epoch-based negative IDs do not overlap Room's positive auto-generated IDs.
    private fun tickRecordId(snapshot: SessionSnapshot): Long =
        -(snapshot.phaseEndEpochMs * 16 + snapshot.type.ordinal * 2)

    /** Write exactly what [SessionAccounting] decided, nothing inferred from settings. */
    private suspend fun recordDrafts(drafts: HistoryDrafts, stopRecordId: Long = 0L) {
        if (drafts.isEmpty) return
        for (d in drafts.meditations) {
            history.insertMeditation(
                MeditationRecord(
                    id = stopRecordId,
                    startedAtEpochMs = d.startedAtEpochMs,
                    practicedMs = d.practicedMs,
                    plannedMs = d.plannedMs,
                    completed = d.completed
                )
            )
        }
        for (f in drafts.focuses) {
            history.insertPomodoro(
                PomodoroRecord(
                    id = stopRecordId,
                    startedAtEpochMs = f.startedAtEpochMs,
                    phase = if (f.origin == FocusOrigin.POMODORO) {
                        PomodoroRecord.PHASE_FOCUS
                    } else {
                        PomodoroRecord.PHASE_MINDFUL
                    },
                    focusedMs = f.focusedMs,
                    completed = f.completed,
                    taskName = f.taskName
                )
            )
        }
    }
}

/** Small helper: grab the current value of a Flow without collecting forever. */
private suspend fun <T> Flow<T>.firstValue(): T = this.first()
