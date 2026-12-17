package uk.gov.hmcts.reform.wataskhistoryloader.investigate;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.AppInsightsClient;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.AppInsightsProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.AppInsightsQueryException;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.PartialResultException;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.QueryResponse;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.Table;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class InvestigateStepTest {

    private static final LocalDateTime GAP_START = LocalDateTime.parse("2026-11-04T11:48:48");
    private static final LocalDateTime GAP_END = LocalDateTime.parse("2026-11-10T21:35:51");
    private static final List<Probe> PROBES = Probes.forGap(GAP_START, GAP_END, "WA Task Management");
    private static final QueryResponse SLOT_MISSING = new QueryResponse(
        List.of(new Table("PrimaryResult",
                          List.of(new Table.Column("said", "string"), new Table.Column("times", "long")),
                          List.of(List.of("No logical replication slot present for main_slot_v1", 2)))),
        null);

    @Mock
    private AppInsightsClient client;
    @TempDir
    private Path reports;

    private final LoaderProperties properties = new LoaderProperties();
    private InvestigateStep step;

    @BeforeEach
    void setUp() {
        properties.setGapStart(GAP_START);
        properties.setGapEnd(GAP_END);
        step = new InvestigateStep(properties, new AppInsightsProperties(), client, reports);
    }

    @Test
    void runsTheInvestigateCommand() {
        assertThat(step.command()).isEqualTo(LoaderProperties.Command.INVESTIGATE);
    }

    @Test
    void asksEveryQuestionAndWritesEachAnswerUnderItsTitleAndHowToReadIt() throws IOException {
        when(client.query(anyString())).thenReturn(SLOT_MISSING);

        step.run();

        PROBES.forEach(probe -> verify(client).query(probe.kql()));
        List<String> report = report();
        assertThat(report).startsWith(
            "Replication gap 2026-11-04T11:48:48 to 2026-11-10T21:35:51, as App Insights saw it. All times are UTC.");
        assertThat(report).containsSubsequence(
            "",
            "2. " + PROBES.get(1).title(),
            PROBES.get(1).reading(),
            "said                                                  times",
            "----------------------------------------------------  -----",
            "No logical replication slot present for main_slot_v1  2",
            "",
            "3. " + PROBES.get(2).title());
    }

    @Test
    void oneQuestionAppInsightsRefusesDoesNotCostTheOtherAnswers() throws IOException {
        when(client.query(anyString())).thenReturn(SLOT_MISSING);
        when(client.query(PROBES.get(0).kql())).thenThrow(new AppInsightsQueryException(400, "Syntax error"));
        when(client.query(PROBES.get(1).kql())).thenThrow(new PartialResultException("ran out of time"));

        step.run();

        verify(client, times(PROBES.size())).query(anyString());
        assertThat(report())
            .contains("No answer: App Insights query failed with HTTP 400: Syntax error")
            .contains("No answer: ran out of time")
            .contains("No logical replication slot present for main_slot_v1  2");
    }

    @Test
    void stopsWhenAppInsightsRefusesTheLogin() {
        when(client.query(anyString())).thenThrow(new AppInsightsQueryException(401, "token expired"));

        assertThatThrownBy(step::run).isInstanceOf(AppInsightsQueryException.class);

        verify(client).query(anyString());
        assertThat(reports).isEmptyDirectory();
    }

    @Test
    void needsBothEndsOfTheGap() {
        properties.setGapEnd(null);

        assertThatThrownBy(step::run)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("history-loader.gap-end");

        verifyNoInteractions(client);
    }

    private List<String> report() throws IOException {
        return Files.readAllLines(reports.resolve("gap-2026-11-04.txt"));
    }
}
