package com.seatrelay.service;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNoException;

import com.seatrelay.relay.OfferWindow;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class RelayPropertiesTest {

    /** 스위퍼가 뜸하면 서버가 멈춘 적이 없는데도 마감을 10초 넘게 지나 발견하는 제안이 생긴다. */
    @Test
    void aSweeperThatRunsTooSeldomIsRefused() {
        assertThatNoException().isThrownBy(() -> sweepingEvery(Duration.ofSeconds(5)));
        assertThatIllegalArgumentException().isThrownBy(() -> sweepingEvery(Duration.ofSeconds(6)))
                .withMessageContaining("relay.sweep-interval");
    }

    private static RelayProperties sweepingEvery(Duration interval) {
        return new RelayProperties(new OfferWindow(Duration.ofMinutes(2), Duration.ofHours(8), 2), 2, interval);
    }
}
