package uk.gov.hmcts.reform.wataskhistoryloader.check;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.AppInsightsClient;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.AppInsightsProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.Table;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * What App Insights can say about tasks that are not in sync. Task Management is asked two things there: which
 * requests it handled for those tasks, the changes the replica should have received, and what it logged about
 * replication itself while those changes were made.
 *
 * <p>App Insights keeps a sample of what Task Management sends it, so a request that is not found here can
 * still have happened.
 */
@Component
@RequiredArgsConstructor
class AppInsightsEvidence {

    /** Every request that names one of the tasks and is not a read, whatever Task Management answered. */
    private static final String TASK_REQUESTS = """
        let t0 = datetime(%1$s);
        let t1 = datetime(%2$s);
        requests
        | where timestamp >= t0 and timestamp < t1
        | where cloud_RoleName == "%3$s"
        | where url has_any (%4$s)
        | where name !startswith "GET"
        | extend task_id = extract(@"/task/([0-9a-f-]{36})", 1, url)
        | project timestamp, task_id, name, resultCode
        | order by task_id asc, timestamp asc
        """;

    /**
     * Task Management watches replication itself. When a job asks it to, it takes the five tasks changed last
     * on the primary and warns with TASK_REPLICATION_ERROR for each whose change is not in the replica's
     * history 20 seconds later: it speaks of that moment, never of a task that fell behind earlier. And every
     * 30 seconds it logs what is missing of the replication slot, the publication and the subscription, and
     * what it made in their place. Faults are counted by day, since a fault repeats them for as long as it
     * lasts. The requests for a check say nothing of what it found, so they are counted in one line for the
     * whole period: how often it looked says what it means that it logged no fault.
     */
    private static final String REPLICATION_LOG = """
        let t0 = datetime(%1$s);
        let t1 = datetime(%2$s);
        traces
        | where timestamp >= t0 and timestamp < t1
        | where cloud_RoleName == "%3$s"
        | where message has_any ("TASK_REPLICATION_ERROR", "replication", "publication", "subscription")
        | where message !has "check executed"
        | extend logged = case(message has "TASK_REPLICATION_ERROR",
                               "TASK_REPLICATION_ERROR: Task replication not found",
                               message startswith "Task operation request received", "%4$s",
                               message)
        | summarize times = sum(itemCount), first_time = min(timestamp), last_time = max(timestamp)
                    by on_day = iff(logged == "%4$s", t0, bin(timestamp, 1d)), logged
        | order by on_day asc, first_time asc
        """;

    private static final String CHECK_ASKED_FOR = "Replication check asked for";

    private final AppInsightsClient client;
    private final AppInsightsProperties properties;

    /**
     * A request Task Management handled for a task.
     */
    record TaskRequest(String taskId, LocalDateTime time, String name, String resultCode) {

        @Override
        public String toString() {
            return "task %s: %s %s, answered HTTP %s".formatted(taskId, time, name, resultCode);
        }
    }

    /**
     * One thing Task Management logged about replication, with how often and when it logged it in one day.
     */
    record ReplicationLog(LocalDateTime first, LocalDateTime last, long times, String logged) {

        @Override
        public String toString() {
            return "%s to %s: %d x %s".formatted(first, last, times, logged);
        }
    }

    /**
     * Whether an App Insights resource is named. Without one there is nothing to ask.
     */
    boolean isConfigured() {
        return StringUtils.hasText(properties.getAppId());
    }

    /**
     * The requests of the half-open period [from, to) that change one of the given tasks, task by task, oldest
     * first.
     */
    List<TaskRequest> taskRequests(Collection<String> taskIds, LocalDateTime from, LocalDateTime to) {
        String ids = taskIds.stream().map(AppInsightsEvidence::quoted).collect(Collectors.joining(", "));
        return rows(TASK_REQUESTS.formatted(literal(from), literal(to), escaped(properties.getRoleName()), ids))
            .stream()
            .map(row -> new TaskRequest(row.text("task_id"), row.time("timestamp"), row.text("name"),
                                        row.text("resultCode")))
            .toList();
    }

    /**
     * How often Task Management was asked to check replication in the half-open period [from, to), and the
     * replication faults it logged in it, oldest first.
     */
    List<ReplicationLog> replicationLog(LocalDateTime from, LocalDateTime to) {
        return rows(REPLICATION_LOG.formatted(literal(from), literal(to), escaped(properties.getRoleName()),
                                              CHECK_ASKED_FOR))
            .stream()
            .map(row -> new ReplicationLog(row.time("first_time"), row.time("last_time"),
                                           ((Number) row.value("times")).longValue(), row.text("logged")))
            .toList();
    }

    private List<Row> rows(String kql) {
        Table table = client.query(kql).primaryTable();
        Map<String, Integer> columns = new HashMap<>();
        for (int i = 0; i < table.columns().size(); i++) {
            columns.put(table.columns().get(i).name(), i);
        }
        return table.rows().stream().map(values -> new Row(columns, values)).toList();
    }

    /** A result row, read through the column names: the query decides their order. */
    private record Row(Map<String, Integer> columns, List<Object> values) {

        Object value(String column) {
            return values.get(columns.get(column));
        }

        String text(String column) {
            Object value = value(column);
            return value == null ? null : value.toString();
        }

        /** App Insights times are UTC, like every time in this tool. Milliseconds are enough to read. */
        LocalDateTime time(String column) {
            return LocalDateTime.ofInstant(Instant.parse(text(column)), ZoneOffset.UTC)
                .truncatedTo(ChronoUnit.MILLIS);
        }
    }

    private static String literal(LocalDateTime utc) {
        return DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(utc.truncatedTo(ChronoUnit.MICROS)) + "Z";
    }

    private static String quoted(String text) {
        return '"' + escaped(text) + '"';
    }

    private static String escaped(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
