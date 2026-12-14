package uk.gov.hmcts.reform.wataskhistoryloader.check;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class ReplicaTaskTest {

    private static final LocalDateTime CLAIMED = LocalDateTime.parse("2026-11-05T08:30:00");
    private static final LocalDateTime COMPLETED = LocalDateTime.parse("2026-11-05T10:00:00");
    private static final PrimaryTask PRIMARY = new PrimaryTask("task", "COMPLETED", COMPLETED);

    @Test
    void isInSyncWhenTheReportRecordShowsThePrimarysState() {
        assertThat(new ReplicaTask("task", "COMPLETED", COMPLETED).isInSyncWith(PRIMARY)).isTrue();
    }

    @Test
    void isNotInSyncWhenTheReportRecordShowsAnotherState() {
        assertThat(new ReplicaTask("task", "ASSIGNED", CLAIMED).isInSyncWith(PRIMARY)).isFalse();
    }

    @Test
    void isNotInSyncWhenTheReportRecordShowsAnotherStateAndDoesNotSayWhenItWasBuilt() {
        assertThat(new ReplicaTask("task", "ASSIGNED", null).isInSyncWith(PRIMARY)).isFalse();
    }

    @Test
    void isNotInSyncWhenTheReplicaHasNoReportRecordOfTheTask() {
        assertThat(new ReplicaTask("task", null, null).isInSyncWith(PRIMARY)).isFalse();
    }

    @Test
    void isInSyncWhenTheReplicaHasAChangeThePrimaryMadeAfterItWasRead() {
        ReplicaTask terminatedSince = new ReplicaTask("task", "TERMINATED", COMPLETED.plusSeconds(5));

        assertThat(terminatedSince.isInSyncWith(PRIMARY)).isTrue();
    }
}
