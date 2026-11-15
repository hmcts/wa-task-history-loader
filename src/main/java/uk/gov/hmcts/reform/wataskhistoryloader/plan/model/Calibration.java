package uk.gov.hmcts.reform.wataskhistoryloader.plan.model;

import java.util.Map;
import java.util.Optional;

/**
 * What the plan cannot read anywhere but in intact history just before the gap.
 *
 * @param systemUsers the user id Task Management itself writes, by history action
 */
public record Calibration(Map<String, String> systemUsers) {

    public Optional<String> systemUser(String action) {
        return Optional.ofNullable(systemUsers.get(action));
    }
}
