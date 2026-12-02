package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import uk.gov.hmcts.reform.wataskhistoryloader.LoaderStep;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.Command;

import java.time.Clock;
import java.util.List;

/**
 * Undoes APPLY: removes every history row it added and puts the report records back as they were, working
 * from the audit in the work database. Run PLAN again afterwards; the stored plan no longer matches the replica.
 * It works on the database APPLY wrote to, the real replica or the local replica of a trial, and on no other.
 *
 * <p>The tasks of a page are spread over the {@link Workers}, as in APPLY, and the log follows them the same way:
 * how many tasks there are before the first, and {@link Progress} from there.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class RollbackStep implements LoaderStep {

    /** How ROLLBACK left one task. */
    private enum Outcome {
        ROLLED_BACK,
        /** Still carries the applied rows; the reason is in the apply_failure table. */
        FAILED
    }

    private final LoaderProperties properties;
    private final ApplyRepository applyRepository;
    private final TaskRestorer taskRestorer;
    private final Clock clock;

    @Override
    public Command command() {
        return Command.ROLLBACK;
    }

    @Override
    public void run() {
        LoaderProperties.Apply settings = properties.getApply();
        boolean realReplica = settings.isRealReplica();
        Progress<Outcome> progress;
        try (Workers workers = new Workers(settings.getWorkers(), "rollback")) {
            applyRepository.claimFor(realReplica);
            taskRestorer.checkReplica();
            int applied = applyRepository.countApplied();
            log.info("Rolling back on {}. Tasks to roll back: {}. Workers: {}",
                     ApplyStep.describe(realReplica), applied, settings.getWorkers());
            progress = new Progress<>("ROLLBACK", applied, clock);

            List<AppliedTask> tasks = applyRepository.nextApplied("", ApplyRepository.PAGE_SIZE);
            while (!tasks.isEmpty()) {
                workers.process(tasks, task -> progress.taskDone(
                    taskRestorer.rollback(task) ? Outcome.ROLLED_BACK : Outcome.FAILED));
                tasks = applyRepository.nextApplied(tasks.getLast().taskId(), ApplyRepository.PAGE_SIZE);
            }
        }
        log.info("Rolled back {} tasks on {} in {}",
                 progress.done(Outcome.ROLLED_BACK), ApplyStep.describe(realReplica), progress.took());
        int failed = progress.done(Outcome.FAILED);
        if (failed > 0) {
            log.warn("{} tasks could not be rolled back and still carry the applied rows. The reasons are in the"
                         + " apply_failure table.", failed);
        }
    }
}
