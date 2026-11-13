package uk.gov.hmcts.reform.wataskhistoryloader.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

@Configuration
public class ClockConfiguration {

    /**
     * Every time this tool handles is UTC.
     */
    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
