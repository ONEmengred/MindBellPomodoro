package com.mindfulfocus.service

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import com.mindfulfocus.data.HistoryDao
import com.mindfulfocus.data.MeditationRecord
import com.mindfulfocus.data.PomodoroRecord
import com.mindfulfocus.ui.bell.BellViewModel
import com.mindfulfocus.ui.pomodoro.PomodoroViewModel
import kotlinx.coroutines.sync.Mutex
import com.mindfulfocus.data.AppDatabase
import com.mindfulfocus.audio.ToneSynth
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import org.robolectric.util.ReflectionHelpers
import com.mindfulfocus.AppContainer
import com.mindfulfocus.MindFocusApp
import com.mindfulfocus.core.RunStatus
import com.mindfulfocus.core.SessionSnapshot
import com.mindfulfocus.core.SessionType
import com.mindfulfocus.core.TaskRemovalState
import com.mindfulfocus.core.TimerEngine
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Real DataStore/Room integration; no mocked controller or replacement application. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = MindFocusApp::class)
@LooperMode(LooperMode.Mode.PAUSED)
class TaskRemovalLifecycleTest {
    private var testNow = EPOCH
    private lateinit var app: MindFocusApp
    private val container get() = app.container
    private val store get() = container.dataStore
    private val history get() = container.historyDao
    private val alarms get() = shadowOf(app.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
    private val notifications get() = shadowOf(app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
    private val services = mutableListOf<ServiceController<TimerForegroundService>>()

    @Before
    fun setUp() = runBlocking {
        testNow = EPOCH
        app = RuntimeEnvironment.getApplication() as MindFocusApp
        resetDatabaseSingleton()
        replaceApplicationContainer()
        // Reset via public APIs, including a pending journal left by an interrupted test.
        container.controller.finishTaskRemoval()
        store.stopAllSessions()
        history.clearMeditations()
        history.clearPomodoros()
        container.taskRemovalState.activate()
        AlarmScheduler.cancelAll(app)
        (app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancelAll()
        while (shadowOf(app).nextStartedService != null) { /* drain launch observations */ }
    }

    @After
    fun tearDown() = runBlocking {
        services.asReversed().forEach { it.destroy() }
        services.clear()
        awaitApplicationWork()
        container.controller.requestTaskRemoval()
        container.controller.finishTaskRemoval()
        AlarmScheduler.cancelAll(app)
        runCatching { container.database.close() }
        resetDatabaseSingleton()
    }

    @Test
    fun taskRemovedStopsEverySessionCancelsBothAlarmsAndRecordsActualPractice() = runBlocking {
        val originals = seedRunningSessions()
        val service = newService().get()
        AlarmScheduler.scheduleNext(app, now() + MINUTE)
        AlarmScheduler.scheduleTest(app, 2 * MINUTE)
        container.alertNotifier.ring("Existing bell", "Must be removed")
        assertEquals(2, alarms.scheduledAlarms.size)
        assertNotNull(notifications.getNotification(AlertNotifier.ID_ALERT))

        service.onTaskRemoved(Intent())
        val stoppedAt = app.getSharedPreferences("task_removal", Context.MODE_PRIVATE)
            .getLong("stopped_at", 0L)
        assertEquals(now(), stoppedAt)

        // This must already be durable before the asynchronous Room/DataStore work finishes.
        assertTrue(container.taskRemovalState.isStopped)
        assertTrue(TaskRemovalState(app).isStopped)
        assertTrue(alarms.scheduledAlarms.isEmpty())
        assertNull(notifications.getNotification(AlertNotifier.ID_ALERT))
        assertNull(notifications.getNotification(AlertNotifier.ID_ONGOING))
        awaitApplicationWork()

        assertAllIdle()
        assertEquals(0L, container.taskRemovalState.pendingStopAt)
        val practicedMs = stoppedAt - originals.getValue(SessionType.MEDITATION).runStartedEpochMs
        assertEquals(practicedMs, history.observeTotalMeditationMs().first())
        // One pomodoro minute and one blind-box focus interval use the same stop cutoff.
        assertEquals(2 * practicedMs, history.observeTotalFocusMs().first())
        assertEquals(1, history.observeMeditations().first().size)
        assertEquals(1, history.observePomodoros().first().size)
        assertFalse(history.observeMeditations().first().single().completed)
        assertEquals("Lifecycle task", store.session(SessionType.POMODORO).taskName)
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 1))
    }

    @Test
    fun closingTailKeepsServiceAlivePastIdleGraceAndTaskRemovalSilencesIt() = runBlocking {
        seedRunningSessions()
        val service = newService().get()
        assertFalse(nothingLeftToTick(service)) // Establish that this service saw real work.
        store.stopAllSessions()
        assertAllIdle()
        simulateActiveAudioTail()
        assertTrue(container.controller.hasActivePlayback)

        // Four consecutive idle decisions exceed the three-tick retirement grace.
        // Keep the main looper paused so the real AudioTrack tail cannot expire mid-assertion.
        repeat(4) { tick ->
            assertFalse("Retired during closing tail at idle tick $tick", nothingLeftToTick(service))
        }
        assertNotNull(notifications.getNotification(AlertNotifier.ID_ONGOING))

        service.onTaskRemoved(Intent())

        assertFalse(container.controller.hasActivePlayback)
        assertNull(notifications.getNotification(AlertNotifier.ID_ONGOING))
        assertNull(notifications.getNotification(AlertNotifier.ID_ALERT))
        assertTrue(container.taskRemovalState.isStopped)
        awaitApplicationWork()
        assertAllIdle()
    }

    @Test
    fun ordinaryServiceDestructionLeavesClosingTailPlaying() = runBlocking {
        val controller = newService()
        val synth = simulateActiveAudioTail()
        assertTrue(container.controller.hasActivePlayback)

        controller.destroy()
        services.remove(controller)

        assertTrue(container.controller.hasActivePlayback)
        assertFalse(container.taskRemovalState.isStopped)
        // Confirm activity is the tail, then release it without waiting for wall-clock audio.
        synth.stopAll()
        assertFalse(container.controller.hasActivePlayback)
    }

    @Test
    fun replayAfterNormalCompletionDoesNotDuplicateCompletedBoundaryRecord() = runBlocking {
        val seeded = seedRunningSessions()
        val meditation = seeded.getValue(SessionType.MEDITATION)
        val boundary = now() + 1_000L
        val beforeBoundary = meditation.copy(phaseEndEpochMs = boundary)
        store.saveSession(beforeBoundary)
        testNow = boundary + 1_000L

        container.controller.tickAll()

        val committed = history.observeMeditations().first()
        assertEquals(1, committed.size)
        assertTrue(committed.single().completed)

        // Simulate a snapshot rollback after history commit; replay must keep the same boundary ID.
        seeded.values.forEach { store.saveSession(if (it.type == SessionType.MEDITATION) beforeBoundary else it) }
        container.controller.requestTaskRemoval()
        container.controller.finishTaskRemoval()

        val replayed = history.observeMeditations().first()
        assertEquals(1, replayed.size)
        assertTrue(replayed.single().completed)
        assertEquals(committed.single().id, replayed.single().id)
        assertAllIdle()
    }

    @Test
    fun delayedCleanupAfterMeditationBoundaryCountsOnlyCompletedPractice() = runBlocking {
        val startedAt = now() - 2 * MINUTE
        store.saveSession(SessionSnapshot(
            type = SessionType.MEDITATION,
            status = RunStatus.RUNNING,
            phaseTotalMs = MINUTE,
            phaseEndEpochMs = startedAt + MINUTE,
            runStartedEpochMs = startedAt
        ))
        container.controller.requestTaskRemoval()
        val cutoff = container.taskRemovalState.pendingStopAt
        testNow += 10 * MINUTE
        val reopened = freshContainer()
        assertEquals(cutoff, reopened.taskRemovalState.pendingStopAt)

        reopened.controller.finishTaskRemoval()
        reopened.controller.finishTaskRemoval()

        val records = reopened.historyDao.observeMeditations().first()
        assertEquals(1, records.size)
        assertTrue(records.single().completed)
        assertEquals(MINUTE, records.single().practicedMs)
        assertEquals(startedAt, records.single().startedAtEpochMs)
        assertEquals(MINUTE, reopened.historyDao.observeTotalMeditationMs().first())
        assertEquals(0L, reopened.taskRemovalState.pendingStopAt)
        assertAllIdle()
    }

    @Test
    fun removingTaskDuringIdleSelfTestCancelsAlarmWithoutWritingHistory() = runBlocking {
        AlarmScheduler.scheduleTest(app, MINUTE)
        while (shadowOf(app).nextStartedService != null) { /* drain launch observations */ }
        assertEquals(1, alarms.scheduledAlarms.size)

        val service = newService().get()
        service.onTaskRemoved(Intent())
        awaitApplicationWork()

        assertTrue(container.taskRemovalState.isStopped)
        assertTrue(alarms.scheduledAlarms.isEmpty())
        assertTrue(history.observeMeditations().first().isEmpty())
        assertTrue(history.observePomodoros().first().isEmpty())
        assertEquals(0L, history.observeTotalFocusMs().first())
        assertAllIdle()
    }

    @Test
    fun lateTickAndSelfTestBroadcastsCannotNotifyScheduleOrRestartRemovedTask() = runBlocking {
        val originals = seedRunningSessions()
        AlarmScheduler.scheduleNext(app, now() + MINUTE)
        AlarmScheduler.scheduleTest(app, 2 * MINUTE)
        while (shadowOf(app).nextStartedService != null) { /* discard the intentional self-test launch */ }
        // Leave the journal pending: the receiver must recover it before considering the alarm.
        container.controller.requestTaskRemoval()
        val stoppedAt = container.taskRemovalState.pendingStopAt

        broadcast(AlarmReceiver::class.java, AlarmScheduler.ACTION_TICK)
        broadcast(AlarmReceiver::class.java, AlarmScheduler.ACTION_TEST)

        assertAllIdle()
        assertTrue(container.taskRemovalState.isStopped)
        assertEquals(0L, container.taskRemovalState.pendingStopAt)
        assertTrue(alarms.scheduledAlarms.isEmpty())
        assertTrue(notifications.allNotifications.isEmpty())
        assertNull(shadowOf(app).nextStartedService)
        val practicedMs = stoppedAt - originals.getValue(SessionType.MEDITATION).runStartedEpochMs
        assertEquals(practicedMs, history.observeTotalMeditationMs().first())
        assertEquals(2 * practicedMs, history.observeTotalFocusMs().first())
        // Stale callbacks must also fail to re-arm alarms after receiver cleanup.
        AlarmScheduler.scheduleNext(app, now() + MINUTE)
        AlarmScheduler.scheduleTest(app, MINUTE)
        container.alertNotifier.ring("Late callback", "Must be suppressed")
        assertTrue(alarms.scheduledAlarms.isEmpty())
        assertTrue(notifications.allNotifications.isEmpty())
    }

    @Test
    fun deliveredOldSelfTestStaysSilentAfterExplicitNewStart() = runBlocking {
        AlarmScheduler.scheduleTest(app, MINUTE)
        val oldIntent = Intent(shadowOf(alarms.scheduledAlarms.single().operation).savedIntent)
        container.controller.requestTaskRemoval()
        AlarmScheduler.cancelAll(app)
        container.controller.finishTaskRemoval()
        container.controller.startPomodoro()
        while (shadowOf(app).nextStartedService != null) { /* drain explicit launches */ }

        broadcast(oldIntent)

        assertFalse(container.taskRemovalState.isStopped)
        assertEquals(RunStatus.RUNNING, store.session(SessionType.POMODORO).status)
        assertFalse(container.controller.hasActivePlayback)
        assertTrue(notifications.allNotifications.isEmpty())
        assertNull(shadowOf(app).nextStartedService)
        assertEquals(0L, container.taskRemovalState.testAlarmAt)
    }

    @Test
    fun delayedStoppedCleanupCannotCancelNewExplicitAlarms() = runBlocking {
        container.controller.requestTaskRemoval()
        container.controller.finishTaskRemoval()
        // Pause a receiver after its first read, then interleave the user's explicit start.
        val staleStoppedRead = container.taskRemovalState.isStopped
        assertTrue(staleStoppedRead)
        container.controller.startPomodoro()
        AlarmScheduler.scheduleNext(app, now() + MINUTE)
        AlarmScheduler.scheduleTest(app, 2 * MINUTE)
        val pendingAt = container.taskRemovalState.testAlarmAt
        val currentIntent = Intent(shadowOf(alarms.scheduledAlarms.single {
            shadowOf(it.operation).savedIntent.action == AlarmScheduler.ACTION_TEST
        }.operation).savedIntent)

        if (staleStoppedRead) {
            container.taskRemovalState.ifStopped { AlarmScheduler.cancelAll(app) }
        }

        assertEquals(2, alarms.scheduledAlarms.size)
        assertEquals(pendingAt, container.taskRemovalState.testAlarmAt)
        assertTrue(container.taskRemovalState.consumeTestAlarm(
            currentIntent.getLongExtra(AlarmScheduler.EXTRA_TEST_GENERATION, 0L)))
    }

    @Test
    fun oldSelfTestCannotConsumeReplacementAndCurrentGenerationFiresOnlyOnce() = runBlocking {
        AlarmScheduler.scheduleTest(app, MINUTE)
        val oldIntent = Intent(shadowOf(alarms.scheduledAlarms.single().operation).savedIntent)
        container.controller.requestTaskRemoval()
        AlarmScheduler.cancelAll(app)
        container.controller.finishTaskRemoval()
        container.controller.prepareAlertTest()
        AlarmScheduler.scheduleTest(app, 2 * MINUTE)
        val currentIntent = Intent(shadowOf(alarms.scheduledAlarms.single().operation).savedIntent)
        val pendingAt = container.taskRemovalState.testAlarmAt
        assertTrue(currentIntent.getLongExtra(AlarmScheduler.EXTRA_TEST_GENERATION, 0L) >
            oldIntent.getLongExtra(AlarmScheduler.EXTRA_TEST_GENERATION, 0L))

        broadcast(oldIntent)

        assertEquals(pendingAt, container.taskRemovalState.testAlarmAt)
        assertFalse(container.controller.hasActivePlayback)
        assertTrue(notifications.allNotifications.isEmpty())
        // The same generation survives a fresh state object (process recreation entry).
        val currentGeneration = currentIntent.getLongExtra(AlarmScheduler.EXTRA_TEST_GENERATION, 0L)
        assertFalse(TaskRemovalState(app).consumeTestAlarm(currentGeneration - 1L))
        broadcast(currentIntent)
        assertEquals(0L, container.taskRemovalState.testAlarmAt)
        assertNotNull(notifications.getNotification(AlertNotifier.ID_ALERT))
        (app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancelAll()
        ReflectionHelpers.getField<ToneSynth>(container, "synth").stopAll()

        broadcast(currentIntent)

        assertFalse(container.controller.hasActivePlayback)
        assertTrue(notifications.allNotifications.isEmpty())
    }

    @Test
    fun bootAndFreshContainerReplayPendingCleanupWithoutRestoringWork() = runBlocking {
        val originals = seedRunningSessions()
        container.controller.requestTaskRemoval()
        val stoppedAt = container.taskRemovalState.pendingStopAt

        broadcast(BootReceiver::class.java, Intent.ACTION_BOOT_COMPLETED)

        assertAllIdle()
        assertTrue(container.taskRemovalState.isStopped)
        assertNull(shadowOf(app).nextStartedService)
        assertTrue(alarms.scheduledAlarms.isEmpty())
        // A fresh container rereads SharedPreferences and the persisted DataStore snapshots.
        // This models reopen entry, not a second live DataStore or a replacement application.
        val reopened = freshContainer()
        assertTrue(reopened.taskRemovalState.isStopped)
        assertTrue(reopened.controller.observeAllSessions().first().values.all { it.status == RunStatus.IDLE })
        assertTrue(reopened.controller.tickAll().isEmpty())
        val practicedMs = stoppedAt - originals.getValue(SessionType.MEDITATION).runStartedEpochMs
        assertEquals(practicedMs, history.observeTotalMeditationMs().first())
        assertEquals(2 * practicedMs, history.observeTotalFocusMs().first())
    }

    @Test
    fun replayAfterHistoryCommitDoesNotDuplicateRowsOrExtendTheOriginalCutoff() = runBlocking {
        val originals = seedRunningSessions()
        container.controller.requestTaskRemoval()
        val cutoff = container.taskRemovalState.pendingStopAt
        container.controller.finishTaskRemoval()
        val meditationRows = history.observeMeditations().first()
        val pomodoroRows = history.observePomodoros().first()
        val focusTotal = history.observeTotalFocusMs().first()

        // Reconstruct the durable state of a crash after history inserts but before
        // the atomic snapshot reset / journal-settled commit. Keep the original cutoff.
        originals.values.forEach { store.saveSession(it) }
        assertTrue(app.getSharedPreferences("task_removal", Context.MODE_PRIVATE).edit()
            .putBoolean("settled", false).commit())
        testNow = cutoff + 5 * MINUTE
        val reopened = freshContainer()
        assertEquals(cutoff, reopened.taskRemovalState.pendingStopAt)
        reopened.controller.finishTaskRemoval()
        reopened.controller.finishTaskRemoval()

        assertAllIdle()
        assertTrue(reopened.taskRemovalState.isStopped)
        assertEquals(0L, reopened.taskRemovalState.pendingStopAt)
        assertEquals(meditationRows, history.observeMeditations().first())
        assertEquals(pomodoroRows, history.observePomodoros().first())
        assertEquals(focusTotal, history.observeTotalFocusMs().first())
        assertEquals(cutoff - originals.getValue(SessionType.MEDITATION).runStartedEpochMs,
            history.observeTotalMeditationMs().first())
    }

    @Test
    fun explicitNewStartReenablesTimingAlarmsNotificationsAndStickyService() = runBlocking {
        val originals = seedRunningSessions()
        container.controller.requestTaskRemoval()
        val stoppedAt = container.taskRemovalState.pendingStopAt
        container.controller.finishTaskRemoval()
        assertTrue(container.taskRemovalState.isStopped)

        container.controller.startPomodoro()

        assertFalse(container.taskRemovalState.isStopped)
        assertFalse(TaskRemovalState(app).isStopped)
        assertEquals(RunStatus.RUNNING, store.session(SessionType.POMODORO).status)
        assertEquals("Lifecycle task", store.session(SessionType.POMODORO).taskName)
        assertEquals(RunStatus.IDLE, store.session(SessionType.MEDITATION).status)
        AlarmScheduler.scheduleNext(app, now() + MINUTE)
        AlarmScheduler.scheduleTest(app, 2 * MINUTE)
        assertEquals(2, alarms.scheduledAlarms.size)
        container.alertNotifier.ensureChannels()
        container.alertNotifier.ring("New session", "Allowed again")
        assertNotNull(notifications.getNotification(AlertNotifier.ID_ALERT))
        val service = newService().get()
        assertEquals(Service.START_STICKY, service.onStartCommand(null, 0, 1))
        assertEquals(2 * (stoppedAt - originals.getValue(SessionType.MEDITATION).runStartedEpochMs),
            history.observeTotalFocusMs().first())
    }

    @Test
    fun ordinaryServiceDestructionAndScreenOffDoNotCreateTaskRemovalBarrier() = runBlocking {
        seedRunningSessions()
        val first = newService()
        assertEquals(Service.START_STICKY, first.get().onStartCommand(null, 0, 1))
        first.destroy()
        services.remove(first)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        shadowOf(Looper.getMainLooper()).idle()
        testNow += 30_000L
        container.controller.tickAll()

        assertFalse(container.taskRemovalState.isStopped)
        assertFalse(TaskRemovalState(app).isStopped)
        val snapshots = store.observeAllSessions().first()
        assertTrue(snapshots.values.all { it.status == RunStatus.RUNNING })
        assertEquals(90_000L, snapshots.getValue(SessionType.MEDITATION).elapsedMs(now()))
        assertTrue(history.observeMeditations().first().isEmpty())
        assertEquals(0L, history.observeTotalFocusMs().first())
        val rebuilt = newService().get()
        assertEquals(Service.START_STICKY, rebuilt.onStartCommand(null, 0, 2))
        assertFalse(container.taskRemovalState.isStopped)
        assertEquals(snapshots, store.observeAllSessions().first())
    }

    @Test
    fun removalWhilePausedCountsOnlyPracticeBeforePause() = runBlocking {
        val snapshots = seedRunningSessions()
        val pausedAt = now() - 30_000L
        snapshots.values.forEach { store.saveSession(TimerEngine.pause(it, pausedAt)) }
        val service = newService().get()

        service.onTaskRemoved(Intent())
        awaitApplicationWork()

        assertAllIdle()
        assertEquals(30_000L, history.observeTotalMeditationMs().first())
        assertEquals(60_000L, history.observeTotalFocusMs().first())
        assertEquals(30_000L, history.observePomodoros().first().single().focusedMs)
        assertFalse(history.observePomodoros().first().single().completed)
    }

    @Test
    fun viewModelStartsWaitForActivationAndSnapshotBeforeLaunchingService() = runBlocking {
        val viewModels = ViewModelStore()
        val bell = BellViewModel(app, container.controller).also { viewModels.put("bell", it) }
        val pomo = PomodoroViewModel(app, container.controller).also { viewModels.put("pomo", it) }
        try {
            val starts: List<Pair<SessionType, () -> Unit>> = listOf(
                SessionType.INTERVAL_BELL to { bell.startInterval() },
                SessionType.MEDITATION to { bell.startMeditation() },
                SessionType.RANDOM_MINDFUL to { bell.startRandom() },
                SessionType.POMODORO to { pomo.start() },
                SessionType.POMODORO to { pomo.startNextPhase() }
            )
            for ((type, start) in starts) {
                container.controller.requestTaskRemoval()
                assertLaunchWaitsForController(type, start)
                assertFalse(container.taskRemovalState.isStopped)
            }
        } finally {
            viewModels.clear()
        }
    }

    @Test
    fun viewModelResumesWaitForSnapshotBeforeLaunchingService() = runBlocking {
        val viewModels = ViewModelStore()
        val bell = BellViewModel(app, container.controller).also { viewModels.put("bell", it) }
        val pomo = PomodoroViewModel(app, container.controller).also { viewModels.put("pomo", it) }
        try {
            val snapshots = seedRunningSessions()
            for ((type, snapshot) in snapshots) {
                store.saveSession(TimerEngine.pause(snapshot, now()))
                assertLaunchWaitsForController(type) {
                    if (type == SessionType.POMODORO) pomo.resume() else bell.resume(type)
                }
            }
        } finally {
            viewModels.clear()
        }
    }

    @Test
    fun manualStopAfterCompletedTickSnapshotRollbackDoesNotDuplicateHistory() = runBlocking {
        val snapshots = listOf(SessionType.MEDITATION, SessionType.POMODORO).map { type ->
            SessionSnapshot(type = type, status = RunStatus.RUNNING,
                phaseTotalMs = MINUTE, phaseEndEpochMs = now() - 1_000L,
                runStartedEpochMs = now() - MINUTE - 1_000L, taskName = "Finished task")
        }
        snapshots.forEach { store.saveSession(it) }
        container.controller.tickAll()
        val meditations = history.observeMeditations().first()
        val pomodoros = history.observePomodoros().first()
        assertEquals(1, meditations.size)
        assertEquals(1, pomodoros.size)
        assertTrue(meditations.single().completed)
        assertTrue(pomodoros.single().completed)

        // History committed, but process death prevented the advanced snapshot commit.
        snapshots.forEach { store.saveSession(it) }
        snapshots.forEach { container.controller.stop(it.type) }
        container.controller.stop(SessionType.MEDITATION)
        container.controller.stop(SessionType.POMODORO)

        assertEquals(meditations, history.observeMeditations().first())
        assertEquals(pomodoros, history.observePomodoros().first())
        assertEquals(MINUTE, history.observeTotalMeditationMs().first())
        assertEquals(MINUTE, history.observeTotalFocusMs().first())
        assertAllIdle()
    }

    @Test
    fun manualStopRetryAfterHistoryCommitUsesOriginalCutoffWithoutDuplicates() = runBlocking {
        assertInterruptedManualStopsReplay(viaTaskRemoval = false)
    }

    @Test
    fun taskRemovalReplaysInterruptedManualStopAtEarlierCutoffWithoutDuplicates() = runBlocking {
        assertInterruptedManualStopsReplay(viaTaskRemoval = true)
    }

    private suspend fun assertLaunchWaitsForController(type: SessionType, action: () -> Unit) {
        val mutex = ReflectionHelpers.getField<Mutex>(container.controller, "mutex")
        mutex.lock()
        try {
            action()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull("$type launched its service before the controller could finish", shadowOf(app).nextStartedService)
        } finally {
            mutex.unlock()
        }
        var launch: Intent? = null
        withTimeout(10_000L) {
            while (launch == null) {
                shadowOf(Looper.getMainLooper()).idle()
                launch = shadowOf(app).nextStartedService
                if (launch == null) delay(1L)
            }
        }
        assertEquals(TimerForegroundService::class.java.name, launch!!.component!!.className)
        assertEquals(RunStatus.RUNNING, store.session(type).status)
        val service = newService()
        assertEquals(Service.START_STICKY, service.get().onStartCommand(launch, 0, 1))
        service.destroy()
        services.remove(service)
    }

    private suspend fun assertInterruptedManualStopsReplay(viaTaskRemoval: Boolean) {
        for (type in listOf(SessionType.MEDITATION, SessionType.POMODORO, SessionType.RANDOM_MINDFUL)) {
            store.stopAllSessions()
            history.clearMeditations()
            history.clearPomodoros()
            container.taskRemovalState.activate()
            val original = seedRunningSessions().getValue(type)
            // Only this mode is active, so one durable history write is the crash point.
            store.stopAllSessions()
            store.saveSession(original)
            val realHistory = history
            val crashAfterInsert = object : HistoryDao by realHistory {
                override suspend fun insertMeditation(record: MeditationRecord) {
                    realHistory.insertMeditation(record)
                    error("Injected death after history commit")
                }
                override suspend fun insertPomodoro(record: PomodoroRecord) {
                    realHistory.insertPomodoro(record)
                    error("Injected death after history commit")
                }
            }
            val interrupted = freshContainer()
            ReflectionHelpers.setField(interrupted.controller, "history", crashAfterInsert)
            val cutoff = now()
            val failure = runCatching { interrupted.controller.stop(type) }.exceptionOrNull()
            assertEquals("Injected death after history commit", failure?.message)
            assertEquals(original, store.session(type))
            assertEquals(cutoff, interrupted.taskRemovalState.pendingSessionStopAt(type))
            val meditations = history.observeMeditations().first()
            val pomodoros = history.observePomodoros().first()
            val focusTotal = history.observeTotalFocusMs().first()
            if (type == SessionType.MEDITATION) {
                assertEquals(1, meditations.size)
                assertEquals(MINUTE, meditations.single().practicedMs)
            } else {
                assertEquals(MINUTE, focusTotal)
                if (type == SessionType.POMODORO) assertEquals(MINUTE, pomodoros.single().focusedMs)
            }

            testNow += 5 * MINUTE
            val reopened = freshContainer()
            if (viaTaskRemoval) {
                reopened.controller.requestTaskRemoval()
                reopened.controller.finishTaskRemoval()
            } else {
                reopened.controller.stop(type)
            }
            reopened.controller.finishTaskRemoval()
            assertAllIdle()
            assertEquals(0L, reopened.taskRemovalState.pendingSessionStopAt(type))
            assertEquals(meditations, history.observeMeditations().first())
            assertEquals(pomodoros, history.observePomodoros().first())
            assertEquals(focusTotal, history.observeTotalFocusMs().first())
            // Rebuild the shared container too so its in-memory barrier matches the reopened one.
            replaceApplicationContainer()
        }
    }

    /** API 28's legacy AudioTrack shadow cannot play static PCM. Seed its hardware
     * activity in the real synth; the service predicate and stopAll remain production code.
     * Actual audible tails still require the device checks documented for this fix. */
    @Suppress("DEPRECATION")
    private fun simulateActiveAudioTail(): ToneSynth {
        val synth = ReflectionHelpers.getField<ToneSynth>(container, "synth")
        val track = AudioTrack(AudioManager.STREAM_MUSIC, 44_100,
            AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
            88_200, AudioTrack.MODE_STATIC)
        ReflectionHelpers.getField<MutableSet<AudioTrack>>(synth, "activeTracks").add(track)
        return synth
    }

    /** Invoke the production suspend decision without advancing the perpetual service loop. */
    private suspend fun nothingLeftToTick(service: TimerForegroundService): Boolean =
        suspendCoroutineUninterceptedOrReturn { continuation ->
            val method = TimerForegroundService::class.java.getDeclaredMethod(
                "nothingLeftToTick", Continuation::class.java
            )
            method.isAccessible = true
            method.invoke(service, continuation)
        }

    private fun resetDatabaseSingleton() {
        ReflectionHelpers.setStaticField(AppDatabase::class.java, "instance", null)
    }

    private fun replaceApplicationContainer() {
        ReflectionHelpers.setField(app, "container", freshContainer())
    }

    private fun freshContainer(): AppContainer = AppContainer(app).also {
        val clock: () -> Long = { testNow }
        ReflectionHelpers.setField(it.controller, "now", clock)
    }

    private suspend fun newService(): ServiceController<TimerForegroundService> =
        Robolectric.buildService(TimerForegroundService::class.java).create().also { service ->
            services += service
            // Drive ticks explicitly with the injected clock. A real lifecycle tick can
            // suspend while holding the controller mutex, then await this paused looper.
            val tick = ReflectionHelpers.getField<Job?>(service.get(), "tickJob")
            tick?.cancel()
            withTimeout(10_000L) {
                while (tick != null && !tick.isCompleted) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(1L)
                }
            }
        }

    /** Deliver through Android so BroadcastReceiver.goAsync gets a real PendingResult. */
    private suspend fun broadcast(receiver: Class<out android.content.BroadcastReceiver>, action: String) =
        broadcast(Intent(app, receiver).setAction(action))

    private suspend fun broadcast(intent: Intent) {
        app.sendBroadcast(intent)
        shadowOf(Looper.getMainLooper()).idle()
        awaitApplicationWork()
    }

    /** Join actual finite receiver/cleanup children; never advance the perpetual service loop. */
    private suspend fun awaitApplicationWork() {
        withTimeout(10_000L) {
            app.applicationScope.coroutineContext[Job]!!.children.toList().joinAll()
        }
    }

    private suspend fun assertAllIdle() {
        val snapshots = store.observeAllSessions().first()
        assertEquals(SessionType.entries.toSet(), snapshots.keys)
        snapshots.values.forEach {
            assertEquals(it.type.name, RunStatus.IDLE, it.status)
            assertEquals(it.type.name, 0L, it.phaseEndEpochMs)
            assertEquals(it.type.name, 0L, it.nextBellEpochMs)
            assertTrue(it.pendingBellEpochs.isEmpty())
            assertEquals(it.type.name, 0L, it.elapsedAccumulatedMs)
        }
    }

    /** Every mode has run for exactly one minute, without reaching its next boundary. */
    private suspend fun seedRunningSessions(): Map<SessionType, SessionSnapshot> {
        val t = now()
        val snapshots = SessionType.entries.associateWith { type ->
            val duration = when (type) {
                SessionType.RANDOM_MINDFUL -> 3 * MINUTE
                SessionType.MEDITATION -> 20 * MINUTE
                else -> 25 * MINUTE
            }
            SessionSnapshot(
                type = type,
                status = RunStatus.RUNNING,
                phaseTotalMs = if (type == SessionType.INTERVAL_BELL) 0L else duration,
                phaseEndEpochMs = if (type == SessionType.INTERVAL_BELL) 0L else t - MINUTE + duration,
                nextBellEpochMs = if (type == SessionType.INTERVAL_BELL) t + duration else 0L,
                taskName = if (type == SessionType.POMODORO) "Lifecycle task" else "",
                runStartedEpochMs = t - MINUTE
            )
        }
        snapshots.values.forEach { store.saveSession(it) }
        return snapshots
    }

    private fun now(): Long = testNow

    private companion object {
        const val MINUTE = 60_000L
        const val EPOCH = 1_750_000_000_000L
    }
}
