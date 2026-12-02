package uk.gov.hmcts.reform.wataskhistoryloader.telemetry;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;

/**
 * The Kusto queries for one half-open window [from, to), UTC.
 *
 * <p>{@code kind} is a Kusto keyword (as in {@code join kind=}), so the output column of that name is always
 * written {@code ['kind']}; a bare {@code kind} there fails to parse.
 *
 * <p>A user id is taken from the log line as it stands, up to the comma or bracket that ends it. IDAM ids
 * are not all UUIDs (some accounts have a plain number), and Task Management writes the same text into the
 * history row, so the id's shape is not checked here.
 */
public final class TelemetryQueries {

    private static final String REQUESTS = """
        let t0 = datetime(%1$s);
        let t1 = datetime(%2$s);
        let pat = @"/task/([0-9a-f-]{36})/(claim|unclaim|assign|complete|cancel|notes|initiation)";
        let actors = traces
        | where timestamp >= t0 - 5m and timestamp < t1 + 5m
        | where cloud_RoleName == "%3$s" and message startswith "Task Action:"
        | extend verb = tolower(extract(@"Task Action: (\\w+) task request", 1, message)),
                 task_id = extract(@"task-id ([0-9a-f-]{36})", 1, message),
                 actor = extract(@"user ([^,\\s]+)", 1, message),
                 assignee = extract(@"assignee Optional\\[([^\\]]+)\\]", 1, message)
        | extend actor = iff(actor == "null", "", actor)
        | where isnotempty(verb) and isnotempty(task_id)
        | summarize actor = take_any(actor), assignee = take_any(assignee) by operation_Id, task_id, verb;
        requests
        | where timestamp >= t0 and timestamp < t1
        | where cloud_RoleName == "%3$s" and success == true
        | extend task_id = extract(pat, 1, url), verb = extract(pat, 2, url)
        | where isnotempty(verb)
        | join kind=leftouter actors on operation_Id, task_id, verb
        | project timestamp, ['kind'] = verb, task_id, actor, assignee, operation_Id, itemId, itemCount
        | order by timestamp asc
        """;

    private static final String TRACES = """
        let t0 = datetime(%1$s);
        let t1 = datetime(%2$s);
        traces
        | where timestamp >= t0 and timestamp < t1
        | where cloud_RoleName == "%3$s"
        | where message startswith "Mark task-id" or message startswith "Re-configure task-id"
        | extend ['kind'] = iff(message startswith "Mark task-id", "mark", "reconfigure"),
                 task_id = extract(@"task-id ([0-9a-f-]{36})", 1, message)
        | where isnotempty(task_id)
        | project timestamp, ['kind'], task_id, operation_Id, itemId, itemCount
        | order by timestamp asc
        """;

    private TelemetryQueries() {
    }

    public static String forStream(TelemetryStream stream, LocalDateTime from, LocalDateTime to, String roleName) {
        return switch (stream) {
            case REQUESTS -> requests(from, to, roleName);
            case TRACES -> traces(from, to, roleName);
        };
    }

    public static String requests(LocalDateTime from, LocalDateTime to, String roleName) {
        return REQUESTS.formatted(literal(from), literal(to), escape(roleName));
    }

    public static String traces(LocalDateTime from, LocalDateTime to, String roleName) {
        return TRACES.formatted(literal(from), literal(to), escape(roleName));
    }

    private static String literal(LocalDateTime utc) {
        // Kusto datetimes stop at 100 ns; microseconds is all the replica keeps anyway.
        return DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(utc.truncatedTo(ChronoUnit.MICROS)) + "Z";
    }

    private static String escape(String roleName) {
        return roleName.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
