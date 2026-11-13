package uk.gov.hmcts.reform.wataskhistoryloader.plan.model;

import java.time.Duration;
import java.time.LocalDateTime;

/**
 * The time window and tolerances one plan run works with. All times are UTC.
 */
public record PlanSettings(LocalDateTime gapStart,
                           LocalDateTime gapEnd,
                           LocalDateTime asOf,
                           double requestTimeFraction,
                           Duration matchTolerance,
                           Duration reconfigureWindow,
                           Duration settlePeriod,
                           boolean duplicateCreationRow,
                           boolean includeWarnings,
                           boolean includeReconfiguration) {
}
