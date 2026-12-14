package uk.gov.hmcts.reform.wataskhistoryloader.support;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.LocalDateTime;

/**
 * Writes task changes the way Task Management and replication would: {@link #replicated} reaches both
 * databases (the replica's triggers then write history and report records), {@link #lost} reaches only the
 * primary, as during the gap.
 */
public final class TaskChanges {

    public static final String SYSTEM_USER = "system-user";

    private static final String INSERT = """
        insert into cft_task_db.tasks
          (task_id, task_name, task_type, due_date_time, state, assignee, auto_assigned, jurisdiction, location,
           case_id, created, priority_date, termination_reason, termination_process,
           last_updated_timestamp, last_updated_user, last_updated_action)
        values (?, 'Review application', 'review', ?, ?, ?, ?, 'IA', '765324', '1700000000000001',
                ?, ?, ?, ?, ?, ?, ?)""";

    private static final String UPDATE = """
        update cft_task_db.tasks
        set state = ?, assignee = ?, termination_reason = ?, termination_process = ?,
            last_updated_timestamp = ?, last_updated_user = ?, last_updated_action = ?
        where task_id = ?""";

    private TaskChanges() {
    }

    /**
     * One change to a task: the state it leaves the task in, and the action, user and time recorded for it.
     */
    public record Change(String taskId, LocalDateTime created, boolean autoAssigned, String state, String assignee,
                         String action, String user, LocalDateTime at, String terminationReason,
                         String terminationProcess) {

        public static Change of(String taskId, LocalDateTime created, String state, String assignee,
                                String action, String user, LocalDateTime at) {
            return new Change(taskId, created, false, state, assignee, action, user, at, null, null);
        }

        public Change terminated(String reason, String process) {
            return new Change(taskId, created, autoAssigned, state, assignee, action, user, at, reason, process);
        }

        public Change withProcess(String process) {
            return new Change(taskId, created, autoAssigned, state, assignee, action, user, at, terminationReason,
                              process);
        }

        public Change assignedAutomatically() {
            return new Change(taskId, created, true, state, assignee, action, user, at, terminationReason,
                              terminationProcess);
        }
    }

    public static void replicated(Change change) {
        write(ReplicaDatabase.primaryJdbc(), change);
        write(ReplicaDatabase.replicaJdbc(), change);
    }

    public static void lost(Change change) {
        write(ReplicaDatabase.primaryJdbc(), change);
    }

    /**
     * Reaches only the local replica, as a change a trial APPLY made there. Its triggers write history and
     * report records as the replica's do.
     */
    public static void appliedInTrial(Change change) {
        write(ReplicaDatabase.localReplicaJdbc(), change);
    }

    private static void write(JdbcTemplate jdbc, Change change) {
        Integer existing = jdbc.queryForObject(
            "select count(*) from cft_task_db.tasks where task_id = ?", Integer.class, change.taskId());
        if (existing != null && existing > 0) {
            jdbc.update(UPDATE, change.state(), change.assignee(), change.terminationReason(),
                        change.terminationProcess(), Timestamp.valueOf(change.at()), change.user(), change.action(),
                        change.taskId());
        } else {
            jdbc.update(INSERT, change.taskId(), Timestamp.valueOf(change.created().plusDays(7)), change.state(),
                        change.assignee(), change.autoAssigned(), Timestamp.valueOf(change.created()),
                        Timestamp.valueOf(change.created().plusDays(7)), change.terminationReason(),
                        change.terminationProcess(), Timestamp.valueOf(change.at()), change.user(), change.action());
        }
    }
}
