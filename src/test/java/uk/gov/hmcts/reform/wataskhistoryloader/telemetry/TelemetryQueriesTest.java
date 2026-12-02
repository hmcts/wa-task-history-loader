package uk.gov.hmcts.reform.wataskhistoryloader.telemetry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.LocalDateTime;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class TelemetryQueriesTest {

    private static final LocalDateTime FROM = LocalDateTime.of(2026, 11, 5, 0, 0);
    private static final LocalDateTime TO = LocalDateTime.of(2026, 11, 5, 1, 30, 15);
    private static final String TASK = "7c1f9a52-b1e4-11f1-8d3c-0242ac120002";
    private static final String UUID_USER = "3f8d2c6e-5a41-4b7e-9c0d-1e2f3a4b5c6d";

    @Test
    void requests_query_names_the_window_as_utc_datetime_literals() {
        String kql = TelemetryQueries.requests(FROM, TO, "WA Task Management");

        assertThat(kql)
            .contains("let t0 = datetime(2026-11-05T00:00:00Z);")
            .contains("let t1 = datetime(2026-11-05T01:30:15Z);");
    }

    @Test
    void traces_query_names_the_window_as_utc_datetime_literals() {
        String kql = TelemetryQueries.traces(FROM, TO, "WA Task Management");

        assertThat(kql)
            .contains("let t0 = datetime(2026-11-05T00:00:00Z);")
            .contains("let t1 = datetime(2026-11-05T01:30:15Z);");
    }

    @Test
    void requests_query_window_is_half_open() {
        String kql = TelemetryQueries.requests(FROM, TO, "WA Task Management");

        assertThat(kql).contains("| where timestamp >= t0 and timestamp < t1");
    }

    @Test
    void traces_query_window_is_half_open() {
        String kql = TelemetryQueries.traces(FROM, TO, "WA Task Management");

        assertThat(kql).contains("| where timestamp >= t0 and timestamp < t1");
    }

    @Test
    void requests_query_looks_five_minutes_either_side_for_the_matching_log_lines() {
        String kql = TelemetryQueries.requests(FROM, TO, "WA Task Management");

        assertThat(kql).contains("| where timestamp >= t0 - 5m and timestamp < t1 + 5m");
    }

    @Test
    void requests_query_keeps_the_regular_expressions_unescaped() {
        String kql = TelemetryQueries.requests(FROM, TO, "WA Task Management");

        assertThat(kql)
            .contains("extract(@\"Task Action: (\\w+) task request\", 1, message)")
            .contains("extract(@\"user ([^,\\s]+)\", 1, message)")
            .contains("extract(@\"assignee Optional\\[([^\\]]+)\\]\", 1, message)");
    }

    // The lines are the ones TaskActionsController in wa-task-management-api writes. An IDAM user id is a
    // UUID for most accounts and a plain number for others; a number used to be read as "no user".
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Task Action: Claim task request for task-id " + TASK + ", user " + UUID_USER + " | " + UUID_USER,
        "Task Action: Claim task request for task-id " + TASK + ", user 123456 | 123456",
        "Task Action: Unclaim task request for task-id " + TASK + ", user 123456 | 123456",
        "Task Action: Complete task request for task-id " + TASK + ", user 123456 | 123456",
        "Task Action: Cancel task request for task-id " + TASK + ", user 123456 | 123456",
        "Task Action: Assign task request for task-id " + TASK + ", user 123456, assignee Optional[654321] | 123456",
        "Task Action: Assign task request for task-id " + TASK + ", user 123456, assignee Optional.empty | 123456"
    })
    void requests_query_reads_the_user_whatever_shape_its_id_has(String message, String user) {
        assertThat(extracted("actor", message)).isEqualTo(user);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Task Action: Assign task request for task-id " + TASK + ", user 123456, assignee Optional[654321] | 654321",
        "Task Action: Assign task request for task-id " + TASK + ", user 123456, assignee Optional[" + UUID_USER
            + "] | " + UUID_USER,
        "Task Action: Assign task request for task-id " + TASK + ", user 123456, assignee Optional.empty | ''",
        "Task Action: Claim task request for task-id " + TASK + ", user 123456 | ''"
    })
    void requests_query_reads_the_new_assignee_whatever_shape_its_id_has(String message, String assignee) {
        assertThat(extracted("assignee", message)).isEqualTo(assignee);
    }

    @Test
    void requests_query_takes_a_user_logged_as_null_for_no_user() {
        String kql = TelemetryQueries.requests(FROM, TO, "WA Task Management");

        assertThat(kql).contains("| extend actor = iff(actor == \"null\", \"\", actor)");
    }

    /**
     * What the requests query's {@code extract} for this column gives for a log line: the first group, or
     * nothing when the line does not match. Kusto's regular expressions are RE2, and these use only what
     * RE2 and Java read the same way.
     */
    private static String extracted(String column, String message) {
        String kql = TelemetryQueries.requests(FROM, TO, "WA Task Management");
        Matcher extract = Pattern.compile(column + " = extract\\(@\"(.+?)\", 1, message\\)").matcher(kql);
        assertThat(extract.find()).as("the query extracts %s from the message", column).isTrue();
        Matcher match = Pattern.compile(extract.group(1)).matcher(message);
        return match.find() ? match.group(1) : "";
    }

    @Test
    void role_name_is_escaped_for_a_kql_string_literal() {
        String kql = TelemetryQueries.traces(FROM, TO, "Odd \"role\" \\ name");

        assertThat(kql).contains("| where cloud_RoleName == \"Odd \\\"role\\\" \\\\ name\"");
    }

    @Test
    void requests_query_filters_both_streams_by_role() {
        String kql = TelemetryQueries.requests(FROM, TO, "Role");

        assertThat(kql)
            .contains("cloud_RoleName == \"Role\" and message startswith \"Task Action:\"")
            .contains("cloud_RoleName == \"Role\" and success == true");
    }

    @ParameterizedTest
    @EnumSource(TelemetryStream.class)
    void kind_column_is_quoted_because_kind_is_a_kusto_keyword(TelemetryStream stream) {
        String kql = TelemetryQueries.forStream(stream, FROM, TO, "Role");

        assertThat(kql).contains("['kind']");
        // Once the quoted column and the join operator's own kind= are taken out, no bare kind may be left.
        assertThat(kql.replace("['kind']", "").replace("join kind=", "")).doesNotContainPattern("\\bkind\\b");
    }

    @Test
    void for_stream_picks_the_query_of_the_stream() {
        assertThat(TelemetryQueries.forStream(TelemetryStream.REQUESTS, FROM, TO, "Role"))
            .isEqualTo(TelemetryQueries.requests(FROM, TO, "Role"));
        assertThat(TelemetryQueries.forStream(TelemetryStream.TRACES, FROM, TO, "Role"))
            .isEqualTo(TelemetryQueries.traces(FROM, TO, "Role"));
    }
}
