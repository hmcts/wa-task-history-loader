package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkersTest {

    @Test
    void worksOnTheTasksOfAPageSideBySide() {
        // Each task waits until all three are in progress, which only happens if they run side by side.
        CyclicBarrier allThreeAtOnce = new CyclicBarrier(3);
        try (Workers workers = new Workers(3, "test")) {
            List<String> done = workers.process(List.of("t1", "t2", "t3"), task -> {
                await(allThreeAtOnce);
                return task + " done";
            });

            assertThat(done).containsExactly("t1 done", "t2 done", "t3 done");
        }
    }

    @Test
    void returnsTheResultsInTheOrderOfTheTasksWhateverOrderTheyFinishIn() {
        try (Workers workers = new Workers(3, "test")) {
            List<Integer> results = workers.process(List.of(300, 150, 0), delay -> {
                sleep(delay);
                return delay;
            });

            assertThat(results).containsExactly(300, 150, 0);
        }
    }

    @Test
    void namesItsThreadsAfterTheStep() {
        try (Workers workers = new Workers(2, "apply")) {
            List<String> threads = workers.process(List.of("t1"), task -> Thread.currentThread().getName());

            assertThat(threads.getFirst()).startsWith("apply-worker-");
        }
    }

    @Test
    void throwsWhatATaskThrewOnceTheRestOfThePageIsDone() {
        IllegalArgumentException failure = new IllegalArgumentException("work database gone");
        AtomicBoolean secondTaskDone = new AtomicBoolean();
        try (Workers workers = new Workers(2, "test")) {
            assertThatThrownBy(() -> workers.process(List.of("t1", "t2"), task -> {
                if ("t1".equals(task)) {
                    throw failure;
                }
                sleep(100);
                secondTaskDone.set(true);
                return task;
            })).isSameAs(failure);
        }

        assertThat(secondTaskDone).isTrue();
    }

    @Test
    void refusesFewerThanOneWorker() {
        assertThatThrownBy(() -> new Workers(0, "test"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("history-loader.apply.workers must be at least 1, not 0");
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("the tasks did not run side by side", e);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
