package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import uk.gov.hmcts.reform.wataskhistoryloader.LoaderStep;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.Command;

import java.util.List;

/**
 * Undoes APPLY: removes every history row it added and puts the report records back as they were, working
 * from the audit in the work database. Run PLAN again afterwards; the stored plan no longer matches the replica.
 * It works on the database APPLY wrote to, the real replica or the local replica of a trial, and on no other.
 *
 * <p>The tasks of a page are spread over the {@link Workers}, as in APPLY.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class RollbackStep implements LoaderStep {

    private final LoaderProperties properties;
    private final ApplyRepository applyRepository;
    private final TaskRestorer taskRestorer;

    @Override
    public Command command() {
        return Command.ROLLBACK;
    }

    @Override
    public void run() {
        boolean realReplica = properties.getApply().isRealReplica();
        int rolledBack = 0;
        int failed = 0;
        try (Workers workers = new Workers(properties.getApply().getWorkers(), "rollback")) {
            applyRepository.claimFor(realReplica);
            taskRestorer.checkReplica();
            log.info("Rolling back on {}. Workers: {}", ApplyStep.describe(realReplica),
                     properties.getApply().getWorkers());

            List<AppliedTask> tasks = applyRepository.nextApplied("", ApplyRepository.PAGE_SIZE);
            while (!tasks.isEmpty()) {
                for (boolean done : workers.process(tasks, taskRestorer::rollback)) {
                    if (done) {
                        rolledBack++;
                    } else {
                        failed++;
                    }
                }
                tasks = applyRepository.nextApplied(tasks.getLast().taskId(), ApplyRepository.PAGE_SIZE);
            }
        }
        log.info("Rolled back {} tasks on {}", rolledBack, ApplyStep.describe(realReplica));
        if (failed > 0) {
            log.warn("{} tasks could not be rolled back and still carry the applied rows. The reasons are in the"
                         + " apply_failure table.", failed);
        }
    }
}
