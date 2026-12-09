package uk.gov.hmcts.reform.wataskhistoryloader.check;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DeliveryTimelineTest {

    private static final LocalDateTime GAP_START = LocalDateTime.parse("2026-11-05T09:00:00");
    private static final Gap GAP = new Gap(GAP_START, GAP_START.plusHours(1));
    private static final LocalDateTime REPLICA_REACHED = LocalDateTime.parse("2026-11-09T00:00:00");

    @Test
    void tellsTheLastChangesAsRunsThatArrivedAndRunsThatDidNot() {
        List<String> runs = DeliveryTimeline.of(List.of(
            behind("frozen-1", at("06T08:00"), 11, at("07T09:00")),
            behind("frozen-2", at("06T10:00"), 12, at("07T09:30")),
            inSync("delivered-between", at("07T09:15"), 20),
            inSync("delivered-after", at("07T10:00"), 21)));

        assertThat(runs).containsExactly(
            "arrived: changes 2, made from 2026-11-06T08:00 to 2026-11-06T10:00, history rows 11 to 12",
            "MISSING: changes 1, made from 2026-11-07T09:00 to 2026-11-07T09:00",
            "arrived: changes 1, made from 2026-11-07T09:15 to 2026-11-07T09:15, history rows 20 to 20",
            "MISSING: changes 1, made from 2026-11-07T09:30 to 2026-11-07T09:30");
    }

    @Test
    void runsFromTheOldestChangeTheReplicaHasOfATaskThatIsBehindToTheNewestThatIsMissing() {
        List<String> runs = DeliveryTimeline.of(List.of(
            inSync("long-before", at("01T08:00"), 1),
            behind("frozen", at("06T08:00"), 11, at("07T09:00")),
            inSync("long-after", at("08T08:00"), 30)));

        assertThat(runs).containsExactly(
            "arrived: changes 1, made from 2026-11-06T08:00 to 2026-11-06T08:00, history rows 11 to 11",
            "MISSING: changes 1, made from 2026-11-07T09:00 to 2026-11-07T09:00");
    }

    @Test
    void countsTheRowsTheReplicaWroteAfterTheRowsOfALaterRun() {
        List<String> runs = DeliveryTimeline.of(List.of(
            behind("written-late", at("06T08:00"), 900, at("07T09:00")),
            behind("written-in-time", at("06T09:00"), 12, at("07T09:30")),
            inSync("delivered-between", at("07T09:15"), 20)));

        assertThat(runs).containsExactly(
            "arrived: changes 2, made from 2026-11-06T08:00 to 2026-11-06T09:00, history rows 12 to 900,"
                + " 1 of them written after changes of a later run",
            "MISSING: changes 1, made from 2026-11-07T09:00 to 2026-11-07T09:00",
            "arrived: changes 1, made from 2026-11-07T09:15 to 2026-11-07T09:15, history rows 20 to 20",
            "MISSING: changes 1, made from 2026-11-07T09:30 to 2026-11-07T09:30");
    }

    @Test
    void aTaskTheReplicaDoesNotHaveIsMissingFromItsCreation() {
        PrimaryTask primary = new PrimaryTask("no-row", "1700000000000001", "COMPLETED", null, at("07T09:00"),
                                              "Complete", at("07T11:00"));
        ReplicaTask replica = new ReplicaTask("no-row", null, null, null, null, null, null, null);

        assertThat(DeliveryTimeline.of(List.of(CheckedTask.of(primary, replica, GAP, REPLICA_REACHED))))
            .containsExactly("MISSING: changes 1, made from 2026-11-07T09:00 to 2026-11-07T09:00");
    }

    @Test
    void saysNothingWhenNoTaskRowIsBehind() {
        PrimaryTask primary = new PrimaryTask("report-stale", "1700000000000001", "COMPLETED", null, at("06T08:00"),
                                              "Complete", at("07T09:00"));
        ReplicaTask replica = new ReplicaTask("report-stale", "COMPLETED", at("07T09:00"), "COMPLETED",
                                              at("07T09:00"), 5L, "ASSIGNED", at("06T08:00"));

        assertThat(DeliveryTimeline.of(List.of(
            inSync("in-sync", at("07T09:15"), 20),
            CheckedTask.of(primary, replica, GAP, REPLICA_REACHED)))).isEmpty();
    }

    /** The replica has the task as it was assigned, and not its completion. */
    private static CheckedTask behind(String taskId, LocalDateTime replicaHas, long historyRow,
                                      LocalDateTime completed) {
        PrimaryTask primary = new PrimaryTask(taskId, "1700000000000001", "COMPLETED", null, replicaHas.minusHours(1),
                                              "Complete", completed);
        ReplicaTask replica = new ReplicaTask(taskId, "ASSIGNED", replicaHas, "ASSIGNED", replicaHas, historyRow,
                                              "ASSIGNED", replicaHas);
        return CheckedTask.of(primary, replica, GAP, REPLICA_REACHED);
    }

    private static CheckedTask inSync(String taskId, LocalDateTime lastChanged, long historyRow) {
        PrimaryTask primary = new PrimaryTask(taskId, "1700000000000001", "COMPLETED", null,
                                              lastChanged.minusHours(1), "Complete", lastChanged);
        ReplicaTask replica = new ReplicaTask(taskId, "COMPLETED", lastChanged, "COMPLETED", lastChanged, historyRow,
                                              "COMPLETED", lastChanged);
        return CheckedTask.of(primary, replica, GAP, REPLICA_REACHED);
    }

    private static LocalDateTime at(String dayAndTime) {
        return LocalDateTime.parse("2026-11-" + dayAndTime + ":00");
    }
}
