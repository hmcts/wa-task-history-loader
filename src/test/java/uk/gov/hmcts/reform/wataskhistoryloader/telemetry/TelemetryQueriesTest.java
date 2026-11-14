package uk.gov.hmcts.reform.wataskhistoryloader.telemetry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class TelemetryQueriesTest {

    private static final LocalDateTime FROM = LocalDateTime.of(2026, 11, 5, 0, 0);
    private static final LocalDateTime TO = LocalDateTime.of(2026, 11, 5, 1, 30, 15);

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
            .contains("assignee (?:Optional\\[)?([0-9a-f-]{36})");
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
