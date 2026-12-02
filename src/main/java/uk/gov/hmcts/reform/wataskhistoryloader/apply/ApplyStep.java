package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import uk.gov.hmcts.reform.wataskhistoryloader.LoaderStep;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.Command;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Pushes the plan to the replica: inserts the planned history rows, copies missing or stale task rows from
 * the snapshot, and rebuilds the report records of every task it touches. The plan and the snapshot are read
 * from the work database; the replica receives finished rows and nothing else.
 *
 * <p>Unless history-loader.apply.real-replica is true, this is a trial: the same changes are made to the
 * local replica, which is first given the replica's own rows of each task, and the replica is only read.
 *
 * <p>The tasks of a page are spread over the {@link Workers}, and the next page is read once the whole page is
 * done.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class ApplyStep implements LoaderStep {

    private final LoaderProperties properties;
    private final ApplyRepository applyRepository;
    private final TaskRestorer taskRestorer;
    private final LocalReplicaCopier localReplicaCopier;

    @Override
    public Command command() {
        return Command.APPLY;
    }

    @Override
    public void run() {
        LoaderProperties.Apply settings = properties.getApply();
        boolean realReplica = settings.isRealReplica();
        Map<ApplyOutcome, Integer> outcomes = new EnumMap<>(ApplyOutcome.class);
        int handled = 0;
        try (Workers workers = new Workers(settings.getWorkers(), "apply")) {
            applyRepository.claimFor(realReplica);
            taskRestorer.checkReplica();
            log.info("Applying the plan to {}. Workers: {}", describe(realReplica), settings.getWorkers());

            List<PlannedTask> tasks = applyRepository.nextPlanned("", pageSize(settings, handled));
            while (!tasks.isEmpty()) {
                if (!realReplica) { // Sync the local replica with real replica with current records
                    localReplicaCopier.copy(tasks.stream().map(PlannedTask::taskId).toList());
                }
                for (ApplyOutcome outcome : workers.process(tasks, taskRestorer::apply)) {
                    outcomes.merge(outcome, 1, Integer::sum);
                }
                handled += tasks.size();
                int next = pageSize(settings, handled);
                tasks = next == 0 ? List.of() : applyRepository.nextPlanned(tasks.getLast().taskId(), next);
            }
        }

        log.info("Applied {} tasks to {}. Outcomes: {}", handled, describe(realReplica), outcomes);
        if (outcomes.containsKey(ApplyOutcome.FAILED)) {
            log.warn("{} tasks failed and were left untouched. The reasons are in the apply_failure table.",
                     outcomes.get(ApplyOutcome.FAILED));
        }
        if (outcomes.containsKey(ApplyOutcome.DEFERRED_CHANGED_SINCE_SNAPSHOT)) {
            log.warn("{} tasks changed on the primary after the snapshot. Run SNAPSHOT, EXTRACT, PLAN and APPLY"
                         + " again to pick them up.", outcomes.get(ApplyOutcome.DEFERRED_CHANGED_SINCE_SNAPSHOT));
        }
    }

    static String describe(boolean realReplica) {
        return realReplica
            ? "the real replica"
            : "the local replica (a trial; set history-loader.apply.real-replica=true for the real one)";
    }

    private static int pageSize(LoaderProperties.Apply settings, int handled) {
        if (settings.getMaxTasks() <= 0) {
            return ApplyRepository.PAGE_SIZE;
        }
        return Math.max(0, Math.min(ApplyRepository.PAGE_SIZE, settings.getMaxTasks() - handled));
    }
}
