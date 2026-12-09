package uk.gov.hmcts.reform.wataskhistoryloader.check;

import java.time.LocalDateTime;

/**
 * The time replication was down, in UTC: from the last change the replica received before it stopped, to the
 * time it receives changes again. What the primary changed in between never reached the replica.
 */
record Gap(LocalDateTime start, LocalDateTime end) {

    Gap {
        if (start == null || end == null || !end.isAfter(start)) {
            throw new IllegalStateException("Set history-loader.gap-start and history-loader.gap-end (UTC, e.g."
                + " 2026-11-05T09:12:44), the end after the start.");
        }
    }

    boolean contains(LocalDateTime time) {
        return time != null && !time.isBefore(start) && time.isBefore(end);
    }
}
