package uk.gov.hmcts.reform.wataskhistoryloader.check;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import uk.gov.hmcts.reform.wataskhistoryloader.LoaderStep;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.Command;

import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Finds out why tasks show another state on the replica than on the primary. For every task of the given cases
 * it follows the state along the way a change takes: the primary's row, the replica's copy of that row, the
 * history the replica writes from it, and the report record built from that history. The first place where the
 * state is no longer the primary's is the {@link Cause}.
 *
 * <p>For the tasks that are not in sync it then asks App Insights what Task Management did to them that the
 * replica does not have, and which replication faults Task Management has logged since.
 *
 * <p>Reads the primary, the replica and App Insights, and changes nothing.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class CheckStep implements LoaderStep {

    private final LoaderProperties properties;
    private final TaskStateRepository repository;
    private final AppInsightsEvidence appInsights;
    private final Clock clock;

    @Override
    public Command command() {
        return Command.CHECK;
    }

    /**
     * Prints the tasks of each case, the causes with the tasks each one explains, and the evidence App Insights
     * has. What the databases say is printed first, so it is there even when App Insights cannot be asked.
     */
    @Override
    public void run() {
        Gap gap = new Gap(properties.getGapStart(), properties.getGapEnd());
        List<String> caseIds = CaseIds.readFrom(caseIdsFile());
        List<PrimaryTask> tasks = repository.primaryTasks(caseIds);
        // Asked before the tasks are read from the replica: a change that is missing there is then certain not
        // to have arrived by the time replication had come this far.
        LocalDateTime replicaReached = repository.newestReplicaChange();
        Map<String, ReplicaTask> replica = repository.replicaTasks(tasks.stream().map(PrimaryTask::taskId).toList());
        List<CheckedTask> checked = tasks.stream()
            .map(task -> CheckedTask.of(task, replica.get(task.taskId()), gap, replicaReached))
            .toList();
        List<CheckedTask> notInSync = checked.stream().filter(task -> !task.inSync()).toList();
        LocalDateTime now = LocalDateTime.now(clock);

        log.info("Checked {} cases: tasks on the primary {}, in sync {}, not in sync {}",
                 caseIds.size(), checked.size(), checked.size() - notInSync.size(), notInSync.size());
        log.info("The replication gap is set as {} to {}", gap.start(), gap.end());
        log.info("The newest change the replica has of any task was made at {}. It is now {}", replicaReached, now);
        printCases(caseIds, checked);
        printCauses(checked);
        printTimeline(checked);
        if (!notInSync.isEmpty()) {
            printAppInsightsEvidence(notInSync, now);
        }
    }

    private static void printCases(List<String> caseIds, List<CheckedTask> checked) {
        Map<String, List<CheckedTask>> byCase = checked.stream().collect(Collectors.groupingBy(CheckedTask::caseId));
        log.info("== Tasks by case ==");
        for (String caseId : caseIds) {
            List<CheckedTask> tasks = byCase.getOrDefault(caseId, List.of());
            long inSync = tasks.stream().filter(CheckedTask::inSync).count();
            if (tasks.isEmpty()) {
                log.warn("case {}: the primary has no task for it", caseId);
            } else {
                log.info("case {}: tasks {}, in sync {}, not in sync {}",
                         caseId, tasks.size(), inSync, tasks.size() - inSync);
            }
        }
    }

    private static void printCauses(List<CheckedTask> checked) {
        Map<Cause, List<CheckedTask>> byCause = checked.stream().collect(Collectors.groupingBy(
            CheckedTask::cause, () -> new EnumMap<>(Cause.class), Collectors.toList()));
        byCause.forEach((cause, explained) -> {
            log.info("== {}: {} of {} tasks. {} ==", cause, explained.size(), checked.size(), cause.explanation());
            if (cause != Cause.IN_SYNC) {
                // When they lie close together, they mark the time at which replication failed.
                List<LocalDateTime> lost = lostChanges(explained);
                log.info("The changes missing on the replica were made from {} to {}",
                         lost.getFirst(), lost.getLast());
                explained.forEach(task -> log.info("{}", task));
            }
        });
    }

    /** Oldest first. */
    private static List<LocalDateTime> lostChanges(List<CheckedTask> tasks) {
        return tasks.stream().map(CheckedTask::lostChange).sorted().toList();
    }

    private static void printTimeline(List<CheckedTask> checked) {
        List<String> runs = DeliveryTimeline.of(checked);
        if (!runs.isEmpty()) {
            log.info("== Each task's last change in the order the primary made them: what reached the replica and"
                         + " what did not. The replica numbers its history rows as it writes them, so a row with a"
                         + " higher number than a later run's was written late ==");
            runs.forEach(run -> log.info("{}", run));
        }
    }

    /**
     * Asks for the requests of the time in which the replica fell behind on these tasks, from the oldest
     * change it still has of one of them to the newest change the primary made to one, and for what was logged
     * about replication from that oldest change until now: what ended a fault is logged after it. The gap
     * dates play no part in it, so what App Insights says stands on its own beside them.
     */
    private void printAppInsightsEvidence(List<CheckedTask> notInSync, LocalDateTime now) {
        if (!appInsights.isConfigured()) {
            log.warn("App Insights was not asked: no App Insights resource is named. Set APP_INSIGHTS_APP_ID and"
                         + " APP_INSIGHTS_BEARER_TOKEN, as for EXTRACT, to see what Task Management did.");
            return;
        }
        LocalDateTime from = notInSync.stream().map(CheckedTask::replicaLastChanged)
            .min(Comparator.naturalOrder()).orElseThrow();
        // A request starts before the change it makes is stamped, so a minute past the last change is ample.
        LocalDateTime to = notInSync.stream().map(task -> task.primary().lastUpdatedTimestamp())
            .filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(from).plusMinutes(1);
        Map<String, CheckedTask> byTaskId = notInSync.stream()
            .collect(Collectors.toMap(CheckedTask::taskId, Function.identity()));

        log.info("== App Insights: what Task Management did to these tasks after the last change the replica has"
                     + " of them (it keeps a sample, so a request can be missing) ==");
        print(appInsights.taskRequests(byTaskId.keySet(), from, to).stream()
                  .filter(request -> byTaskId.containsKey(request.taskId()))
                  .filter(request -> request.time().isAfter(byTaskId.get(request.taskId()).replicaLastChanged()))
                  .toList());

        log.info("== App Insights: what Task Management logged about replication from {} to {}: how often its check"
                     + " was asked for, and its faults by day. TASK_REPLICATION_ERROR: one of the five tasks changed"
                     + " last was not on the replica 20 seconds later ==", from, now);
        print(appInsights.replicationLog(from, now));
    }

    private static void print(List<?> lines) {
        lines.forEach(line -> log.info("{}", line));
        if (lines.isEmpty()) {
            log.info("(none)");
        }
    }

    private Path caseIdsFile() {
        Path file = properties.getCheck().getCaseIdsFile();
        if (file == null) {
            throw new IllegalStateException("history-loader.check.case-ids-file is required; set it, for example "
                + "with --history-loader.check.case-ids-file=/path/to/case-ids.csv");
        }
        return file;
    }
}
