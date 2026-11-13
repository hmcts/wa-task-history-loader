package uk.gov.hmcts.reform.wataskhistoryloader.plan;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlanSettings;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.SettingRepository;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PlanSettingsFactoryTest {

    private static final LocalDateTime GAP_START = LocalDateTime.parse("2026-11-03T14:08:00");
    private static final LocalDateTime GAP_END = LocalDateTime.parse("2026-11-10T09:00:00");
    private static final LocalDateTime PROPERTY_AS_OF = LocalDateTime.parse("2026-11-12T10:00:00");
    private static final LocalDateTime STORED_AS_OF = LocalDateTime.parse("2026-11-12T11:30:00");

    @Mock
    private SettingRepository settingRepository;

    private LoaderProperties properties;
    private PlanSettingsFactory factory;

    @BeforeEach
    void setUp() {
        properties = new LoaderProperties();
        properties.setGapStart(GAP_START);
        properties.setGapEnd(GAP_END);
        factory = new PlanSettingsFactory(properties, settingRepository);
    }

    @Test
    void requiresTheGapStart() {
        properties.setGapStart(null);

        assertThatThrownBy(() -> factory.create())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("history-loader.gap-start and history-loader.gap-end");
    }

    @Test
    void requiresTheGapEnd() {
        properties.setGapEnd(null);

        assertThatThrownBy(() -> factory.create())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("history-loader.gap-start and history-loader.gap-end");
    }

    @Test
    void rejectsAGapThatEndsBeforeItStarts() {
        properties.setGapEnd(GAP_START.minusSeconds(1));

        assertThatThrownBy(() -> factory.create())
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("history-loader.gap-end must be after history-loader.gap-start.");
    }

    @Test
    void rejectsAGapThatEndsWhenItStarts() {
        properties.setGapEnd(GAP_START);

        assertThatThrownBy(() -> factory.create())
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("history-loader.gap-end must be after history-loader.gap-start.");
    }

    @Test
    void theAsOfFromThePropertiesWinsOverTheStoredOne() {
        properties.setAsOf(PROPERTY_AS_OF);

        PlanSettings settings = factory.create();

        assertThat(settings.asOf()).isEqualTo(PROPERTY_AS_OF);
        verifyNoInteractions(settingRepository);
    }

    @Test
    void fallsBackToTheAsOfStoredBySnapshot() {
        when(settingRepository.findAsOf()).thenReturn(Optional.of(STORED_AS_OF));

        PlanSettings settings = factory.create();

        assertThat(settings.asOf()).isEqualTo(STORED_AS_OF);
    }

    @Test
    void tellsTheOperatorToRunSnapshotWhenNoAsOfIsKnown() {
        when(settingRepository.findAsOf()).thenReturn(Optional.empty());

        assertThatThrownBy(() -> factory.create())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Run the SNAPSHOT command first");
    }

    @Test
    void rejectsAnAsOfBeforeTheGapEnded() {
        properties.setAsOf(GAP_END.minusSeconds(1));

        assertThatThrownBy(() -> factory.create())
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("The primary was read at 2026-11-10T08:59:59, before the gap ended at 2026-11-10T09:00."
                            + " Check history-loader.gap-end.");
    }

    @Test
    void acceptsAnAsOfExactlyAtTheGapEnd() {
        properties.setAsOf(GAP_END);

        assertThat(factory.create().asOf()).isEqualTo(GAP_END);
    }

    @Test
    void carriesThePlanningPropertiesIntoThePlanSettings() {
        properties.setAsOf(PROPERTY_AS_OF);
        LoaderProperties.Planning planning = properties.getPlanning();
        planning.setRequestTimeFraction(0.25);
        planning.setMatchTolerance(Duration.ofSeconds(7));
        planning.setReconfigureWindow(Duration.ofSeconds(90));
        planning.setSettlePeriod(Duration.ofMinutes(42));
        planning.setDuplicateCreationRow(false);
        planning.setIncludeWarnings(false);
        planning.setIncludeReconfiguration(false);

        PlanSettings settings = factory.create();

        assertThat(settings).isEqualTo(new PlanSettings(
            GAP_START, GAP_END, PROPERTY_AS_OF, 0.25, Duration.ofSeconds(7), Duration.ofSeconds(90),
            Duration.ofMinutes(42), false, false, false));
    }
}
