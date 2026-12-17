package uk.gov.hmcts.reform.wataskhistoryloader.investigate;

import org.junit.jupiter.api.Test;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.Table;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TextTableTest {

    @Test
    void writesTheColumnsUnderTheirNames() {
        Table table = new Table("PrimaryResult",
                                List.of(new Table.Column("on_day", "datetime"), new Table.Column("said", "string"),
                                        new Table.Column("times", "long")),
                                List.of(List.of("2026-11-04T00:00:00Z", "No subscription present", 12),
                                        Arrays.asList("2026-11-10T00:00:00Z", null, 3)));

        assertThat(TextTable.lines(table)).containsExactly(
            "on_day               said                     times",
            "-------------------  -----------------------  -----",
            "2026-11-04 00:00:00  No subscription present  12",
            "2026-11-10 00:00:00                           3");
    }

    @Test
    void saysSoWhenAppInsightsFoundNothing() {
        Table table = new Table("PrimaryResult", List.of(new Table.Column("said", "string")), List.of());

        assertThat(TextTable.lines(table)).containsExactly("Nothing found.");
    }

    @Test
    void keepsTheMillisecondsOfATimeAndDropsTheRest() {
        assertThat(TextTable.text("2026-11-04T11:48:48.1234567Z")).isEqualTo("2026-11-04 11:48:48.123");
    }

    @Test
    void writesAWholeNumberWithoutAFraction() {
        assertThat(TextTable.text(20.0)).isEqualTo("20");
        assertThat(TextTable.text(1.5)).isEqualTo("1.5");
    }

    @Test
    void neverCopiesAPassword() {
        assertThat(TextTable.text("subscriptionUrl = postgresql://db:5432/cft_task_db?user=repl&password=s3cr"))
            .isEqualTo("subscriptionUrl = postgresql://db:5432/cft_task_db?user=repl&password=***");
    }

    @Test
    void keepsALogLineOfSeveralLinesOnOneLine() {
        assertThat(TextTable.text("Error setting up replication\n\tat org.postgresql.Driver"))
            .isEqualTo("Error setting up replication at org.postgresql.Driver");
    }

    @Test
    void shortensAVeryLongValue() {
        assertThat(TextTable.text("x".repeat(500))).hasSize(TextTable.MAX_CELL).endsWith("…");
    }
}
