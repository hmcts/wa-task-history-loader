package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import uk.gov.hmcts.reform.wataskhistoryloader.LoaderStep;
import uk.gov.hmcts.reform.wataskhistoryloader.apply.PrimaryStateRepository.SlotState;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.Command;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.Mode;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.Target;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.SettingRepository;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Pushes the plan to the replica: inserts the planned history rows, copies missing or stale task rows from
 * the snapshot, and rebuilds the report records of every task it touches. The plan and the snapshot are read
 * from the work database; the replica receives finished rows and nothing else.
 *
 * <p>Unless the replica is named as the target, this is a trial: the same changes are made to the local
 * replica, which is first given the replica's own rows of each task, and the replica is only read.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class ApplyStep implements LoaderStep {

    private final LoaderProperties properties;
    private final ApplyRepository applyRepository;
    private final TaskRestorer taskRestorer;
    private final LocalReplicaCopier localReplicaCopier;
    private final PrimaryStateRepository primaryState;
    private final SettingRepository settingRepository;

    @Override
    public Command command() {
        return Command.APPLY;
    }

    @Override
    public void run() {
        LoaderProperties.Apply settings = properties.getApply();
        if (properties.getMode() != Mode.RESTORE) {
            throw new IllegalStateException("APPLY only runs in RESTORE mode. A back-test never changes replica data.");
        }
        Target target = settings.getTarget();
        if (target == Target.REPLICA && !settings.isEnabled()) {
            throw new IllegalStateException(
                "APPLY changes replica data and is switched off. Review the REPORT and the back-test, then"
                    + " run it again with history-loader.apply.enabled=true.");
        }
        applyRepository.claimFor(target);
        // Nothing replicates into the local replica, so a trial has no replication to wait for.
        if (target == Target.REPLICA && applyRepository.hasPlannedTaskRowCopies()
            && !settings.isSkipReplicationCheck()) {
            requireReplicationToHavePassedTheSnapshot(settings.getReplicationSlot());
        }
        taskRestorer.checkReplica();
        log.info("Applying the plan to {}", describe(target));

        Map<ApplyOutcome, Integer> outcomes = new EnumMap<>(ApplyOutcome.class);
        int handled = 0;
        List<PlannedTask> tasks = applyRepository.nextPlanned("", pageSize(settings, handled));
        while (!tasks.isEmpty()) {
            if (target == Target.LOCAL) {
                localReplicaCopier.copy(tasks.stream().map(PlannedTask::taskId).toList());
            }
            for (PlannedTask task : tasks) {
                outcomes.merge(taskRestorer.apply(task, settings.getRebuildMode()), 1, Integer::sum);
            }
            handled += tasks.size();
            int next = pageSize(settings, handled);
            tasks = next == 0 ? List.of() : applyRepository.nextPlanned(tasks.getLast().taskId(), next);
        }

        log.info("Applied {} tasks to {}. Outcomes: {}", handled, describe(target), outcomes);
        if (outcomes.containsKey(ApplyOutcome.FAILED)) {
            log.warn("{} tasks failed and were left untouched. The reasons are in the apply_failure table.",
                     outcomes.get(ApplyOutcome.FAILED));
        }
        if (outcomes.containsKey(ApplyOutcome.DEFERRED_CHANGED_SINCE_SNAPSHOT)) {
            log.warn("{} tasks changed on the primary after the snapshot. Run SNAPSHOT, EXTRACT, PLAN and APPLY"
                         + " again to pick them up.", outcomes.get(ApplyOutcome.DEFERRED_CHANGED_SINCE_SNAPSHOT));
        }
    }

    /**
     * A task missing from the replica, or behind on it, may simply not have arrived yet. Copying it by
     * hand and then receiving it through replication would stop replication on a duplicate key, or write
     * the same change twice. Once the subscription has confirmed everything up to the point where the
     * primary was read, whatever the replica still lacks was lost, and copying it is safe.
     */
    private void requireReplicationToHavePassedTheSnapshot(String slotName) {
        if (slotName == null || slotName.isBlank()) {
            throw new IllegalStateException(
                "Set history-loader.apply.replication-slot to the primary's slot that feeds the replica's tasks"
                    + " table (see pg_replication_slots). For a rehearsal on a restored copy, set"
                    + " history-loader.apply.skip-replication-check=true instead.");
        }
        String snapshotPosition = settingRepository.find(SettingRepository.SNAPSHOT_LSN).orElseThrow(
            () -> new IllegalStateException(
                "The snapshot does not record where the primary's log stood. Run SNAPSHOT and PLAN again."));
        SlotState slot = primaryState.slotState(slotName, snapshotPosition).orElseThrow(
            () -> new IllegalStateException("The primary has no replication slot named " + slotName + "."));
        if (!slot.active()) {
            throw new IllegalStateException(
                "Replication slot " + slotName + " is not active, so it cannot be told whether tasks missing"
                    + " from the replica are lost or only late. Start replication first.");
        }
        if (!slot.passedPosition()) {
            throw new IllegalStateException(
                "Replication slot " + slotName + " has not yet confirmed the point where the primary was read ("
                    + snapshotPosition + "). Wait for the replica to catch up and run APPLY again.");
        }
    }

    static String describe(Target target) {
        return target == Target.REPLICA
            ? "the replica"
            : "the local replica (a trial; set history-loader.apply.target=REPLICA for the real one)";
    }

    private static int pageSize(LoaderProperties.Apply settings, int handled) {
        if (settings.getMaxTasks() <= 0) {
            return ApplyRepository.PAGE_SIZE;
        }
        return Math.max(0, Math.min(ApplyRepository.PAGE_SIZE, settings.getMaxTasks() - handled));
    }
}
