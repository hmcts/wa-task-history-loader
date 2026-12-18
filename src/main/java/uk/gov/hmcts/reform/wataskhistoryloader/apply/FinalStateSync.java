package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import uk.gov.hmcts.reform.wataskhistoryloader.apply.PlannedTask.HistoryRows;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;

import java.time.LocalDateTime;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The last thing APPLY does: makes the replica show the final state the primary has for every task of the
 * snapshot, whatever PLAN made of the task. A task PLAN could not resolve or found nothing to add to, or one
 * APPLY failed on, can still be out of sync in one of two ways, and both are put right here.
 *
 * <ul>
 * <li>Its tasks row on the replica is older than the primary's, or missing. The primary's row is copied, and
 * the replica's own triggers then write the history row and set the report record's state, as replication
 * would have.</li>
 * <li>It has no report record. The replica builds one only from a history that starts with the task's
 * creation, so where that row is missing one is made from the primary's row: the task as it is now, unassigned,
 * at the time it was created, with nobody named as its writer.</li>
 * </ul>
 *
 * <p>Each such task goes to {@link TaskRestorer} as a plan of its own: that creation row where it is needed,
 * and the primary's row. So it is locked, audited and rolled back like every task APPLY changes, and a row
 * replication has moved on since is not overwritten.
 *
 * <p>Only the final state is put right: history lost on the way stays lost. The replica keeps no history and
 * no report record of a task without a case, so such a task is not looked at.
 */
@Component
@Slf4j
class FinalStateSync {

    /**
     * A task of the snapshot.
     *
     * @param snapshotTime when the primary last changed the task, as the snapshot saw it
     * @param applied      APPLY has changed the task, so in a trial the local replica holds it already
     */
    record SnapshotTask(String taskId, LocalDateTime snapshotTime, boolean applied) {
    }

    /**
     * A task a replica does not show as the primary has it.
     *
     * @param onReplica          that replica has a row for the task
     * @param startsWithCreation the task's history there starts with its creation
     */
    record OutOfSync(String taskId, boolean onReplica, boolean startsWithCreation) {
    }

    /** The snapshot's tasks that have a case, in the order of their ids. */
    private static final String SNAPSHOT_TASKS = """
        select s.task_id, (s.data ->> 'last_updated_timestamp')::timestamp as snapshot_time,
               exists (select 1 from applied_task a where a.task_id = s.task_id) as applied
        from primary_task s
        where s.task_id > :after and s.data ->> 'case_id' is not null
        order by s.task_id
        limit :limit""";

    /**
     * The tasks, of those given, that have no report record or whose row is older than the primary's or
     * missing. A history starts with a creation as the replica's report function reads it.
     */
    private static final String OUT_OF_SYNC = """
        select snapshot.task_id, t.task_id is not null as on_replica,
               coalesce((select (h.update_action = 'Configure' and h.state = 'UNASSIGNED')
                             or (h.update_action = 'AutoAssign' and h.state = 'ASSIGNED')
                         from cft_task_db.task_history h
                         where h.task_id = snapshot.task_id
                         order by h.updated, h.update_id
                         limit 1), false) as starts_with_creation
        from unnest(cast(:taskIds as text[]), cast(:snapshotTimes as timestamp[])) as snapshot(task_id, last_updated)
        left join cft_task_db.tasks t on t.task_id = snapshot.task_id
        left join cft_task_db.reportable_task report on report.task_id = snapshot.task_id
        where report.task_id is null or coalesce(t.last_updated_timestamp < snapshot.last_updated, true)""";

    /**
     * What a plan is made of, for each task: the primary's row, the history row that records that row itself,
     * and a creation row made from it.
     */
    private static final String PLAN_ROWS = """
        select s.task_id, (s.data ->> 'last_updated_timestamp')::timestamp as snapshot_time, s.data as task_row,
               jsonb_build_array(jsonb_build_object('values', s.data || jsonb_build_object(
                 'updated', s.data -> 'last_updated_timestamp',
                 'updated_by', s.data -> 'last_updated_user',
                 'update_action', s.data -> 'last_updated_action'))) as snapshot_rows,
               jsonb_build_array(jsonb_build_object('values', s.data || jsonb_build_object(
                 'state', 'UNASSIGNED', 'assignee', null, 'termination_reason', null,
                 'termination_process', null, 'updated', s.data -> 'created', 'updated_by', null,
                 'update_action', 'Configure'))) as creation_rows
        from primary_task s
        where s.task_id = any(cast(:taskIds as text[]))
        order by s.task_id""";

    private static final HistoryRows NO_HISTORY = new HistoryRows("[]", 0);

    private final LoaderProperties properties;
    private final NamedParameterJdbcTemplate workJdbc;
    private final NamedParameterJdbcTemplate replicaJdbc;
    private final NamedParameterJdbcTemplate targetJdbc;
    private final LocalReplicaCopier localReplicaCopier;
    private final TaskRestorer taskRestorer;

    FinalStateSync(LoaderProperties properties,
                   @Qualifier("workJdbc") NamedParameterJdbcTemplate workJdbc,
                   @Qualifier("replicaJdbc") NamedParameterJdbcTemplate replicaJdbc,
                   @Qualifier("targetJdbc") NamedParameterJdbcTemplate targetJdbc,
                   LocalReplicaCopier localReplicaCopier,
                   TaskRestorer taskRestorer) {
        this.properties = properties;
        this.workJdbc = workJdbc;
        this.replicaJdbc = replicaJdbc;
        this.targetJdbc = targetJdbc;
        this.localReplicaCopier = localReplicaCopier;
        this.taskRestorer = taskRestorer;
    }

    /**
     * Goes through the snapshot and puts right every task the replica does not show as the primary has it.
     * Returns how those tasks ended. A run that history-loader.apply.max-tasks limits is a sample, so it skips
     * this.
     *
     * <p>A task APPLY has changed is looked up on the target, and every other task on the replica. Those are
     * two databases only in a trial, where the local replica holds nothing but the tasks APPLY has changed: the
     * others are given to it first as the replica holds them, as APPLY does with the tasks of the plan.
     */
    Map<ApplyOutcome, Integer> run() {
        LoaderProperties.Apply settings = properties.getApply();
        Map<ApplyOutcome, Integer> outcomes = new EnumMap<>(ApplyOutcome.class);
        if (settings.getMaxTasks() > 0) {
            log.info("Final states: not checked, because history-loader.apply.max-tasks limits this run");
            return outcomes;
        }
        log.info("Final states: looking for tasks of the snapshot the replica does not show as the primary has them");
        try (Workers workers = new Workers(settings.getWorkers(), "final-state")) {
            List<SnapshotTask> tasks = snapshotTasks("");
            while (!tasks.isEmpty()) {
                List<OutOfSync> changed = outOfSync(targetJdbc, tasks.stream().filter(SnapshotTask::applied));
                List<OutOfSync> untouched = outOfSync(replicaJdbc, tasks.stream().filter(task -> !task.applied()));
                if (!settings.isRealReplica() && !untouched.isEmpty()) {
                    localReplicaCopier.copy(untouched.stream().map(OutOfSync::taskId).toList());
                }
                workers.process(plans(Stream.concat(changed.stream(), untouched.stream()).toList()),
                                taskRestorer::apply)
                    .forEach(outcome -> outcomes.merge(outcome, 1, Integer::sum));
                tasks = snapshotTasks(tasks.getLast().taskId());
            }
        }
        log.info("Final states: {} tasks were out of sync. Outcomes: {}",
                 outcomes.values().stream().mapToInt(Integer::intValue).sum(), outcomes);
        return outcomes;
    }

    private List<SnapshotTask> snapshotTasks(String afterTaskId) {
        return workJdbc.query(SNAPSHOT_TASKS, Map.of("after", afterTaskId, "limit", ApplyRepository.PAGE_SIZE),
                              new DataClassRowMapper<>(SnapshotTask.class));
    }

    private static List<OutOfSync> outOfSync(NamedParameterJdbcTemplate database, Stream<SnapshotTask> wanted) {
        List<SnapshotTask> tasks = wanted.toList();
        if (tasks.isEmpty()) {
            return List.of();
        }
        return database.query(OUT_OF_SYNC, Map.of(
            "taskIds", tasks.stream().map(SnapshotTask::taskId).toArray(String[]::new),
            "snapshotTimes", tasks.stream().map(task -> task.snapshotTime().toString()).toArray(String[]::new)),
            new DataClassRowMapper<>(OutOfSync.class));
    }

    private List<PlannedTask> plans(List<OutOfSync> outOfSync) {
        if (outOfSync.isEmpty()) {
            return List.of();
        }
        Map<String, OutOfSync> byTaskId =
            outOfSync.stream().collect(Collectors.toMap(OutOfSync::taskId, Function.identity()));
        return workJdbc.query(PLAN_ROWS, Map.of("taskIds", byTaskId.keySet().toArray(String[]::new)), (row, index) -> {
            OutOfSync task = byTaskId.get(row.getString("task_id"));
            return new PlannedTask(
                task.taskId(), task.onReplica(), row.getObject("snapshot_time", LocalDateTime.class),
                row.getString("task_row"),
                task.startsWithCreation() ? NO_HISTORY : new HistoryRows(row.getString("creation_rows"), 1),
                new HistoryRows(row.getString("snapshot_rows"), 1));
        });
    }
}
