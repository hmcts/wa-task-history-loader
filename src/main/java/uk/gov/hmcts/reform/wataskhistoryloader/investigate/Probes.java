package uk.gov.hmcts.reform.wataskhistoryloader.investigate;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * The questions INVESTIGATE puts to App Insights about one replication gap, in the order they are worth reading.
 *
 * <p>They look for what Task Management itself can show of a replication failure: what it logged about the slot,
 * the publication and the subscription, how its own replication checks fared, what the databases answered, what
 * changed in the logs at the two edges of the gap, and the load the replica had to keep up with.
 *
 * <p>Every query starts with the same few names: gap_start and gap_end, tm_role, and from_time and to_time,
 * which run from seven days before the gap to one day after it. Counts use itemCount, because App Insights
 * keeps a sample. Column names avoid Kusto's own words (kind, now, app, missing), which fail to parse as names.
 */
final class Probes {

    private static final String PERIOD = """
        let gap_start = datetime(%s);
        let gap_end = datetime(%s);
        let tm_role = "%s";
        let from_time = gap_start - 7d;
        let to_time = gap_end + 1d;
        """;

    private static final String COVERAGE = """
        union traces, requests, exceptions, dependencies, customMetrics
        | where timestamp >= from_time and timestamp < to_time
        | summarize stored_items = count(), first_time = min(timestamp), last_time = max(timestamp)
                    by cloud_RoleName, itemType
        | order by cloud_RoleName asc, itemType asc
        | take 60
        """;

    /** A log line with an exception is stored as an exception, with the line itself as its "Logger Message". */
    private static final String REPLICATION_SETUP = """
        union
          (traces
           | where timestamp >= from_time and timestamp < to_time and cloud_RoleName == tm_role
           | where message has_any ("replication", "publication", "subscription", "subscriptionUrl",
                                    "replicaUrl", "datasource", "WAL")
           | extend said = message),
          (exceptions
           | where timestamp >= from_time and timestamp < to_time and cloud_RoleName == tm_role
           | extend said = strcat("EXCEPTION ", type, ": ", outerMessage,
                                  " [", tostring(customDimensions["Logger Message"]), "]")
           | where said has_any ("replication", "publication", "subscription", "slot", "scheduled"))
        | where said !has "check executed" and said !contains "TASK_REPLICATION_ERROR"
                and said !startswith "Task operation request received"
        | extend said = substring(said, 0, 170)
        | summarize times = sum(itemCount), first_time = min(timestamp), last_time = max(timestamp),
                    pods = dcount(cloud_RoleInstance)
                    by on_day = bin(timestamp, 1d), said
        | order by first_time asc
        | take 80
        """;

    private static final String HEARTBEAT = """
        traces
        | where timestamp >= from_time and timestamp < to_time and cloud_RoleName == tm_role
        | where message has "Postgresql" and message startswith "Postgresql logical replication check executed"
        | order by timestamp asc
        | extend silence = timestamp - prev(timestamp)
        | summarize checks = sum(itemCount), pods = dcount(cloud_RoleInstance),
                    longest_silence_seconds = toint(max(silence) / 1s)
                    by on_day = bin(timestamp, 1d)
        | order by on_day asc
        """;

    /** The request of a replication check is found through the line its controller logs in the same operation. */
    private static final String CHECKS_BY_DAY = """
        let asked = traces
        | where timestamp >= from_time and timestamp < to_time and cloud_RoleName == tm_role
        | where message has_any ("PERFORM_REPLICATION_CHECK", "replication")
                and message contains "PERFORM_REPLICATION_CHECK"
        | distinct operation_Id;
        union
          (requests
           | where timestamp >= from_time and timestamp < to_time and cloud_RoleName == tm_role
           | where url contains "/task/operation" and operation_Id in (asked)
           | project timestamp, itemCount, took_seconds = duration / 1000, lost = false),
          (traces
           | where timestamp >= from_time and timestamp < to_time and cloud_RoleName == tm_role
           | where message has_any ("TASK_REPLICATION_ERROR", "replication")
                   and message contains "TASK_REPLICATION_ERROR"
           | project timestamp, itemCount, took_seconds = real(null), lost = true)
        | summarize checks = sumif(itemCount, not(lost)),
                    usual_seconds = round(percentile(took_seconds, 50), 1),
                    longest_seconds = round(max(took_seconds), 1),
                    checks_of_20_seconds_or_more = sumif(itemCount, took_seconds >= 20),
                    changes_reported_missing = sumif(itemCount, lost),
                    first_missing = minif(timestamp, lost),
                    last_missing = maxif(timestamp, lost)
                    by on_day = bin(timestamp, 1d)
        | order by on_day asc
        """;

    private static final String CHECKS_NEAR_START = """
        let asked = traces
        | where timestamp >= gap_start - 12h and timestamp < gap_start + 3h and cloud_RoleName == tm_role
        | where message has_any ("PERFORM_REPLICATION_CHECK", "replication")
                and message contains "PERFORM_REPLICATION_CHECK"
        | distinct operation_Id;
        requests
        | where timestamp >= gap_start - 12h and timestamp < gap_start + 3h and cloud_RoleName == tm_role
        | where url contains "/task/operation" and operation_Id in (asked)
        | project asked_at = timestamp, took_seconds = round(duration / 1000, 1), resultCode,
                  pod = cloud_RoleInstance
        | order by asked_at asc
        | take 60
        """;

    private static final String FIRST_MISSING = """
        traces
        | where timestamp >= from_time and timestamp < to_time and cloud_RoleName == tm_role
        | where message has_any ("TASK_REPLICATION_ERROR", "replication")
                and message contains "TASK_REPLICATION_ERROR"
        | project noticed_at = timestamp,
                  task_id = extract(@"taskId: ([0-9a-f-]{36})", 1, message),
                  changed_at = extract(@"lastUpdatedTimestamp: ([^,]+)", 1, message),
                  action = extract(@"lastUpdatedAction: ([^,]+)", 1, message)
        | order by noticed_at asc
        | take 15
        """;

    private static final String CHANGES_AT_START = """
        requests
        | where timestamp >= gap_start - 2m and timestamp < gap_start + 45s and cloud_RoleName == tm_role
        | where name !startswith "GET"
        | extend finished = datetime_add("millisecond", tolong(duration), timestamp),
                 task_id = extract(@"/task/([0-9a-f-]{36})", 1, url)
        | where finished >= gap_start - 15s
        | where isnotempty(task_id) or url contains "/task/operation"
        | summarize task_changes = sum(itemCount), tasks_changed = dcount(task_id),
                    slowest_ms = toint(max(duration))
                    by finished_in = bin(finished, 5s), asked_for = name
        | order by finished_in asc, task_changes desc
        | take 80
        """;

    /** Errors, warnings and exceptions of Task Management that tell of a database or a connection in trouble. */
    private static final String TROUBLE = """
        union
          (exceptions
           | where timestamp >= from_time and timestamp < to_time and cloud_RoleName == tm_role
           | extend line = strcat(type, ": ", outerMessage, " / ", innermostMessage)),
          (traces
           | where timestamp >= from_time and timestamp < to_time and cloud_RoleName == tm_role
           | where severityLevel >= 2
           | extend line = message)
        | where line !startswith "feign."
        | extend trouble = case(
            line has "administrator command", "server ended its connections: restart or failover",
            line has "starting up" or line has "shutting down" or line has "recovery mode", "server restarting",
            line has "read-only transaction", "server is read-only: failover",
            line has "Connection refused" or line has "connection attempt failed"
                or line has "UnknownHostException", "server unreachable",
            line has "Connection is not available", "connection pool exhausted",
            line has "too many clients" or line has "remaining connection slots", "server out of connections",
            line has "statement timeout" or line has "canceling statement", "statement timed out or cancelled",
            line has "I/O error" or line has "connection has been closed"
                or line has "Failed to validate connection" or line has "Connection reset", "connection dropped",
            line has "out of memory" or line has "No space left" or line has "could not extend file",
                "server out of memory or disk",
            "")
        | where isnotempty(trouble)
        | extend pool = extract(@"(HikariPool-[0-9]+)", 1, line)
        """;

    private static final String TROUBLE_BY_DAY = TROUBLE + """
        | summarize times = sum(itemCount), first_time = min(timestamp), last_time = max(timestamp),
                    example = take_any(substring(line, 0, 120))
                    by on_day = bin(timestamp, 1d), trouble, pool
        | order by on_day asc, first_time asc
        | take 80
        """;

    private static final String TROUBLE_NEAR_EDGES = TROUBLE + """
        | where (timestamp >= gap_start - 6h and timestamp < gap_start + 6h)
             or (timestamp >= gap_end - 6h and timestamp < gap_end + 6h)
        | summarize times = sum(itemCount), first_time = min(timestamp), last_time = max(timestamp)
                    by at_hour = bin(timestamp, 1h), trouble, pool
        | order by at_hour asc, first_time asc
        | take 80
        """;

    /**
     * Follows "let edge = ...;". Ids and numbers are taken out of a line, so the same line about another task
     * counts as the same line. The four hours around the edge are held against the 167 hours before them.
     */
    private static final String NEW_AT_EDGE = """
        union
          (traces
           | where timestamp >= edge - 7d and timestamp < edge + 3h and severityLevel >= 2
           | extend line = message),
          (exceptions
           | where timestamp >= edge - 7d and timestamp < edge + 3h
           | extend line = strcat(type, ": ", iff(isnotempty(innermostMessage), innermostMessage, outerMessage)))
        | extend said = replace_regex(substring(line, 0, 200),
                                      @"[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}", "<id>")
        | extend said = substring(replace_regex(said, @"[0-9]+", "#"), 0, 130)
        | summarize before = sumif(itemCount, timestamp < edge - 1h),
                    around = sumif(itemCount, timestamp >= edge - 1h),
                    first_time = minif(timestamp, timestamp >= edge - 1h),
                    last_time = max(timestamp)
                    by cloud_RoleName, itemType, said
        | where around > 0 and around * 167.0 / 4.0 >= 5.0 * before
        | top 40 by around desc
        | order by first_time asc
        | project from_app = cloud_RoleName, seen_as = itemType, said, in_7_days_before = before,
                  in_these_4_hours = around, first_time, last_time
        """;

    private static final String PODS = """
        requests
        | where timestamp >= from_time and timestamp < to_time and cloud_RoleName == tm_role
        | summarize first_time = min(timestamp), last_time = max(timestamp), stored_requests = count()
                    by pod = cloud_RoleInstance
        | order by first_time asc
        | take 80
        """;

    private static final String STARTS = """
        traces
        | where timestamp >= from_time and timestamp < to_time and cloud_RoleName == tm_role
        | where message has_any ("Started", "Migrating", "migration", "migrations")
        | where message startswith "Started " or message has "Migrating schema"
                or message has "Successfully applied" or message has "No migration necessary"
        | project logged_at = timestamp, pod = cloud_RoleInstance, said = substring(message, 0, 130)
        | order by logged_at asc
        | take 80
        """;

    private static final String LOAD_BY_DAY = """
        requests
        | where timestamp >= from_time and timestamp < to_time and cloud_RoleName == tm_role
        | where name !startswith "GET"
        | extend task_id = extract(@"/task/([0-9a-f-]{36})", 1, url)
        | where isnotempty(task_id)
        | extend notes = url endswith "/notes"
        | summarize task_changes = sum(itemCount),
                    failed = sumif(itemCount, success == false),
                    notes_requests = sumif(itemCount, notes),
                    tasks_given_notes = dcountif(task_id, notes),
                    notes_usual_ms = round(percentile(iff(notes, duration, real(null)), 50), 0),
                    notes_slowest_ms = round(maxif(duration, notes), 0)
                    by on_day = bin(timestamp, 1d)
        | order by on_day asc
        """;

    private static final String NOTES_TASKS = """
        requests
        | where timestamp >= from_time and timestamp < gap_start and cloud_RoleName == tm_role
        | where name !startswith "GET" and url endswith "/notes"
        | extend task_id = extract(@"/task/([0-9a-f-]{36})", 1, url)
        | summarize notes_requests = sum(itemCount), failed = sumif(itemCount, success == false),
                    first_time = min(timestamp), last_time = max(timestamp),
                    usual_ms = round(percentile(duration, 50), 0), slowest_ms = round(max(duration), 0)
                    by task_id
        | extend per_hour = round(notes_requests / max_of((last_time - first_time) / 1h, 1.0), 1)
        | top 15 by notes_requests desc
        """;

    private static final String HOURS_AT_START = """
        union
          (requests
           | where timestamp >= gap_start - 12h and timestamp < gap_start + 3h and cloud_RoleName == tm_role
           | where name !startswith "GET" and url matches regex @"/task/[0-9a-f-]{36}"
           | extend what = iff(url endswith "/notes", "notes", "change")),
          (traces
           | where timestamp >= gap_start - 12h and timestamp < gap_start + 3h and cloud_RoleName == tm_role
           | where message startswith "Re-configure task-id" or message startswith "Task operation request received"
           | extend what = iff(message startswith "Re-configure", "reconfigured", "job"))
        | summarize task_changes = sumif(itemCount, what == "notes" or what == "change"),
                    notes_requests = sumif(itemCount, what == "notes"),
                    slowest_change_ms = round(max(duration), 0),
                    tasks_reconfigured = sumif(itemCount, what == "reconfigured"),
                    job_requests = sumif(itemCount, what == "job")
                    by at_hour = bin(timestamp, 1h)
        | order by at_hour asc
        """;

    private static final String SQL_BY_DATABASE = """
        dependencies
        | where timestamp >= from_time and timestamp < to_time and cloud_RoleName == tm_role
        | where type in~ ("SQL", "postgresql") or target has "postgres"
        | summarize calls = sum(itemCount), failed = sumif(itemCount, success == false),
                    usual_ms = round(percentile(duration, 50), 1), slowest_ms = round(max(duration), 0)
                    by target, on_day = bin(timestamp, 1d)
        | order by target asc, on_day asc
        | take 80
        """;

    private static final String SLOW_SQL = """
        dependencies
        | where timestamp >= gap_start - 1h and timestamp < gap_start + 1h and cloud_RoleName == tm_role
        | where type in~ ("SQL", "postgresql") or target has "postgres"
        | summarize calls = sum(itemCount), failed = sumif(itemCount, success == false),
                    usual_ms = round(percentile(duration, 50), 1), slowest_ms = round(max(duration), 0)
                    by target, statement = substring(data, 0, 90)
        | top 15 by slowest_ms desc
        """;

    private Probes() {
    }

    static List<Probe> forGap(LocalDateTime gapStart, LocalDateTime gapEnd, String roleName) {
        String period = PERIOD.formatted(literal(gapStart), literal(gapEnd), escape(roleName));
        return List.of(
            new Probe("What App Insights holds for the period",
                      "Every app and kind of record, with its first and last time. A first time later than the"
                          + " start of the period means App Insights has dropped the older records.",
                      period + COVERAGE),
            new Probe("What Task Management logged about the slot, the publication and the subscription",
                      "Every 30 seconds it checks that all three exist, and logs only what is missing and what it"
                          + " makes in its place. Nothing at the gap start: all three stayed in place and the"
                          + " stream itself stopped. A missing slot: the primary lost it, and every change made"
                          + " until it was made again is lost.",
                      period + REPLICATION_SETUP),
            new Probe("That 30-second check, day by day",
                      "How often it ran and its longest silence. A long silence means Task Management was down"
                          + " or the check hung on a database.",
                      period + HEARTBEAT),
            new Probe("The replication checks, day by day",
                      "A job asks Task Management to find the five newest changes on the replica. It waits up to"
                          + " 20 seconds for each and logs TASK_REPLICATION_ERROR for one that does not arrive."
                          + " Seconds creeping up before the gap start: the replica was falling behind. A jump"
                          + " from about 1 second to 20: it stopped at once. Nothing reported missing during the"
                          + " gap: this check does not work here.",
                      period + CHECKS_BY_DAY),
            new Probe("Each replication check from 12 hours before the gap start to 3 hours after",
                      "The same checks one by one: the moment they began to take longer.",
                      period + CHECKS_NEAR_START),
            new Probe("The first changes reported missing",
                      "The first 15 TASK_REPLICATION_ERROR lines of the period: when the replica first failed to"
                          + " show a change, and of which task.",
                      period + FIRST_MISSING),
            new Probe("Requests that changed a task around the gap start, in steps of 5 seconds",
                      "Those that finished between 15 seconds before the gap start and 45 seconds after. The"
                          + " replica's last change was made at the gap start, so the first change it never got"
                          + " is among the requests that finished next. A slow one, a burst of notes requests or"
                          + " a job is a suspect.",
                      period + CHANGES_AT_START),
            new Probe("Connection and database trouble Task Management logged, day by day",
                      "Restarts, failovers, timeouts and dropped connections, as its errors and warnings show"
                          + " them. Trouble that begins at the gap start points at a database server; the same"
                          + " trouble on every day is routine.",
                      period + TROUBLE_BY_DAY),
            new Probe("The same trouble hour by hour, 6 hours either side of the gap start and of the gap end",
                      "HikariPool-1 is the primary and HikariPool-2 the replica. The minute it began and ended.",
                      period + TROUBLE_NEAR_EDGES),
            new Probe("Warnings, errors and exceptions that were new at the gap start, in every app",
                      "The hour before the gap start and the 3 hours after it, held against the 7 days before."
                          + " Listed, oldest first, is what was never logged before or came at five times its"
                          + " usual rate or more.",
                      period + "let edge = gap_start;\n" + NEW_AT_EDGE),
            new Probe("Pods of Task Management",
                      "A pod first seen near the gap start or the gap end is a release or a restart at that"
                          + " moment.",
                      period + PODS),
            new Probe("Start-up and database migration messages of Task Management",
                      "A migration that changed a table just before the gap start can break the replica's copy"
                          + " of that table.",
                      period + STARTS),
            new Probe("Task changes and notes requests, day by day",
                      "The work the replica had to keep up with. Notes requests that grow in number and get"
                          + " slower towards the gap start fit tasks whose notes grew with every update.",
                      period + LOAD_BY_DAY),
            new Probe("The 15 tasks with the most notes requests before the gap start",
                      "Whether a few tasks were given notes around the clock, and how slow that had become.",
                      period + NOTES_TASKS),
            new Probe("Hour by hour, from 12 hours before the gap start to 3 hours after",
                      "Task changes, notes requests, tasks reconfigured and job requests. A burst in the last"
                          + " hour before the gap start is a suspect.",
                      period + HOURS_AT_START),
            new Probe("SQL calls of Task Management by database, day by day",
                      "Only if App Insights records SQL calls. Which database servers Task Management talked to,"
                          + " and whether calls to the replica got slow or failed.",
                      period + SQL_BY_DATABASE),
            new Probe("The slowest SQL, one hour either side of the gap start",
                      "A statement on the replica that takes many seconds says the replica was overloaded.",
                      period + SLOW_SQL),
            new Probe("Warnings, errors and exceptions that were new at the gap end, in every app",
                      "The same comparison for the gap end: what was logged when replication came back.",
                      period + "let edge = gap_end;\n" + NEW_AT_EDGE));
    }

    private static String literal(LocalDateTime utc) {
        return DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(utc.truncatedTo(ChronoUnit.SECONDS)) + "Z";
    }

    private static String escape(String roleName) {
        return roleName.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
