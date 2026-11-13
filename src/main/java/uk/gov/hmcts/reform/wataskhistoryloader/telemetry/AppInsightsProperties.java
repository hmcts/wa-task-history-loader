package uk.gov.hmcts.reform.wataskhistoryloader.telemetry;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Where and how to query the App Insights resource that holds the Task Management telemetry.
 */
@Component
@ConfigurationProperties(prefix = "azure.application-insights")
@Data
public class AppInsightsProperties {

    private String host;
    private String appId;
    private String apiKey;
    private String bearerToken;
    private String roleName = "WA Task Management";

    /**
     * Length of the time slice asked for in one query.
     */
    private Duration chunk = Duration.ofHours(1);

    /**
     * The query API silently stops at its own row limit, so a slice that returns this many rows is split.
     */
    private int maxRowsPerQuery = 400_000;

    /**
     * How long App Insights can take to show a record after it happened. A slice newer than this is not
     * loaded, because it would be marked complete while records are still arriving.
     */
    private Duration ingestionDelay = Duration.ofMinutes(10);
}
