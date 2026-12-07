package com.mindfulfocus.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Pure-JVM tests for the timing brain. No Android dependency, so they run with
 * `./gradlew test` (or Android Studio's Run Tests) without a device.
 *
 * These lock down the "timestamp, not ticking counter" contract: the same
 * snapshot evaluated at a later wall-clock time produces the same result no matter
 * how many times / how frequently we tick.
 */
class TimerEngineTest {

    private val base = 1_700_000_000_000L // arbitrary fixed epoch
    private val minute = 60_000L

    @Test
    fun blindBoxResumeDoesNotDoubleCountFocusBeforeTaskRemoval() {
        val initial = SessionSnapshot(
            type = SessionType.RANDOM_MINDFUL,
            status = RunStatus.RUNNING,
            randomPhase = RandomPhase.FOCUS,
            phaseTotalMs = 3 * minute,
            phaseEndEpochMs = base + 3 * minute,
            runStartedEpochMs = base,
            focusAccumulatedMs = 2 * minute
        )
        val paused = TimerEngine.pause(initial, base + minute)
        assertEquals(3 * minute, paused.focusMs(base + 10 * minute))
        val resumed = TimerEngine.resume(paused, base + 10 * minute)
        assertEquals(3 * minute, resumed.focusMs(base + 10 * minute))
        val stopped = SessionAccounting.draftsForStop(resumed, base + 11 * minute)
        assertEquals(4 * minute, stopped.focuses.single().focusedMs)
        val pausedAgain = TimerEngine.pause(resumed, base + 11 * minute)
        val resumedAgain = TimerEngine.resume(pausedAgain, base + 20 * minute)
        assertEquals(4 * minute, resumedAgain.focusMs(base + 20 * minute))
        assertEquals(5 * minute, resumedAgain.focusMs(resumedAgain.phaseEndEpochMs))
    }

    @Test
    fun intervalBell_schedulesFirstBellAfterInterval() {
        val settings = IntervalBellSettings(
            intervalMinutes = 10,
            enabledActiveWindow = false,
            enabledDnd = false
        )
        val snap = TimerEngine.startIntervalBell(settings, base)
        assertEquals(RunStatus.RUNNING, snap.status)
        assertEquals(base + 10 * minute, snap.nextBellEpochMs)
    }

    @Test
    fun intervalBell_tickRingsExactlyOncePerInterval() {
        val settings = IntervalBellSettings(intervalMinutes = 10, enabledActiveWindow = false, enabledDnd = false)
        var snap = TimerEngine.startIntervalBell(settings, base)

        // Before the bell is due: nothing.
        var r = TimerEngine.tick(snap, base + 9 * minute, intervalSettings = settings)
        assertTrue(r.events.isEmpty())
        snap = r.snapshot

        // At the bell: exactly one Ring.
        r = TimerEngine.tick(snap, base + 10 * minute, intervalSettings = settings)
        assertEquals(1, r.events.count { it is TimerEvent.Ring })
        snap = r.snapshot
        assertEquals(base + 20 * minute, snap.nextBellEpochMs)

        // Ticking again at the same instant must NOT double-fire.
        r = TimerEngine.tick(snap, base + 10 * minute, intervalSettings = settings)
        assertTrue(r.events.isEmpty())
    }

    @Test
    fun meditation_schedulesIntervalBellsAndEndsCorrectly() {
        val settings = MeditationSettings(
            sessionMinutes = 20,
            prepSeconds = 0,
            intervalBellMinutes = 5,
            startBell = false,
            intervalBell = true,
            endBell = true
        )
        var snap = TimerEngine.startMeditation(settings, base)
        // 4 interval bells at 5,10,15,20? The one at the very end (20) equals endEpoch and is excluded.
        assertEquals(listOf(base + 5 * minute, base + 10 * minute, base + 15 * minute), snap.pendingBellEpochs)
        assertEquals(base + 20 * minute, snap.phaseEndEpochMs)

        // Tick at end: finished.
        val r = TimerEngine.tick(snap, base + 20 * minute, meditationEndBell = true)
        assertTrue(r.events.any { it is TimerEvent.Finished })
        assertEquals(RunStatus.IDLE, r.snapshot.status)
    }

    @Test
    fun pomodoro_completesFocusAndCountsPomodoro() {
        val settings = PomodoroSettings(focusMinutes = 25, autoStartNextPhase = false)
        var snap = TimerEngine.startPomodoro(settings, base)
        assertEquals(PomodoroPhase.FOCUS, snap.pomodoroPhase)

        val r = TimerEngine.tick(snap, base + 25 * minute, pomodoroSettings = settings)
        assertEquals(1, r.snapshot.completedPomodoros)
        // autoStart=false -> waiting at boundary (no countdown).
        assertEquals(PomodoroPhase.SHORT_BREAK, r.snapshot.pomodoroPhase)
        assertEquals(0L, r.snapshot.phaseEndEpochMs)
    }

    @Test
    fun pomodoro_autoStartMovesIntoBreak() {
        val settings = PomodoroSettings(focusMinutes = 25, shortBreakMinutes = 5, autoStartNextPhase = true)
        val snap = TimerEngine.startPomodoro(settings, base)
        val r = TimerEngine.tick(snap, base + 25 * minute, pomodoroSettings = settings)
        assertEquals(PomodoroPhase.SHORT_BREAK, r.snapshot.pomodoroPhase)
        assertEquals(base + 25 * minute + 5 * minute, r.snapshot.phaseEndEpochMs)
    }

    @Test
    fun pauseResume_preservesRemainingViaTimestampShift() {
        val settings = PomodoroSettings(focusMinutes = 25)
        val snap = TimerEngine.startPomodoro(settings, base)

        // Pause 5 minutes in.
        val paused = TimerEngine.pause(snap, base + 5 * minute)
        assertEquals(RunStatus.PAUSED, paused.status)
        assertEquals(20 * minute, paused.pausedRemainingMs)

        // Stay paused for 10 minutes, then resume.
        val resumed = TimerEngine.resume(paused, base + 15 * minute)
        assertEquals(RunStatus.RUNNING, resumed.status)
        // End shifted by the 10-minute pause: original end (base+25m) + 10m.
        assertEquals(base + 35 * minute, resumed.phaseEndEpochMs)
        // 20 minutes still remain from resume moment.
        assertEquals(20 * minute, resumed.remainingMs(base + 15 * minute))
    }

    @Test
    fun randomGap_isWithinConfiguredBounds() {
        val rnd = Random(42)
        repeat(200) {
            val gap = TimerEngine.randomGapMs(10, 30, rnd)
            assertTrue(gap >= 10 * minute)
            assertTrue(gap <= 30 * minute)
        }
    }

    @Test
    fun blindBox_focusPhaseIsWithinConfiguredRange() {
        val settings = RandomMindfulSettings(minMinutes = 3f, maxMinutes = 5f)
        repeat(50) { seed ->
            val snap = TimerEngine.startRandomMindful(settings, base, Random(seed))
            assertEquals(RandomPhase.FOCUS, snap.randomPhase)
            assertEquals(RunStatus.RUNNING, snap.status)
            val duration = snap.phaseEndEpochMs - base
            assertTrue("duration=$duration", duration >= 3 * minute && duration <= 5 * minute)
            assertEquals(0, duration % 1000L)
        }
    }

    @Test
    fun blindBox_bellEndsFocusAndStartsRest() {
        val settings = RandomMindfulSettings(minMinutes = 3f, maxMinutes = 5f, restSeconds = 10)
        val snap = TimerEngine.startRandomMindful(settings, base, Random(7))
        val phaseEnd = snap.phaseEndEpochMs

        // Nothing due one second before the end of the focus phase.
        val before = TimerEngine.tick(snap, phaseEnd - 1000L, Random(7), randomSettings = settings)
        assertTrue(before.events.isEmpty())
        assertEquals(RandomPhase.FOCUS, before.snapshot.randomPhase)

        // At the boundary: a bell rings and the breathing rest begins.
        val at = TimerEngine.tick(snap, phaseEnd, Random(7), randomSettings = settings)
        assertTrue(at.events.any { it is TimerEvent.BlindBell })
        assertEquals(RandomPhase.REST, at.snapshot.randomPhase)
        assertEquals(1, at.snapshot.bellCount)
        assertEquals(10_000L, at.snapshot.phaseTotalMs)
        assertEquals(phaseEnd + 10_000L, at.snapshot.phaseEndEpochMs)
        // The whole focus phase is banked as "已专注".
        assertEquals(snap.phaseTotalMs, at.snapshot.focusAccumulatedMs)

        // When the breathing rest is over, a fresh focus phase is drawn.
        val afterRest = TimerEngine.tick(
            at.snapshot, at.snapshot.phaseEndEpochMs, Random(7), randomSettings = settings
        )
        assertEquals(RandomPhase.FOCUS, afterRest.snapshot.randomPhase)
        val next = afterRest.snapshot.phaseEndEpochMs - at.snapshot.phaseEndEpochMs
        assertTrue("next=$next", next >= 3 * minute && next <= 5 * minute)
    }

    @Test
    fun blindBox_capClosesSessionWithClosingBell() {
        // A one-minute cap that is shorter than the shortest focus phase.
        val settings = RandomMindfulSettings(minMinutes = 3f, maxMinutes = 5f, capMinutes = 1)
        val snap = TimerEngine.startRandomMindful(settings, base, Random(3))

        // Tick right at the cap so the closing bell is on time (a late one stays silent).
        val result = TimerEngine.tick(
            snap, base + 1 * minute, Random(3), randomSettings = settings
        )
        assertTrue(result.events.any { it is TimerEvent.CloseBell })
        assertTrue(result.events.any { it is TimerEvent.Finished })
        assertEquals(RunStatus.IDLE, result.snapshot.status)
        assertEquals(RandomPhase.DONE, result.snapshot.randomPhase)
        assertEquals(0L, result.snapshot.phaseEndEpochMs)
        // Focus time is capped at the session cap.
        assertEquals(1 * minute, result.snapshot.focusMs(base + 2 * minute))
    }

    @Test
    fun blindBox_missedCapFinishesSilently() {
        val settings = RandomMindfulSettings(minMinutes = 3f, maxMinutes = 5f, capMinutes = 1)
        val snap = TimerEngine.startRandomMindful(settings, base, Random(3))
        // Reopened 10 minutes late: the session ends, but without a closing bell.
        val r = TimerEngine.tick(snap, base + 10 * minute, Random(3), randomSettings = settings)
        assertTrue(r.events.none { it is TimerEvent.CloseBell })
        assertTrue(r.events.any { it is TimerEvent.Finished })
        assertEquals(RunStatus.IDLE, r.snapshot.status)
    }

    @Test
    fun blindBox_pauseDoesNotConsumeTheSessionCap() {
        val settings = RandomMindfulSettings(minMinutes = 3f, maxMinutes = 5f, capMinutes = 90)
        val snap = TimerEngine.startRandomMindful(settings, base, Random(11))
        val originalEnd = snap.phaseEndEpochMs

        // Run for 2 minutes, pause for 10, resume.
        val paused = TimerEngine.pause(snap, base + 2 * minute)
        assertEquals(RunStatus.PAUSED, paused.status)
        val resumed = TimerEngine.resume(paused, base + 12 * minute)
        assertEquals(originalEnd + 10 * minute, resumed.phaseEndEpochMs)
        // Paused time is not counted toward the cap.
        assertEquals(2 * minute, resumed.elapsedMs(base + 12 * minute))
        // No bell fires just because 10 minutes passed while paused.
        val tick = TimerEngine.tick(resumed, base + 12 * minute, Random(11), randomSettings = settings)
        assertTrue(tick.events.isEmpty())
        assertEquals(RandomPhase.FOCUS, tick.snapshot.randomPhase)
    }

    @Test
    fun nextTrigger_isZeroWhenNothingRuns() {
        val snap = TimerEngine.startIntervalBell(
            IntervalBellSettings(intervalMinutes = 10, enabledActiveWindow = false, enabledDnd = false),
            base
        )
        assertEquals(0L, TimerEngine.nextTriggerEpochMs(TimerEngine.stop(snap)))
    }

    @Test
    fun nextTrigger_isTheSoonestBellOrPhaseEnd() {
        // Interval bell: the only trigger is the next bell.
        val settings = IntervalBellSettings(intervalMinutes = 10, enabledActiveWindow = false, enabledDnd = false)
        val interval = TimerEngine.startIntervalBell(settings, base)
        assertEquals(interval.nextBellEpochMs, TimerEngine.nextTriggerEpochMs(interval))

        // Meditation: the earliest pending interval bell wins over the sitting end.
        val med = TimerEngine.startMeditation(
            MeditationSettings(
                sessionMinutes = 20,
                prepSeconds = 0,
                intervalBellMinutes = 5,
                startBell = false,
                intervalBell = true,
                endBell = true
            ),
            base
        )
        val medNext = TimerEngine.nextTriggerEpochMs(med)
        assertEquals(med.pendingBellEpochs.min(), medNext)
        assertTrue(medNext < med.phaseEndEpochMs)

        // Blind box: the current focus phase end.
        val blind = TimerEngine.startRandomMindful(
            RandomMindfulSettings(minMinutes = 3f, maxMinutes = 5f), base, Random(5)
        )
        assertEquals(blind.phaseEndEpochMs, TimerEngine.nextTriggerEpochMs(blind))
    }

    @Test
    fun ringEvent_carriesTheSessionType() {
        val settings = IntervalBellSettings(intervalMinutes = 10, enabledActiveWindow = false, enabledDnd = false)
        val snap = TimerEngine.startIntervalBell(settings, base)
        val r = TimerEngine.tick(snap, base + 10 * minute, intervalSettings = settings)
        val ring = r.events.filterIsInstance<TimerEvent.Ring>().single()
        assertEquals(SessionType.INTERVAL_BELL, ring.type)
    }

    // ------------------------------------------------------------------
    // 迟到的铃不补响：重新打开 App 时不该突然响一声
    // ------------------------------------------------------------------

    @Test
    fun intervalBell_missedWhileClosed_staysSilentButReschedules() {
        val settings = IntervalBellSettings(intervalMinutes = 10, enabledActiveWindow = false, enabledDnd = false)
        val snap = TimerEngine.startIntervalBell(settings, base)
        val due = snap.nextBellEpochMs

        // App was gone for 5 minutes past the bell, then reopened.
        val reopened = TimerEngine.tick(
            snap, due + 5 * minute, intervalSettings = settings
        )
        assertTrue("迟到的铃不应该响", reopened.events.isEmpty())
        // ...but the schedule still advances, so the next bell is on time.
        assertEquals(due + 5 * minute + 10 * minute, reopened.snapshot.nextBellEpochMs)
    }

    @Test
    fun intervalBell_freshTickStillRings() {
        val settings = IntervalBellSettings(intervalMinutes = 10, enabledActiveWindow = false, enabledDnd = false)
        val snap = TimerEngine.startIntervalBell(settings, base)
        val due = snap.nextBellEpochMs
        // A tenth of a second late is a normal tick, not a catch-up.
        val r = TimerEngine.tick(snap, due + 100L, intervalSettings = settings)
        assertEquals(1, r.events.filterIsInstance<TimerEvent.Ring>().size)
    }

    @Test
    fun blindBox_missedFocusEnd_advancesSilentlyAndIsNotCounted() {
        val settings = RandomMindfulSettings(minMinutes = 3f, maxMinutes = 5f, restSeconds = 10)
        val snap = TimerEngine.startRandomMindful(settings, base, Random(7))
        val phaseEnd = snap.phaseEndEpochMs

        // Reopened 3 minutes after the bell was due.
        val r = TimerEngine.tick(snap, phaseEnd + 3 * minute, Random(7), randomSettings = settings)
        assertTrue("迟到的盲盒铃不应该响", r.events.none { it is TimerEvent.BlindBell })
        // Ring count must not include a bell the user never heard.
        assertEquals(0, r.snapshot.bellCount)
        // Focus time is still banked — the clock is real even if the sound was skipped.
        assertEquals(snap.phaseTotalMs, r.snapshot.focusAccumulatedMs)
    }

    @Test
    fun pomodoro_missedPhaseEnd_isSilentButSwitchesPhase() {
        val settings = PomodoroSettings(focusMinutes = 25, autoStartNextPhase = false)
        val snap = TimerEngine.startPomodoro(settings, base)
        val phaseEnd = snap.phaseEndEpochMs

        val r = TimerEngine.tick(snap, phaseEnd + 10 * minute, pomodoroSettings = settings)
        assertTrue(r.events.none { it is TimerEvent.Ring })
        // The phase change itself is a state fact, not a sound — it must still be reported.
        assertTrue(r.events.any { it is TimerEvent.PhaseChanged })
        assertEquals(1, r.snapshot.completedPomodoros)
    }

    @Test
    fun meditation_missedEndBellIsSilentButStillFinishes() {
        val settings = MeditationSettings(
            sessionMinutes = 10,
            prepSeconds = 0,
            intervalBellMinutes = 0,
            startBell = false,
            intervalBell = false,
            endBell = true
        )
        val snap = TimerEngine.startMeditation(settings, base)
        val r = TimerEngine.tick(
            snap, snap.phaseEndEpochMs + 30 * minute, meditationEndBell = true, medSound = null
        )
        assertTrue(r.events.none { it is TimerEvent.Ring })
        assertTrue(r.events.any { it is TimerEvent.Finished })
        assertEquals(RunStatus.IDLE, r.snapshot.status)
    }

    // ------------------------------------------------------------------
    // 结束事件自带真实时长：调用方不必再从设置里「猜」一遍
    // ------------------------------------------------------------------

    @Test
    fun meditationFinished_carriesRealPracticeTimeWithoutPrep() {
        val settings = MeditationSettings(
            sessionMinutes = 10,
            prepSeconds = 10,
            intervalBellMinutes = 0,
            startBell = false,
            intervalBell = false,
            endBell = true
        )
        val snap = TimerEngine.startMeditation(settings, base)
        assertEquals(10_000L, snap.prepMs)
        assertEquals(10 * minute + 10_000L, snap.phaseTotalMs)

        val r = TimerEngine.tick(snap, snap.phaseEndEpochMs)
        val finished = r.events.filterIsInstance<TimerEvent.Finished>().single()
        assertEquals(SessionType.MEDITATION, finished.type)
        // The 10s prep countdown must not be counted as practice.
        assertEquals(10 * minute, finished.practicedMs)
        assertEquals(10 * minute, finished.plannedMs)
        assertEquals(base, finished.startedAtEpochMs)
    }

    @Test
    fun meditationFinished_pausedTimeIsNotPracticed() {
        val settings = MeditationSettings(
            sessionMinutes = 10,
            prepSeconds = 0,
            intervalBellMinutes = 0,
            startBell = false,
            intervalBell = false,
            endBell = true
        )
        val snap = TimerEngine.startMeditation(settings, base)
        // Sit 5 minutes, pause for 15, resume, then let it end.
        val paused = TimerEngine.pause(snap, base + 5 * minute)
        val resumed = TimerEngine.resume(paused, base + 20 * minute)
        val r = TimerEngine.tick(resumed, resumed.phaseEndEpochMs)
        val finished = r.events.filterIsInstance<TimerEvent.Finished>().single()
        assertEquals(10 * minute, finished.practicedMs)
        assertEquals(10 * minute, finished.plannedMs)
    }

    @Test
    fun blindBoxFinished_carriesFocusTimeAndCap() {
        val settings = RandomMindfulSettings(minMinutes = 3f, maxMinutes = 5f, capMinutes = 1)
        val snap = TimerEngine.startRandomMindful(settings, base, Random(3))
        val r = TimerEngine.tick(snap, base + 1 * minute, Random(3), randomSettings = settings)
        val finished = r.events.filterIsInstance<TimerEvent.Finished>().single()
        assertEquals(SessionType.RANDOM_MINDFUL, finished.type)
        assertEquals(1 * minute, finished.practicedMs)
        assertEquals(1 * minute, finished.plannedMs)
        assertEquals(base, finished.startedAtEpochMs)
    }

    @Test
    fun intervalBell_producesNoFinishedEvent() {
        val settings = IntervalBellSettings(intervalMinutes = 10, enabledActiveWindow = false, enabledDnd = false)
        val snap = TimerEngine.startIntervalBell(settings, base)
        val r = TimerEngine.tick(snap, base + 60 * minute, intervalSettings = settings)
        assertTrue(r.events.none { it is TimerEvent.Finished })
    }
}
