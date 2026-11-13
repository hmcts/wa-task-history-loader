package uk.gov.hmcts.reform.wataskhistoryloader.telemetry;

/**
 * App Insights answered 200 but reported an error, so the rows it returned are incomplete.
 */
public class PartialResultException extends RuntimeException {

    public PartialResultException(String message) {
        super(message);
    }
}
