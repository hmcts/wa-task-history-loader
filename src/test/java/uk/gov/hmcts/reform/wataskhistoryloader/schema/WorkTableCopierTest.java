package uk.gov.hmcts.reform.wataskhistoryloader.schema;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class WorkTableCopierTest {

    private static final LocalDateTime WHOLE_SECOND = LocalDateTime.of(2026, 11, 4, 9, 0);

    @Test
    void rendersMicrosecondsInATimestampLiteral() {
        assertThat(WorkTableCopier.literal(LocalDateTime.of(2026, 11, 3, 14, 8, 0, 123_456_000)))
            .isEqualTo("'2026-11-03 14:08:00.123456'::timestamp");
    }

    @Test
    void padsWholeSecondsWithSixZeros() {
        assertThat(WorkTableCopier.literal(WHOLE_SECOND)).isEqualTo("'2026-11-04 09:00:00.000000'::timestamp");
    }

    @Test
    void dropsNanosecondsBelowAMicrosecond() {
        assertThat(WorkTableCopier.literal(WHOLE_SECOND.withNano(999_999_999)))
            .isEqualTo("'2026-11-04 09:00:00.999999'::timestamp");
    }
}
