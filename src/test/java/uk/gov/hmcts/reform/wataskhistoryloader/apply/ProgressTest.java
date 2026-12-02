package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.reform.wataskhistoryloader.apply.ApplyOutcome.FAILED;
import static uk.gov.hmcts.reform.wataskhistoryloader.apply.ApplyOutcome.INSERTED;
import static uk.gov.hmcts.reform.wataskhistoryloader.apply.ApplyOutcome.SEEDED;

class ProgressTest {

    private final MovableClock clock = new MovableClock();
    private final LogLines log = new LogLines();

    @AfterEach
    void tearDown() {
        log.close();
    }

    @Test
    void saysHowFarItIsHowFastItGoesAndHowLongIsLeft() {
        Progress<ApplyOutcome> progress = new Progress<>("APPLY", 1000, clock);

        finish(progress, INSERTED, 249);
        clock.advance(Duration.ofSeconds(100));
        progress.taskDone(FAILED);

        // 250 tasks in 100 seconds is 2.5 a second, and the 750 left take 300 seconds at that speed.
        assertThat(log.lines()).containsExactly(
            "APPLY: 250 of 1000 tasks done (25.0%) in 1m 40s. Speed: 2.5 tasks/s. About 5m 0s left."
                + " Outcomes so far: {INSERTED=249, FAILED=1}");
    }

    @Test
    void staysQuietUntilTheIntervalHasPassed() {
        Progress<ApplyOutcome> progress = new Progress<>("APPLY", 1000, clock);

        clock.advance(Progress.INTERVAL.minusSeconds(1));
        finish(progress, INSERTED, 50);

        assertThat(log.lines()).isEmpty();
    }

    @Test
    void writesOneLineAnIntervalHoweverManyTasksFinishInIt() {
        Progress<ApplyOutcome> progress = new Progress<>("APPLY", 1000, clock);

        clock.advance(Progress.INTERVAL);
        finish(progress, INSERTED, 50);
        assertThat(log.lines()).hasSize(1);

        clock.advance(Progress.INTERVAL);
        finish(progress, INSERTED, 50);
        assertThat(log.lines()).hasSize(2);
        assertThat(log.lines().getLast()).startsWith("APPLY: 51 of 1000 tasks done (5.1%) in 20s.");
    }

    @Test
    void neverSaysMoreThanAllOfItIsDone() {
        // More tasks finished than the step set out to do.
        Progress<ApplyOutcome> progress = new Progress<>("ROLLBACK", 1, clock);

        progress.taskDone(INSERTED);
        clock.advance(Progress.INTERVAL);
        progress.taskDone(INSERTED);

        assertThat(log.lines()).containsExactly(
            "ROLLBACK: 2 of 2 tasks done (100.0%) in 10s. Speed: 0.2 tasks/s. About 0s left."
                + " Outcomes so far: {INSERTED=2}");
    }

    @Test
    void countsTheTasksByOutcomeInTheOrderTheOutcomesAreDeclared() {
        Progress<ApplyOutcome> progress = new Progress<>("APPLY", 10, clock);

        progress.taskDone(FAILED);
        finish(progress, SEEDED, 2);
        finish(progress, INSERTED, 3);

        assertThat(progress.done()).isEqualTo(6);
        assertThat(progress.done(SEEDED)).isEqualTo(2);
        assertThat(progress.done(ApplyOutcome.SYNCED)).isZero();
        assertThat(progress.outcomes()).containsExactly(
            Map.entry(INSERTED, 3), Map.entry(SEEDED, 2), Map.entry(FAILED, 1));
    }

    @Test
    void handsTheOutcomeBackToTheWorker() {
        Progress<ApplyOutcome> progress = new Progress<>("APPLY", 10, clock);

        assertThat(progress.taskDone(SEEDED)).isEqualTo(SEEDED);
    }

    @Test
    void countsEveryTaskWhenWorkersReportAtTheSameTime() {
        Progress<ApplyOutcome> progress = new Progress<>("APPLY", 8000, clock);

        try (Workers workers = new Workers(8, "test")) {
            workers.process(IntStream.range(0, 8000).boxed().toList(), task -> progress.taskDone(INSERTED));
        }

        assertThat(progress.done()).isEqualTo(8000);
        assertThat(progress.done(INSERTED)).isEqualTo(8000);
    }

    @Test
    void saysHowLongTheStepTook() {
        Progress<ApplyOutcome> progress = new Progress<>("APPLY", 10, clock);

        clock.advance(Duration.ofMinutes(62).plusSeconds(5));

        assertThat(progress.took()).isEqualTo("1h 2m");
    }

    @Test
    void writesTimeAsAPersonWouldSayIt() {
        assertThat(List.of(0, 42, 60, 725, 3599, 3600, 8040, 90000)).map(Duration::ofSeconds).map(Progress::readable)
            .containsExactly("0s", "42s", "1m 0s", "12m 5s", "59m 59s", "1h 0m", "2h 14m", "25h 0m");
    }

    private static void finish(Progress<ApplyOutcome> progress, ApplyOutcome outcome, int tasks) {
        for (int task = 0; task < tasks; task++) {
            progress.taskDone(outcome);
        }
    }
}
