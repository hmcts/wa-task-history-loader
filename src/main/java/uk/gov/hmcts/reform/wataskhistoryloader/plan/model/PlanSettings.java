package uk.gov.hmcts.reform.wataskhistoryloader.plan.model;

import java.time.Duration;
import java.time.LocalDateTime;

/**
 * The time window and tolerances one plan run works with. All times are UTC.
 *
 * @param matchTolerance how long after an App Insights record Task Management can still have stamped the
 *                       history row of the change that record reports
 */
public record PlanSettings(LocalDateTime gapStart,
                           LocalDateTime gapEnd,
                           LocalDateTime asOf,
                           Duration matchTolerance,
                           Duration settlePeriod,
                           boolean duplicateCreationRow,
                           boolean includeWarnings,
                           boolean includeReconfiguration) {
}
