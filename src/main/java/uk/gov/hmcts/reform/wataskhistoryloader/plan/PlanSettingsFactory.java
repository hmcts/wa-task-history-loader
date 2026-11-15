package uk.gov.hmcts.reform.wataskhistoryloader.plan;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlanSettings;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.SettingRepository;

import java.time.LocalDateTime;

/**
 * Resolves the window a run works with, and refuses to continue when the operator has not given it.
 */
@Component
@RequiredArgsConstructor
public class PlanSettingsFactory {

    private final LoaderProperties properties;
    private final SettingRepository settingRepository;

    public PlanSettings create() {
        LocalDateTime gapStart = properties.getGapStart();
        LocalDateTime gapEnd = properties.getGapEnd();

        if (gapStart == null || gapEnd == null) {
            throw new IllegalStateException(
                "Set history-loader.gap-start and history-loader.gap-end (UTC, e.g. 2026-11-05T09:12:44).");
        }

        if (!gapEnd.isAfter(gapStart)) {
            throw new IllegalStateException("history-loader.gap-end must be after history-loader.gap-start.");
        }

        LocalDateTime asOf = properties.getAsOf() != null
            ? properties.getAsOf()
            : settingRepository.findAsOf().orElseThrow(() -> new IllegalStateException(
                "The moment the primary was read is not known. Run the SNAPSHOT command first"
                    + " (or set history-loader.as-of for a back-test)."));

        if (asOf.isBefore(gapEnd)) {
            throw new IllegalStateException("The primary was read at " + asOf + ", before the gap ended at "
                                                + gapEnd + ". Check history-loader.gap-end.");
        }

        LoaderProperties.Planning planning = properties.getPlanning();

        return new PlanSettings(gapStart, gapEnd, asOf,
                                planning.getRequestTimeFraction(), planning.getMatchTolerance(),
                                planning.getReconfigureWindow(), planning.getSettlePeriod(),
                                planning.isDuplicateCreationRow(), planning.isIncludeWarnings(),
                                planning.isIncludeReconfiguration());
    }
}
