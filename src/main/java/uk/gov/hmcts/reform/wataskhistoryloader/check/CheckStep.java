package uk.gov.hmcts.reform.wataskhistoryloader.check;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import uk.gov.hmcts.reform.wataskhistoryloader.LoaderStep;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.Command;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Counts the tasks whose state on the replica is not the primary's. It takes every task the primary has changed
 * since the gap started and holds the state of the primary's row against the state of the task's report record
 * on the replica, which is what the reports show. It does not look at the replica's tasks row or history.
 * For the tasks not in sync it logs the two states that differ ({@link StateDifferences}).
 *
 * <p>With history-loader.check.local-replica it runs the same check once more, on the local replica, for the
 * tasks that are not in sync on the replica. After a trial APPLY that says how many of them the trial has put
 * in sync. A task the local replica shows in the primary's state is fine, whatever the replica shows, so only
 * the others are logged: the two states that still differ, and why ({@link UnsyncedReasons}).
 *
 * <p>Reads the primary and the replica, and changes neither.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class CheckStep implements LoaderStep {

    private final LoaderProperties properties;
    private final TaskStateRepository repository;
    private final UnsyncedReasons reasons;

    @Override
    public Command command() {
        return Command.CHECK;
    }

    @Override
    public void run() {
        boolean localReplica = properties.getCheck().isLocalReplica();
        LocalDateTime gapStart = gapStart();
        long changed = repository.copyPrimaryTasksChangedSince(gapStart);
        log.info("The primary has changed {} tasks since the gap started at {}. Comparing their state with the"
                     + " replica's", changed, gapStart);

        StateDifferences onReplica = new StateDifferences("replica");
        StateDifferences onLocalReplica = new StateDifferences("local replica");
        List<PrimaryTask> tasks = repository.nextPrimaryTasks("");
        while (!tasks.isEmpty()) {
            List<PrimaryTask> unsynced = unsynced(tasks, repository::replicaTasks, onReplica);
            if (localReplica && !unsynced.isEmpty()) {
                unsynced(unsynced, repository::localReplicaTasks, onLocalReplica);
            }
            tasks = repository.nextPrimaryTasks(tasks.getLast().taskId());
        }

        log.info("Tasks whose state is not in sync on the replica: {} of {}", onReplica.tasks(), changed);
        if (localReplica) {
            log.info("After the trial APPLY, in sync on the local replica: {} of those {}. Still not in sync: {}",
                     onReplica.tasks() - onLocalReplica.tasks(), onReplica.tasks(), onLocalReplica.tasks());
            onLocalReplica.lines().forEach(log::info);
            reasons.of(onLocalReplica.taskIds()).forEach(reason -> log.info(
                "Still not in sync: {} {}. For example: {}", reason.tasks(), reason.reason(), reason.examples()));
        } else {
            onReplica.lines().forEach(log::info);
        }
    }

    /**
     * The tasks, of those given, that the replica asked does not show in the primary's state. Each is added to
     * the differences with the state that replica shows instead.
     */
    private static List<PrimaryTask> unsynced(List<PrimaryTask> tasks,
                                              Function<List<String>, Map<String, ReplicaTask>> replica,
                                              StateDifferences differences) {
        Map<String, ReplicaTask> onReplica = replica.apply(tasks.stream().map(PrimaryTask::taskId).toList());
        List<PrimaryTask> unsynced = tasks.stream()
            .filter(task -> !onReplica.get(task.taskId()).isInSyncWith(task))
            .toList();
        unsynced.forEach(task -> differences.add(task, onReplica.get(task.taskId())));
        return unsynced;
    }

    private LocalDateTime gapStart() {
        LocalDateTime gapStart = properties.getGapStart();
        if (gapStart == null) {
            throw new IllegalStateException("history-loader.gap-start is required; set it, for example with"
                + " --history-loader.gap-start=2026-11-03T14:08:00");
        }
        return gapStart;
    }
}
