package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;

/**
 * The threads APPLY and ROLLBACK spread a page of tasks over, history-loader.apply.workers of them. Each task is
 * a transaction of its own that locks only that task's rows, so tasks on different workers never wait for each
 * other, and the order they finish in does not matter.
 */
final class Workers implements AutoCloseable {

    private final ExecutorService threads;

    /**
     * Fails for fewer than one worker, before the step has touched anything.
     *
     * @param step names the threads, as in apply-worker-1
     */
    Workers(int count, String step) {
        if (count < 1) {
            throw new IllegalStateException("history-loader.apply.workers must be at least 1, not " + count);
        }
        threads = Executors.newFixedThreadPool(count, Thread.ofPlatform().name(step + "-worker-", 1).factory());
    }

    /**
     * Does the work for every task of a page and waits until all of it is done. The results come in the order
     * of the tasks. A task's own failures are for the work to record. Anything the work throws, the work
     * database out of reach say, is thrown here once the rest of the page is done, and stops the step as it
     * would without workers.
     */
    <T, R> List<R> process(List<T> tasks, Function<T, R> work) {
        List<Callable<R>> calls = tasks.stream().<Callable<R>>map(task -> () -> work.apply(task)).toList();
        try {
            return threads.invokeAll(calls).stream().map(Workers::result).toList();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while the workers were busy", e);
        }
    }

    private static <R> R result(Future<R> future) {
        if (future.state() == Future.State.FAILED) {
            Throwable failure = future.exceptionNow();
            throw failure instanceof RuntimeException e ? e : new IllegalStateException(failure);
        }
        return future.resultNow();
    }

    @Override
    public void close() {
        threads.close();
    }
}
