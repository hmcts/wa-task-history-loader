package uk.gov.hmcts.reform.wataskhistoryloader.check;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CauseTest {

    private static final LocalDateTime GAP_START = LocalDateTime.parse("2026-11-05T09:00:00");
    private static final LocalDateTime GAP_END = LocalDateTime.parse("2026-11-05T12:00:00");
    private static final Gap GAP = new Gap(GAP_START, GAP_END);

    private static final LocalDateTime CREATED = GAP_START.minusHours(2);
    private static final LocalDateTime BEFORE_GAP = GAP_START.minusHours(1);
    private static final LocalDateTime IN_GAP = GAP_START.plusHours(1);
    private static final LocalDateTime AFTER_GAP = GAP_END.plusHours(1);
    /** The newest change the replica has of any task: replication has long moved on past the gap. */
    private static final LocalDateTime REPLICA_REACHED = GAP_END.plusHours(2);
    private static final LocalDateTime NOT_REACHED = REPLICA_REACHED.plusSeconds(1);

    @Test
    void inSyncWhenEveryReplicaTableShowsThePrimaryState() {
        PrimaryTask primary = primary("COMPLETED", CREATED, IN_GAP);

        assertThat(cause(primary, replica("COMPLETED", IN_GAP, "COMPLETED", IN_GAP, "COMPLETED")))
            .isEqualTo(Cause.IN_SYNC);
    }

    @Test
    void lostInGapWhenTheReplicaRowIsOlderAndThePrimaryLastChangedTheTaskInTheGap() {
        PrimaryTask primary = primary("COMPLETED", CREATED, IN_GAP);

        assertThat(cause(primary, replica("ASSIGNED", BEFORE_GAP, "ASSIGNED", BEFORE_GAP, "ASSIGNED")))
            .isEqualTo(Cause.LOST_IN_GAP);
    }

    @Test
    void lostInGapWhenTheReplicaLacksATaskCreatedInTheGapEvenIfItChangedAgainLater() {
        PrimaryTask primary = primary("CANCELLED", IN_GAP, AFTER_GAP);

        assertThat(cause(primary, nothingOnTheReplica())).isEqualTo(Cause.LOST_IN_GAP);
    }

    @Test
    void lostOutsideGapWhenTheReplicaRowIsOlderAndThePrimaryLastChangedTheTaskOutsideTheGap() {
        ReplicaTask replica = replica("ASSIGNED", CREATED, "ASSIGNED", CREATED, "ASSIGNED");

        assertThat(cause(primary("COMPLETED", CREATED, AFTER_GAP), replica)).isEqualTo(Cause.LOST_OUTSIDE_GAP);
        assertThat(cause(primary("COMPLETED", CREATED, BEFORE_GAP), replica)).isEqualTo(Cause.LOST_OUTSIDE_GAP);
        assertThat(cause(primary("COMPLETED", CREATED, REPLICA_REACHED), replica)).isEqualTo(Cause.LOST_OUTSIDE_GAP);
    }

    @Test
    void lostOutsideGapWhenTheReplicaLacksATaskCreatedOutsideTheGap() {
        assertThat(cause(primary("COMPLETED", BEFORE_GAP, IN_GAP), nothingOnTheReplica()))
            .isEqualTo(Cause.LOST_OUTSIDE_GAP);
    }

    @Test
    void replicaBehindWhenThePrimaryChangedTheTaskAfterTheNewestChangeTheReplicaHas() {
        ReplicaTask replica = replica("ASSIGNED", CREATED, "ASSIGNED", CREATED, "ASSIGNED");

        assertThat(cause(primary("COMPLETED", CREATED, NOT_REACHED), replica)).isEqualTo(Cause.REPLICA_BEHIND);
        assertThat(cause(primary("UNASSIGNED", NOT_REACHED, NOT_REACHED), nothingOnTheReplica()))
            .isEqualTo(Cause.REPLICA_BEHIND);
    }

    @Test
    void replicaBehindEvenInTheGapWhenReplicationHasNotComePastIt() {
        PrimaryTask primary = primary("COMPLETED", CREATED, IN_GAP);
        ReplicaTask replica = replica("ASSIGNED", BEFORE_GAP, "ASSIGNED", BEFORE_GAP, "ASSIGNED");

        assertThat(Cause.of(primary, replica, GAP, BEFORE_GAP)).isEqualTo(Cause.REPLICA_BEHIND);
    }

    @Test
    void theCreationStandsInForATaskThePrimaryHasNoLastChangeOf() {
        ReplicaTask replica = replica("ASSIGNED", null, "ASSIGNED", CREATED, "ASSIGNED");

        assertThat(cause(primary("COMPLETED", IN_GAP, null), replica)).isEqualTo(Cause.LOST_IN_GAP);
        assertThat(cause(primary("COMPLETED", CREATED, null), replica)).isEqualTo(Cause.LOST_OUTSIDE_GAP);
    }

    @Test
    void theGapStartsWithItsFirstMomentAndEndsBeforeItsLast() {
        ReplicaTask replica = replica("ASSIGNED", CREATED, "ASSIGNED", CREATED, "ASSIGNED");

        assertThat(cause(primary("COMPLETED", CREATED, GAP_START), replica)).isEqualTo(Cause.LOST_IN_GAP);
        assertThat(cause(primary("COMPLETED", CREATED, GAP_END), replica)).isEqualTo(Cause.LOST_OUTSIDE_GAP);
    }

    @Test
    void historyRowMissingWhenTheTaskRowIsUpToDateAndHistoryStopsBeforeItsLastChange() {
        PrimaryTask primary = primary("COMPLETED", CREATED, AFTER_GAP);

        assertThat(cause(primary, replica("COMPLETED", AFTER_GAP, "ASSIGNED", BEFORE_GAP, "ASSIGNED")))
            .isEqualTo(Cause.HISTORY_ROW_MISSING);
        assertThat(cause(primary, replica("COMPLETED", AFTER_GAP, null, null, null)))
            .isEqualTo(Cause.HISTORY_ROW_MISSING);
    }

    @Test
    void historyOutOfOrderWhenHistoryHasARowStampedAfterTheLastChangeOfTheTaskRow() {
        PrimaryTask primary = primary("COMPLETED", CREATED, IN_GAP);

        assertThat(cause(primary, replica("COMPLETED", IN_GAP, "ASSIGNED", AFTER_GAP, "ASSIGNED")))
            .isEqualTo(Cause.HISTORY_OUT_OF_ORDER);
    }

    @Test
    void noReportRecordWhenHistoryEndsInThePrimaryStateAndTheTaskIsNotReportedOn() {
        PrimaryTask primary = primary("COMPLETED", CREATED, IN_GAP);

        assertThat(cause(primary, replica("COMPLETED", IN_GAP, "COMPLETED", IN_GAP, null)))
            .isEqualTo(Cause.NO_REPORT_RECORD);
    }

    @Test
    void reportRecordStaleWhenHistoryEndsInThePrimaryStateAndTheReportRecordDoesNot() {
        PrimaryTask primary = primary("COMPLETED", CREATED, IN_GAP);

        assertThat(cause(primary, replica("COMPLETED", IN_GAP, "COMPLETED", IN_GAP, "ASSIGNED")))
            .isEqualTo(Cause.REPORT_RECORD_STALE);
    }

    @Test
    void gapNeedsAStartAndALaterEnd() {
        assertThatThrownBy(() -> new Gap(null, GAP_END)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new Gap(GAP_START, null)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new Gap(GAP_END, GAP_START))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("history-loader.gap-start");
    }

    private static Cause cause(PrimaryTask primary, ReplicaTask replica) {
        return Cause.of(primary, replica, GAP, REPLICA_REACHED);
    }

    private static PrimaryTask primary(String state, LocalDateTime created, LocalDateTime lastChanged) {
        return new PrimaryTask("task", "1700000000000001", state, null, created, "Complete", lastChanged);
    }

    private static ReplicaTask replica(String taskState, LocalDateTime taskUpdated,
                                       String historyState, LocalDateTime historyUpdated, String reportState) {
        return new ReplicaTask("task", taskState, taskUpdated, historyState, historyUpdated, null, reportState,
                               reportState == null ? null : historyUpdated);
    }

    private static ReplicaTask nothingOnTheReplica() {
        return replica(null, null, null, null, null);
    }
}
