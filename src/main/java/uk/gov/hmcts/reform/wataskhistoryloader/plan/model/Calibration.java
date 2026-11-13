package uk.gov.hmcts.reform.wataskhistoryloader.plan.model;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;

/**
 * Facts learnt from intact history just before the gap.
 *
 * @param systemUsers   the user id Task Management itself writes, by history action
 * @param creationLag   typical delay between a task's created time and its first history row
 * @param completionLag typical delay between a task's Complete row and its Terminate row
 */
public record Calibration(Map<String, String> systemUsers, Duration creationLag, Duration completionLag) {

    public Optional<String> systemUser(String action) {
        return Optional.ofNullable(systemUsers.get(action));
    }
}
