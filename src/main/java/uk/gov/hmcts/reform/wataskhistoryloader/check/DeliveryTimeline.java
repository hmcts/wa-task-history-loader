package uk.gov.hmcts.reform.wataskhistoryloader.check;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.LongSummaryStatistics;
import java.util.Objects;
import java.util.stream.LongStream;
import java.util.stream.Stream;

/**
 * The last change of every checked task in the order the primary made them, told as runs that reached the
 * replica's tasks row and runs that did not. A task in sync shows that its last change arrived. A task whose
 * row is behind shows two things: the last change the replica has of it arrived, and the primary's last change
 * did not.
 *
 * <p>It runs from the oldest change the replica still has of a task that is behind to the newest change that
 * is missing. A run of missing changes with nothing arriving in it is a time replication delivered nothing.
 * Changes that arrive between missing ones say that replication was running and passed those rows by.
 *
 * <p>The replica numbers its history rows as it writes them. So a row with a higher number than a row of a
 * later run was written to the replica after it: it was not there yet when the later changes came.
 */
final class DeliveryTimeline {

    private record Change(LocalDateTime made, boolean arrived, Long historyRow) {
    }

    private DeliveryTimeline() {
    }

    /**
     * One line for each run, oldest first. Empty when no task's row is behind.
     */
    static List<String> of(List<CheckedTask> checked) {
        List<CheckedTask> behind = checked.stream().filter(CheckedTask::rowIsBehind).toList();
        if (behind.isEmpty()) {
            return List.of();
        }
        LocalDateTime from = behind.stream().map(CheckedTask::replicaLastChanged)
            .min(Comparator.naturalOrder()).orElseThrow();
        LocalDateTime to = behind.stream().map(CheckedTask::lostChange)
            .max(Comparator.naturalOrder()).orElseThrow();
        List<Change> changes = Stream.concat(
                checked.stream().map(CheckedTask::replica).filter(replica -> replica.taskUpdated() != null)
                    .map(replica -> new Change(replica.taskUpdated(), true, replica.historyRow())),
                behind.stream().map(task -> new Change(task.lostChange(), false, null)))
            .filter(change -> !change.made().isBefore(from) && !change.made().isAfter(to))
            .sorted(Comparator.comparing(Change::made))
            .toList();

        List<List<Change>> runs = new ArrayList<>();
        int start = 0;
        for (int end = 1; end <= changes.size(); end++) {
            if (end == changes.size() || changes.get(end).arrived() != changes.get(start).arrived()) {
                runs.add(changes.subList(start, end));
                start = end;
            }
        }

        // Newest run first, so that each run is held against the rows of every run after it.
        List<String> lines = new ArrayList<>();
        long firstRowOfLaterRuns = Long.MAX_VALUE;
        for (List<Change> run : runs.reversed()) {
            lines.add(describe(run, firstRowOfLaterRuns));
            firstRowOfLaterRuns = Math.min(firstRowOfLaterRuns, historyRows(run).min().orElse(Long.MAX_VALUE));
        }
        return lines.reversed();
    }

    private static String describe(List<Change> run, long firstRowOfLaterRuns) {
        String changes = "changes %d, made from %s to %s".formatted(
            run.size(), run.getFirst().made(), run.getLast().made());
        if (!run.getFirst().arrived()) {
            return "MISSING: " + changes;
        }
        LongSummaryStatistics rows = historyRows(run).summaryStatistics();
        if (rows.getCount() == 0) {
            return "arrived: " + changes;
        }
        long writtenLate = historyRows(run).filter(row -> row > firstRowOfLaterRuns).count();
        return "arrived: %s, history rows %d to %d%s".formatted(
            changes, rows.getMin(), rows.getMax(),
            writtenLate == 0 ? "" : ", %d of them written after changes of a later run".formatted(writtenLate));
    }

    private static LongStream historyRows(List<Change> run) {
        return run.stream().map(Change::historyRow).filter(Objects::nonNull).mapToLong(Long::longValue);
    }
}
