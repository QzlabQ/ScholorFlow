package org.scholarflow.worker.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.scholarflow.collection.infrastructure.RetryAfter;

class RetryAfterTest {
    private static final Instant NOW = Instant.parse("2026-12-26T08:00:00Z");

    @Test
    void supportsSecondsAndHttpDatesWithControlledTime() {
        assertThat(RetryAfter.parse("90", NOW)).contains(NOW.plusSeconds(90));
        assertThat(RetryAfter.parse("Sat, 26 Dec 2026 08:01:30 GMT", NOW))
                .contains(NOW.plusSeconds(90));
        assertThat(RetryAfter.parse("Sat, 26 Dec 2026 07:59:00 GMT", NOW)).contains(NOW);
    }

    @Test
    void ignoresInvalidRetryAfterWithoutStoppingTheRetry() {
        assertThat(RetryAfter.parse("-10", NOW)).isEmpty();
        assertThat(RetryAfter.parse("not-a-date", NOW)).isEmpty();
        assertThat(RetryAfter.parse("999999999999999999999999", NOW)).isEmpty();
        assertThat(RetryAfter.parse(Long.toString(Long.MAX_VALUE), NOW)).isEmpty();
        assertThat(RetryAfter.parse("10000000000000", NOW)).isEmpty();
    }
}
