package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import uk.gov.hmcts.reform.wataskhistoryloader.LoaderStep;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.Command;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.Target;

import java.util.List;

/**
 * Undoes APPLY: removes every history row it added and puts the report records back as they were, working
 * from the audit in the work database. Run PLAN again afterwards; the stored plan no longer matches the replica.
 * It works on the target APPLY had, the replica or the local replica of a trial, and on no other.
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
        Target target = properties.getApply().getTarget();
        if (target == Target.REPLICA && !properties.getApply().isEnabled()) {
            throw new IllegalStateException(
                "ROLLBACK changes replica data and is switched off. Run it again with"
                    + " history-loader.apply.enabled=true.");
        }
        applyRepository.claimFor(target);
        taskRestorer.checkReplica();

        int rolledBack = 0;
        int failed = 0;
        List<AppliedTask> tasks = applyRepository.nextApplied("", ApplyRepository.PAGE_SIZE);
        while (!tasks.isEmpty()) {
            for (AppliedTask task : tasks) {
                if (taskRestorer.rollback(task)) {
                    rolledBack++;
                } else {
                    failed++;
                }
            }
            tasks = applyRepository.nextApplied(tasks.getLast().taskId(), ApplyRepository.PAGE_SIZE);
        }
        log.info("Rolled back {} tasks on {}", rolledBack, ApplyStep.describe(target));
        if (failed > 0) {
            log.warn("{} tasks could not be rolled back and still carry the applied rows. The reasons are in the"
                         + " apply_failure table.", failed);
        }
    }
}
