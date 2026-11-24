package uk.gov.hmcts.reform.wataskhistoryloader.plan.model;

import java.util.Optional;

/**
 * What the plan cannot read anywhere but in intact history just before the gap.
 *
 * @param systemUserId the user id Task Management writes on the rows it makes itself (Configure, AutoAssign,
 *                     AddWarning, MarkForReconfigure), or null when the history held no Configure row
 */
public record Calibration(String systemUserId) {

    public Optional<String> systemUser() {
        return Optional.ofNullable(systemUserId);
    }
}
