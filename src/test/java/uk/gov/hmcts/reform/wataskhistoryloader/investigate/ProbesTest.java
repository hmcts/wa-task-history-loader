package uk.gov.hmcts.reform.wataskhistoryloader.investigate;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ProbesTest {

    private static final LocalDateTime GAP_START = LocalDateTime.parse("2026-11-04T11:48:48");
    private static final LocalDateTime GAP_END = LocalDateTime.parse("2026-11-10T21:35:51");

    private final List<Probe> probes = Probes.forGap(GAP_START, GAP_END, "WA Task Management");

    @Test
    void everyQueryStartsWithTheGapTheAppAndThePeriodLookedAt() {
        assertThat(probes).isNotEmpty().allSatisfy(probe -> assertThat(probe.kql()).startsWith("""
            let gap_start = datetime(2026-11-04T11:48:48Z);
            let gap_end = datetime(2026-11-10T21:35:51Z);
            let tm_role = "WA Task Management";
            let from_time = gap_start - 7d;
            let to_time = gap_end + 1d;
            """));
    }

    @Test
    void everyQuestionHasATitleOfItsOwnAndALineOnHowToReadTheAnswer() {
        assertThat(probes).extracting(Probe::title).doesNotHaveDuplicates();
        assertThat(probes).allSatisfy(probe -> assertThat(probe.reading()).isNotBlank());
    }

    @Test
    void theLogsAreComparedAtTheGapStartAndAtTheGapEnd() {
        assertThat(probes).filteredOn(probe -> probe.kql().contains("let edge = gap_start;")).hasSize(1);
        assertThat(probes).filteredOn(probe -> probe.kql().contains("let edge = gap_end;")).hasSize(1);
    }

    @Test
    void noQueryLeavesAPlaceholderUnfilled() {
        assertThat(probes).allSatisfy(probe -> assertThat(probe.kql()).doesNotContain("%"));
    }

    @Test
    void quoteInTheAppsNameCannotEndItsLiteral() {
        Probe probe = Probes.forGap(GAP_START, GAP_END, "WA \"Task\" Management").getFirst();

        assertThat(probe.kql()).contains("let tm_role = \"WA \\\"Task\\\" Management\";");
    }
}
