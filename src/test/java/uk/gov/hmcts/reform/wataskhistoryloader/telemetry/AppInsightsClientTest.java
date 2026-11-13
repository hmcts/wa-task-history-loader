package uk.gov.hmcts.reform.wataskhistoryloader.telemetry;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;
import static org.springframework.http.HttpStatus.TOO_MANY_REQUESTS;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AppInsightsClientTest {

    private static final String URL = "https://insights.test/v1/apps/app-1/query";
    private static final String OK_BODY = """
        {"tables":[{"name":"PrimaryResult","columns":[{"name":"kind","type":"string"}],"rows":[["claim"]]}],
         "unknown":true}""";

    private final AppInsightsProperties properties = new AppInsightsProperties();
    private MockRestServiceServer server;
    private AppInsightsClient client;

    @BeforeEach
    void setUp() {
        properties.setHost("https://insights.test/v1/apps/");
        properties.setAppId("app-1");
        properties.setApiKey("secret-key");
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        client = new AppInsightsClient(builder, properties, new ObjectMapper(), Duration.ZERO);
    }

    @Test
    void posts_the_query_as_json_and_parses_the_tables() {
        server.expect(requestTo(URL))
            .andExpect(method(HttpMethod.POST))
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(content().json("{\"query\":\"traces | take 1\"}"))
            .andRespond(withSuccess(OK_BODY, MediaType.APPLICATION_JSON));

        QueryResponse response = client.query("traces | take 1");

        assertThat(response.primaryTable()).isEqualTo(new Table(
            "PrimaryResult", List.of(new Table.Column("kind", "string")), List.of(List.of("claim"))));
        server.verify();
    }

    @Test
    void sends_the_api_key_header_when_an_api_key_is_set() {
        properties.setBearerToken("token");
        server.expect(requestTo(URL))
            .andExpect(header("x-api-key", "secret-key"))
            .andExpect(headerDoesNotExist("Authorization"))
            .andRespond(withSuccess(OK_BODY, MediaType.APPLICATION_JSON));

        client.query("q");

        server.verify();
    }

    @Test
    void sends_a_bearer_token_when_there_is_no_api_key() {
        properties.setApiKey(" ");
        properties.setBearerToken("token");
        server.expect(requestTo(URL))
            .andExpect(header("Authorization", "Bearer token"))
            .andExpect(headerDoesNotExist("x-api-key"))
            .andRespond(withSuccess(OK_BODY, MediaType.APPLICATION_JSON));

        client.query("q");

        server.verify();
    }

    @Test
    void refuses_to_call_without_any_credentials() {
        properties.setApiKey(null);
        properties.setBearerToken("");

        assertThatThrownBy(() -> client.query("q"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("No App Insights credentials")
            .hasMessageContaining("APP_INSIGHTS_API_KEY");
        server.verify();
    }

    @Test
    void an_error_next_to_the_rows_is_a_partial_result() {
        server.expect(requestTo(URL)).andRespond(withSuccess("""
            {"tables":[{"name":"PrimaryResult","columns":[],"rows":[]}],
             "error":{"code":"PartialError","message":"query was cut"}}""", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.query("q"))
            .isInstanceOf(PartialResultException.class)
            .hasMessageContaining("PartialError");
    }

    @Test
    void client_error_is_not_retried_and_keeps_the_status_and_the_start_of_the_body() {
        String longBody = "x".repeat(600);
        server.expect(requestTo(URL)).andRespond(withStatus(BAD_REQUEST).body(longBody));

        assertThatThrownBy(() -> client.query("q"))
            .isInstanceOfSatisfying(AppInsightsQueryException.class, e -> {
                assertThat(e.getStatusCode()).isEqualTo(400);
                assertThat(e.getBody()).isEqualTo("x".repeat(500));
            });
        server.verify();
    }

    @Test
    void retries_a_server_error_and_returns_the_later_success() {
        server.expect(requestTo(URL)).andRespond(withStatus(SERVICE_UNAVAILABLE));
        server.expect(requestTo(URL)).andRespond(withSuccess(OK_BODY, MediaType.APPLICATION_JSON));

        QueryResponse response = client.query("q");

        assertThat(response.primaryTable().rows()).containsExactly(List.of("claim"));
        server.verify();
    }

    @Test
    void retries_throttling() {
        server.expect(requestTo(URL)).andRespond(withStatus(TOO_MANY_REQUESTS));
        server.expect(requestTo(URL)).andRespond(withSuccess(OK_BODY, MediaType.APPLICATION_JSON));

        client.query("q");

        server.verify();
    }

    @Test
    void retries_an_io_error() {
        server.expect(requestTo(URL)).andRespond(request -> {
            throw new IOException("connection reset");
        });
        server.expect(requestTo(URL)).andRespond(withSuccess(OK_BODY, MediaType.APPLICATION_JSON));

        client.query("q");

        server.verify();
    }

    @Test
    void gives_up_after_three_server_errors() {
        server.expect(requestTo(URL)).andRespond(withStatus(SERVICE_UNAVAILABLE));
        server.expect(requestTo(URL)).andRespond(withStatus(SERVICE_UNAVAILABLE));
        server.expect(requestTo(URL)).andRespond(withStatus(SERVICE_UNAVAILABLE).body("down"));

        assertThatThrownBy(() -> client.query("q"))
            .isInstanceOfSatisfying(AppInsightsQueryException.class, e -> {
                assertThat(e.getStatusCode()).isEqualTo(503);
                assertThat(e.getBody()).isEqualTo("down");
            });
        server.verify();
    }

    @Test
    void gives_up_after_three_io_errors() {
        for (int i = 0; i < 3; i++) {
            server.expect(requestTo(URL)).andRespond(request -> {
                throw new IOException("connection reset");
            });
        }

        assertThatThrownBy(() -> client.query("q")).isInstanceOf(ResourceAccessException.class);
        server.verify();
    }
}
