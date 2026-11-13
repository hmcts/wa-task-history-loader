package uk.gov.hmcts.reform.wataskhistoryloader.telemetry;

import lombok.Getter;

/**
 * App Insights refused a query or kept failing after retries.
 */
@Getter
public class AppInsightsQueryException extends RuntimeException {

    public static final int MAX_BODY_CHARS = 500;

    private final int statusCode;
    private final String body;

    public AppInsightsQueryException(int statusCode, String body) {
        super("App Insights query failed with HTTP " + statusCode + ": " + body);
        this.statusCode = statusCode;
        this.body = body;
    }

    public static AppInsightsQueryException of(int statusCode, String fullBody) {
        String text = fullBody == null ? "" : fullBody;
        return new AppInsightsQueryException(
            statusCode, text.length() > MAX_BODY_CHARS ? text.substring(0, MAX_BODY_CHARS) : text);
    }
}
