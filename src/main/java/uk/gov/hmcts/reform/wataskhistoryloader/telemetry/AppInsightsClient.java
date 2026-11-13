package uk.gov.hmcts.reform.wataskhistoryloader.telemetry;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/**
 * Runs Kusto queries against the App Insights query API.
 */
@Component
@Slf4j
public class AppInsightsClient {

    static final int MAX_ATTEMPTS = 3;
    private static final Duration DEFAULT_BACKOFF = Duration.ofSeconds(2);

    private final RestClient restClient;
    private final AppInsightsProperties properties;
    private final ObjectMapper objectMapper;
    private final Duration backoff;

    @Autowired
    public AppInsightsClient(RestClient.Builder restClientBuilder,
                             AppInsightsProperties properties,
                             ObjectMapper objectMapper) {
        this(restClientBuilder, properties, objectMapper, DEFAULT_BACKOFF);
    }

    /**
     * The backoff is a parameter so tests can retry without waiting.
     */
    AppInsightsClient(RestClient.Builder restClientBuilder,
                      AppInsightsProperties properties,
                      ObjectMapper objectMapper,
                      Duration backoff) {
        this.restClient = restClientBuilder.baseUrl(stripTrailingSlash(properties.getHost())).build();
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.backoff = backoff;
    }

    /**
     * Runs the query.
     *
     * @throws PartialResultException      when App Insights reports an error next to the rows
     * @throws AppInsightsQueryException   when it answers with a status that is not a success
     * @throws IllegalStateException       when no credentials are configured
     */
    public QueryResponse query(String kql) {
        Credential credential = credential();
        for (int attempt = 1; ; attempt++) {
            try {
                Reply reply = send(kql, credential);
                if (isRetryable(reply.status()) && attempt < MAX_ATTEMPTS) {
                    log.warn("App Insights answered HTTP {} (attempt {} of {}), retrying",
                             reply.status(), attempt, MAX_ATTEMPTS);
                    pause(attempt);
                    continue;
                }
                return toResponse(reply);
            } catch (ResourceAccessException e) {
                if (attempt >= MAX_ATTEMPTS) {
                    throw e;
                }
                log.warn("App Insights call failed (attempt {} of {}): {}", attempt, MAX_ATTEMPTS, e.getMessage());
                pause(attempt);
            }
        }
    }

    private Reply send(String kql, Credential credential) {
        return restClient.post()
            .uri("/{appId}/query", properties.getAppId())
            .header(credential.header(), credential.value())
            .contentType(MediaType.APPLICATION_JSON)
            .body(Map.of("query", kql))
            .exchange((request, response) -> new Reply(
                response.getStatusCode().value(),
                new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8)));
    }

    private QueryResponse toResponse(Reply reply) {
        if (reply.status() < 200 || reply.status() >= 300) {
            throw AppInsightsQueryException.of(reply.status(), reply.body());
        }
        QueryResponse response;
        try {
            response = objectMapper.readValue(reply.body(), QueryResponse.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("App Insights returned a body that is not a query result", e);
        }
        if (response.error() != null) {
            throw new PartialResultException("App Insights reported an error with the result: " + response.error());
        }
        return response;
    }

    private Credential credential() {
        if (hasText(properties.getApiKey())) {
            return new Credential("x-api-key", properties.getApiKey());
        }
        if (hasText(properties.getBearerToken())) {
            return new Credential(HttpHeaders.AUTHORIZATION, "Bearer " + properties.getBearerToken());
        }
        throw new IllegalStateException(
            "No App Insights credentials: set azure.application-insights.api-key (APP_INSIGHTS_API_KEY) "
                + "or azure.application-insights.bearer-token (APP_INSIGHTS_BEARER_TOKEN)");
    }

    private void pause(int attempt) {
        if (backoff.isZero()) {
            return;
        }
        try {
            Thread.sleep(backoff.multipliedBy(attempt).toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting to retry an App Insights query", e);
        }
    }

    private static boolean isRetryable(int status) {
        return status == 429 || status >= 500;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String stripTrailingSlash(String host) {
        return host != null && host.endsWith("/") ? host.substring(0, host.length() - 1) : host;
    }

    private record Credential(String header, String value) {
    }

    private record Reply(int status, String body) {
    }
}
