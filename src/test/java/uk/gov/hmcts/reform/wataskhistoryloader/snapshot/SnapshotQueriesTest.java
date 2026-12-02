package uk.gov.hmcts.reform.wataskhistoryloader.snapshot;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class SnapshotQueriesTest {

    private static final LocalDateTime GAP_START = LocalDateTime.of(2026, 11, 3, 14, 8, 0, 123_456_000);
    private static final LocalDateTime GAP_END = LocalDateTime.of(2026, 11, 4, 9, 0);
    private static final LocalDateTime AS_OF = LocalDateTime.of(2026, 11, 5, 12, 0);

    @Test
    void restoreTakesTheWholeRowOfEveryTaskChangedSinceTheGapStartedAndCreatedBeforeItEnded() {
        assertThat(SnapshotQueries.tasksAffectedByTheGap(GAP_START, GAP_END)).isEqualTo("""
            select t.task_id, to_jsonb(t)
            from cft_task_db.tasks t
            where t.last_updated_timestamp >= '2026-11-03 14:08:00.123456'::timestamp \
            and t.created < '2026-11-04 09:00:00.000000'::timestamp""");
    }

    @Test
    void backtestLooksOnlyAtHistoryBeforeAsOfOfTasksWithARowInThePeriod() {
        assertThat(SnapshotQueries.tasksAsHistoryLeftThem(GAP_START, GAP_END, AS_OF))
            .contains("from cft_task_db.task_history h")
            .contains("where h.updated < '2026-11-05 12:00:00.000000'::timestamp")
            .contains("w.updated >= '2026-11-03 14:08:00.123456'::timestamp"
                          + " and w.updated < '2026-11-05 12:00:00.000000'::timestamp")
            .contains("order by h.task_id, h.updated desc, h.update_id desc");
    }

    @Test
    void backtestLeavesOutTasksCreatedAfterTheGapEndedAsARestoreDoes() {
        assertThat(SnapshotQueries.tasksAsHistoryLeftThem(GAP_START, GAP_END, AS_OF))
            .contains("and h.created < '2026-11-04 09:00:00.000000'::timestamp");
    }
}
