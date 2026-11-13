package uk.gov.hmcts.reform.wataskhistoryloader.telemetry;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.SettingRepository;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TelemetryExtractStepTest {

    private static final LocalDateTime START = LocalDateTime.of(2026, 11, 5, 0, 0);
    private static final Clock LONG_AFTER = Clock.fixed(Instant.parse("2026-11-12T00:00:00Z"), ZoneOffset.UTC);

    @Mock
    private SettingRepository settingRepository;
    @Mock
    private AppInsightsClient client;
    @Mock
    private TelemetryRowMapper rowMapper;
    @Mock
    private TelemetryRepository repository;
    @Mock
    private PlatformTransactionManager transactionManager;

    private final LoaderProperties properties = new LoaderProperties();
    private final AppInsightsProperties insightsProperties = new AppInsightsProperties();
    private TelemetryExtractStep step;

    @BeforeEach
    void setUp() {
        properties.setGapStart(START);
        properties.setAsOf(START.plusHours(2).plusMinutes(30));
        insightsProperties.setChunk(Duration.ofHours(1));
        step = new TelemetryExtractStep(properties, insightsProperties, settingRepository, client, rowMapper,
                                        repository, new TransactionTemplate(transactionManager), LONG_AFTER);
    }

    @Test
    void is_the_extract_command() {
        assertThat(step.command()).isEqualTo(LoaderProperties.Command.EXTRACT);
    }

    @Test
    void slices_cover_the_window_exactly_and_the_last_one_is_clipped_to_the_end() {
        assertThat(TelemetryExtractStep.slices(START, START.plusHours(2).plusMinutes(30), Duration.ofHours(1)))
            .containsExactly(
                new TelemetryExtractStep.Slice(START, START.plusHours(1)),
                new TelemetryExtractStep.Slice(START.plusHours(1), START.plusHours(2)),
                new TelemetryExtractStep.Slice(START.plusHours(2), START.plusHours(2).plusMinutes(30)));
    }

    @Test
    void window_that_is_a_whole_number_of_chunks_has_no_empty_last_slice() {
        assertThat(TelemetryExtractStep.slices(START, START.plusHours(2), Duration.ofHours(1))).hasSize(2);
    }

    @Test
    void loads_both_streams_of_every_slice_and_marks_each_loaded() {
        acceptEverything();

        step.run();

        for (TelemetryStream stream : TelemetryStream.values()) {
            verify(repository).markChunkLoaded(stream, START, START.plusHours(1), 0);
            verify(repository).markChunkLoaded(stream, START.plusHours(1), START.plusHours(2), 0);
            verify(repository).markChunkLoaded(stream, START.plusHours(2), START.plusHours(2).plusMinutes(30), 0);
        }
    }

    @Test
    void runs_the_requests_query_before_the_traces_query_of_a_slice() {
        properties.setAsOf(START.plusHours(1));
        acceptEverything();

        step.run();

        InOrder order = inOrder(client);
        order.verify(client).query(TelemetryQueries.requests(START, START.plusHours(1), "WA Task Management"));
        order.verify(client).query(TelemetryQueries.traces(START, START.plusHours(1), "WA Task Management"));
    }

    @Test
    void saves_the_events_and_marks_the_slice_in_one_transaction() {
        properties.setAsOf(START.plusHours(1));
        TransactionStatus status = mock(TransactionStatus.class);
        when(transactionManager.getTransaction(any())).thenReturn(status);
        when(repository.isChunkLoaded(any(), any(), any())).thenReturn(false);
        when(client.query(anyString())).thenReturn(emptyResponse());
        List<TelemetryEvent> events = List.of(event("item-1"), event("item-2"));
        when(rowMapper.map(any())).thenReturn(new TelemetryRowMapper.MappedEvents(events, 1));

        step.run();

        InOrder order = inOrder(transactionManager, repository);
        order.verify(transactionManager).getTransaction(any());
        order.verify(repository).saveAll(events);
        order.verify(repository).markChunkLoaded(TelemetryStream.REQUESTS, START, START.plusHours(1), 2);
        order.verify(transactionManager).commit(status);
    }

    @Test
    void failing_save_leaves_the_slice_unmarked() {
        properties.setAsOf(START.plusHours(1));
        when(transactionManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        when(client.query(anyString())).thenReturn(emptyResponse());
        List<TelemetryEvent> events = List.of(event("item-1"));
        when(rowMapper.map(any())).thenReturn(new TelemetryRowMapper.MappedEvents(events, 0));
        org.mockito.Mockito.doThrow(new IllegalStateException("disk full")).when(repository).saveAll(events);

        assertThatThrownBy(() -> step.run()).hasMessage("disk full");

        verify(repository, never()).markChunkLoaded(any(), any(), any(), anyInt());
    }

    @Test
    void skips_a_slice_that_is_already_loaded() {
        properties.setAsOf(START.plusHours(1));
        when(repository.isChunkLoaded(TelemetryStream.REQUESTS, START, START.plusHours(1))).thenReturn(true);
        acceptEverythingElse();

        step.run();

        verify(client, never()).query(TelemetryQueries.requests(START, START.plusHours(1), "WA Task Management"));
        verify(repository, never()).markChunkLoaded(eq(TelemetryStream.REQUESTS), any(), any(), anyInt());
        verify(repository).markChunkLoaded(TelemetryStream.TRACES, START, START.plusHours(1), 0);
    }

    @Test
    void partial_result_splits_the_slice_into_two_halves() {
        properties.setAsOf(START.plusHours(1));
        String wholeSlice = TelemetryQueries.requests(START, START.plusHours(1), "WA Task Management");
        acceptEverythingElse();
        when(client.query(wholeSlice)).thenThrow(new PartialResultException("cut"));

        step.run();

        LocalDateTime middle = START.plusMinutes(30);
        verify(repository).markChunkLoaded(TelemetryStream.REQUESTS, START, middle, 0);
        verify(repository).markChunkLoaded(TelemetryStream.REQUESTS, middle, START.plusHours(1), 0);
        verify(repository, never()).markChunkLoaded(TelemetryStream.REQUESTS, START, START.plusHours(1), 0);
    }

    @Test
    void result_at_the_row_limit_splits_the_slice() {
        properties.setAsOf(START.plusHours(1));
        insightsProperties.setMaxRowsPerQuery(2);
        String wholeSlice = TelemetryQueries.traces(START, START.plusHours(1), "WA Task Management");
        acceptEverythingElse();
        when(client.query(wholeSlice)).thenReturn(responseWithRows(2));

        step.run();

        verify(repository).markChunkLoaded(TelemetryStream.TRACES, START, START.plusMinutes(30), 0);
        verify(repository).markChunkLoaded(TelemetryStream.TRACES, START.plusMinutes(30), START.plusHours(1), 0);
    }

    @Test
    void refuses_to_split_a_slice_of_one_minute() {
        properties.setGapStart(START);
        properties.setAsOf(START.plusMinutes(1));
        when(client.query(anyString())).thenThrow(new PartialResultException("cut"));

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("REQUESTS slice [2026-11-05T00:00, 2026-11-05T00:01)")
            .hasMessageContaining("cannot be split below one minute");
    }

    @Test
    void keeps_splitting_until_the_minimum_is_reached() {
        properties.setAsOf(START.plusMinutes(4));
        insightsProperties.setChunk(Duration.ofMinutes(4));
        when(client.query(anyString())).thenThrow(new PartialResultException("cut"));

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("REQUESTS slice [2026-11-05T00:00, 2026-11-05T00:01)");
    }

    @Test
    void asks_for_gap_start_when_it_is_missing() {
        properties.setGapStart(null);

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("history-loader.gap-start must be set");
    }

    @Test
    void asks_for_a_snapshot_when_there_is_no_as_of_anywhere() {
        properties.setAsOf(null);
        when(settingRepository.findAsOf()).thenReturn(Optional.empty());

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("run SNAPSHOT first");
    }

    @Test
    void refuses_an_as_of_that_is_not_after_gap_start() {
        properties.setAsOf(START);

        assertThatThrownBy(() -> step.run())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("As-of time 2026-11-05T00:00 is not after gap-start 2026-11-05T00:00");
    }

    @Test
    void falls_back_to_the_stored_as_of() {
        properties.setAsOf(null);
        when(settingRepository.findAsOf()).thenReturn(Optional.of(START.plusHours(1)));
        acceptEverything();

        step.run();

        verify(repository).markChunkLoaded(TelemetryStream.REQUESTS, START, START.plusHours(1), 0);
        verify(repository, never()).markChunkLoaded(
            eq(TelemetryStream.REQUESTS), eq(START.plusHours(1)), any(), anyInt());
    }

    @Test
    void the_configured_as_of_wins_over_the_stored_one() {
        properties.setAsOf(START.plusHours(1));
        acceptEverything();

        step.run();

        verify(settingRepository, never()).findAsOf();
    }

    private void acceptEverything() {
        when(transactionManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        when(client.query(anyString())).thenReturn(emptyResponse());
        when(rowMapper.map(any())).thenReturn(new TelemetryRowMapper.MappedEvents(List.of(), 0));
    }

    private void acceptEverythingElse() {
        when(transactionManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        org.mockito.Mockito.lenient().when(client.query(anyString())).thenReturn(emptyResponse());
        when(rowMapper.map(any())).thenReturn(new TelemetryRowMapper.MappedEvents(List.of(), 0));
    }

    private static QueryResponse emptyResponse() {
        return new QueryResponse(List.of(new Table("PrimaryResult", List.of(), List.of())), null);
    }

    private static QueryResponse responseWithRows(int count) {
        List<List<Object>> rows = java.util.stream.IntStream.range(0, count)
            .mapToObj(i -> List.<Object>of("row" + i)).toList();
        return new QueryResponse(List.of(new Table("PrimaryResult", List.of(), rows)), null);
    }

    private static TelemetryEvent event(String itemId) {
        return new TelemetryEvent(TelemetryKind.CLAIM, itemId, "task", START, 1.0, null, null, "op", 1);
    }

    @Test
    void refuses_a_window_that_app_insights_may_not_have_fully_received_yet() {
        Clock fiveMinutesAfterTheWindow = Clock.fixed(Instant.parse("2026-11-05T02:35:00Z"), ZoneOffset.UTC);
        TelemetryExtractStep tooEarly = new TelemetryExtractStep(
            properties, insightsProperties, settingRepository, client, rowMapper, repository,
            new TransactionTemplate(transactionManager), fiveMinutesAfterTheWindow);

        assertThatThrownBy(tooEarly::run)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Run EXTRACT again after 2026-11-05T02:40");
        verifyNoInteractions(client);
    }
}
