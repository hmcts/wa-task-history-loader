package uk.gov.hmcts.reform.wataskhistoryloader.check;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import uk.gov.hmcts.reform.wataskhistoryloader.check.AppInsightsEvidence.ReplicationLog;
import uk.gov.hmcts.reform.wataskhistoryloader.check.AppInsightsEvidence.TaskRequest;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.AppInsightsClient;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.AppInsightsProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.QueryResponse;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.Table;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.Table.Column;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AppInsightsEvidenceTest {

    private static final LocalDateTime FROM = LocalDateTime.parse("2026-11-05T08:00:00");
    private static final LocalDateTime TO = LocalDateTime.parse("2026-11-05T10:01:00.123456789");
    private static final String TASK = "7c1f9a52-b1e4-11f1-8d3c-0242ac120002";
    private static final String OTHER_TASK = "8d2e0b63-b1e4-11f1-8d3c-0242ac120002";

    @Mock
    private AppInsightsClient client;

    private final AppInsightsProperties properties = new AppInsightsProperties();
    private AppInsightsEvidence evidence;

    @BeforeEach
    void setUp() {
        properties.setAppId("app");
        evidence = new AppInsightsEvidence(client, properties);
    }

    @Test
    void isConfiguredOnlyWhenAnAppInsightsResourceIsNamed() {
        assertThat(evidence.isConfigured()).isTrue();

        properties.setAppId(" ");

        assertThat(evidence.isConfigured()).isFalse();
    }

    @Test
    void asksForTheRequestsThatChangeTheTasksInThePeriod() {
        when(client.query(anyString())).thenReturn(result(List.of(), List.of()));

        evidence.taskRequests(List.of(TASK, OTHER_TASK), FROM, TO);

        assertThat(askedFor())
            .contains("let t0 = datetime(2026-11-05T08:00:00Z);")
            .contains("let t1 = datetime(2026-11-05T10:01:00.123456Z);")
            .contains("\nrequests\n")
            .contains("| where timestamp >= t0 and timestamp < t1")
            .contains("| where cloud_RoleName == \"WA Task Management\"")
            .contains("| where url has_any (\"" + TASK + "\", \"" + OTHER_TASK + "\")")
            .contains("| where name !startswith \"GET\"")
            .contains("| order by task_id asc, timestamp asc");
    }

    @Test
    void readsTheRequestsByColumnName() {
        when(client.query(anyString())).thenReturn(result(
            List.of("resultCode", "timestamp", "name", "task_id"),
            List.of(List.of("204", "2026-11-05T09:59:58.1234567Z", "POST /task/{task-id}/complete", TASK),
                    List.of("403", "2026-11-05T10:00:00Z", "POST /task/{task-id}/cancel", TASK))));

        assertThat(evidence.taskRequests(List.of(TASK), FROM, TO)).containsExactly(
            new TaskRequest(TASK, LocalDateTime.parse("2026-11-05T09:59:58.123"), "POST /task/{task-id}/complete",
                            "204"),
            new TaskRequest(TASK, LocalDateTime.parse("2026-11-05T10:00:00"), "POST /task/{task-id}/cancel", "403"));
    }

    @Test
    void asksHowOftenReplicationWasCheckedAndWhichFaultsWereLoggedInThePeriod() {
        when(client.query(anyString())).thenReturn(result(List.of(), List.of()));
        properties.setRoleName("WA \"Task\" Management");

        evidence.replicationLog(FROM, TO);

        assertThat(askedFor())
            .contains("let t0 = datetime(2026-11-05T08:00:00Z);")
            .contains("let t1 = datetime(2026-11-05T10:01:00.123456Z);")
            .contains("\ntraces\n")
            .contains("| where cloud_RoleName == \"WA \\\"Task\\\" Management\"")
            .contains("has_any (\"TASK_REPLICATION_ERROR\", \"replication\", \"publication\", \"subscription\")")
            .contains("| where message !has \"check executed\"")
            // The requests for a check become one line for the whole period, the faults stay one a day.
            .contains("message startswith \"Task operation request received\", \"Replication check asked for\",")
            .contains("by on_day = iff(logged == \"Replication check asked for\", t0, bin(timestamp, 1d)), logged");
    }

    @Test
    void readsTheReplicationLogWithHowOftenAndWhenEachLineWasLogged() {
        when(client.query(anyString())).thenReturn(result(
            List.of("on_day", "logged", "times", "first_time", "last_time"),
            List.of(List.of("2026-11-05T00:00:00Z", "TASK_REPLICATION_ERROR: Task replication not found", 240,
                            "2026-11-05T09:00:20.5Z", "2026-11-05T23:59:40Z"),
                    List.of("2026-11-06T00:00:00Z", "Created logical replication slot main_slot_v1", 1L,
                            "2026-11-06T07:15:00Z", "2026-11-06T07:15:00Z"))));

        List<ReplicationLog> log = evidence.replicationLog(FROM, TO);

        assertThat(log).containsExactly(
            new ReplicationLog(LocalDateTime.parse("2026-11-05T09:00:20.5"), LocalDateTime.parse("2026-11-05T23:59:40"),
                               240, "TASK_REPLICATION_ERROR: Task replication not found"),
            new ReplicationLog(LocalDateTime.parse("2026-11-06T07:15:00"), LocalDateTime.parse("2026-11-06T07:15:00"),
                               1, "Created logical replication slot main_slot_v1"));
        assertThat(log.getLast()).hasToString(
            "2026-11-06T07:15 to 2026-11-06T07:15: 1 x Created logical replication slot main_slot_v1");
    }

    private String askedFor() {
        ArgumentCaptor<String> kql = ArgumentCaptor.forClass(String.class);
        verify(client).query(kql.capture());
        return kql.getValue();
    }

    private static QueryResponse result(List<String> columns, List<List<Object>> rows) {
        List<Column> named = columns.stream().map(name -> new Column(name, "string")).toList();
        return new QueryResponse(List.of(new Table("PrimaryResult", named, rows)), null);
    }
}
