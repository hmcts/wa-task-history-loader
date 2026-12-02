package uk.gov.hmcts.reform.wataskhistoryloader.snapshot;

import java.time.LocalDateTime;

import static uk.gov.hmcts.reform.wataskhistoryloader.schema.WorkTableCopier.literal;

/**
 * The queries that fill the primary_task work table: a task id and the task's whole row as JSON. Taking the
 * row as JSON means the primary and the replica need not be on the same version of the tasks table.
 */
final class SnapshotQueries {

    private SnapshotQueries() {
    }

    /**
     * For a restore, run on the primary. A task is wanted when it changed during or after the gap start and
     * existed before the gap ended: one last changed before the gap lost nothing, and one created after it
     * was replicated normally.
     */
    static String tasksAffectedByTheGap(LocalDateTime gapStart, LocalDateTime gapEnd) {
        return """
            select t.task_id, to_jsonb(t)
            from cft_task_db.tasks t
            where t.last_updated_timestamp >= %s and t.created < %s"""
            .formatted(literal(gapStart), literal(gapEnd));
    }

    /**
     * For a back-test, run on the replica. Each task with a history row inside the period is given the row
     * the primary would have had at {@code asOf}: its last history row before then, with the three columns
     * history names differently put back under their tasks names.
     *
     * <p>As in a restore, a task created after the gap ended is left out. The replica received it normally,
     * so nothing of it is rebuilt, and its rows must not be scored as rows the rebuild missed.
     */
    static String tasksAsHistoryLeftThem(LocalDateTime gapStart, LocalDateTime gapEnd, LocalDateTime asOf) {
        return """
            select distinct on (h.task_id) h.task_id,
                   (to_jsonb(h) - '{update_id,updated,updated_by,update_action}'::text[])
                     || jsonb_build_object('last_updated_timestamp', h.updated,
                                           'last_updated_user', h.updated_by,
                                           'last_updated_action', h.update_action)
            from cft_task_db.task_history h
            where h.updated < %3$s
              and h.created < %2$s
              and exists (select 1 from cft_task_db.task_history w
                          where w.task_id = h.task_id and w.updated >= %1$s and w.updated < %3$s)
            order by h.task_id, h.updated desc, h.update_id desc"""
            .formatted(literal(gapStart), literal(gapEnd), literal(asOf));
    }
}
