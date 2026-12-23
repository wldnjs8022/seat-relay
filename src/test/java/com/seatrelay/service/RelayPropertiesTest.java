package com.seatrelay.service;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNoException;

import com.seatrelay.relay.OfferWindow;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class RelayPropertiesTest {

    /** 스위퍼가 이보다 뜸하면 찾는 제안마다 서버가 멈췄던 것으로 보고 시간을 새로 주게 된다. */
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
