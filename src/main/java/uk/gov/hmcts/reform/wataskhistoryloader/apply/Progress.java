package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Keeps the log posted while APPLY or ROLLBACK works through its tasks: how many are done out of how many, how
 * fast they go, and about how long the rest will take. The workers report each task as it finishes. A line is
 * written at most once every {@link #INTERVAL}, however many tasks finish in between.
 *
 * <p>The time left is the tasks left at the average speed since the step started, so it settles as the step goes
 * on. In a trial that speed includes copying each page of tasks from the replica.
 *
 * @param <O> the ways a task can end
 */
@Slf4j
final class Progress<O extends Enum<O>> {

    /** The shortest time between two lines. */
    static final Duration INTERVAL = Duration.ofSeconds(10);

    private final String step;
    private final int total;
    private final Clock clock;
    private final Instant started;
    private final Map<O, Integer> outcomes = new TreeMap<>();
    private Instant lastLine;
    private int done;

    /**
     * Starts timing the step.
     *
     * @param step  names the step in every line, as in APPLY
     * @param total how many tasks the step sets out to do
     */
    Progress(String step, int total, Clock clock) {
        this.step = step;
        this.total = total;
        this.clock = clock;
        this.started = clock.instant();
        this.lastLine = started;
    }

    /**
     * Counts one finished task, and writes a line if the last one is {@link #INTERVAL} old. Returns the outcome
     * it was given, so a worker can report its task and hand the outcome on in one go.
     */
    synchronized O taskDone(O outcome) {
        outcomes.merge(outcome, 1, Integer::sum);
        done++;
        Instant now = clock.instant();
        if (Duration.between(lastLine, now).compareTo(INTERVAL) >= 0) {
            lastLine = now;
            write(Duration.between(started, now));
        }
        return outcome;
    }

    private void write(Duration elapsed) {
        // Never fewer than are done, so a count that was short cannot turn into more than 100% or time owed.
        int of = Math.max(total, done);
        double perSecond = done * 1000.0 / elapsed.toMillis();
        Duration left = elapsed.multipliedBy(of - done).dividedBy(done);
        log.info("{}: {} of {} tasks done ({}%) in {}. Speed: {} tasks/s. About {} left. Outcomes so far: {}",
                 step, done, of, oneDecimal(100.0 * done / of), readable(elapsed), oneDecimal(perSecond),
                 readable(left), outcomes);
    }

    /** How many tasks have finished, whatever their outcome. */
    synchronized int done() {
        return done;
    }

    /** How many tasks have finished with this outcome. */
    synchronized int done(O outcome) {
        return outcomes.getOrDefault(outcome, 0);
    }

    /** The finished tasks counted by outcome, in the order the outcomes are declared. */
    synchronized Map<O, Integer> outcomes() {
        return new TreeMap<>(outcomes);
    }

    /** How long the step has been going, as the log writes it. */
    String took() {
        return readable(Duration.between(started, clock.instant()));
    }

    /**
     * A length of time as a person would say it: 42s, 12m 5s, 2h 14m. Seconds are left out from an hour on,
     * where they no longer matter.
     */
    static String readable(Duration time) {
        long seconds = time.toSeconds();
        if (seconds < 60) {
            return seconds + "s";
        }
        if (seconds < 3600) {
            return "%dm %ds".formatted(seconds / 60, seconds % 60);
        }
        return "%dh %dm".formatted(seconds / 3600, seconds % 3600 / 60);
    }

    private static String oneDecimal(double number) {
        return String.format(Locale.ROOT, "%.1f", number);
    }
}
