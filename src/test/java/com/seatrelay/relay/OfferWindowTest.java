package com.seatrelay.relay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class OfferWindowTest {

    private static final Instant CLOSE = Instant.parse("2026-12-24T19:00:00Z");

    private final OfferWindow window = new OfferWindow(Duration.ofMinutes(1), Duration.ofMinutes(5), 6);

    @Test
    void farFromTheCloseEveryoneGetsTheMaximum() {
        assertThat(windowAt(Duration.ofHours(10))).isEqualTo(Duration.ofMinutes(5));
        assertThat(windowAt(Duration.ofMinutes(30))).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void closeToTheEndTheWindowShrinksToAShareOfTheTimeLeft() {
        assertThat(windowAt(Duration.ofMinutes(18))).isEqualTo(Duration.ofMinutes(3));
        assertThat(windowAt(Duration.ofMinutes(12))).isEqualTo(Duration.ofMinutes(2));
    }

    @Test
    void whenAShareWouldFallBelowTheMinimumFewerPeopleShareAllOfTheTimeLeft() {
        assertThat(windowAt(Duration.ofSeconds(210))).isEqualTo(Duration.ofSeconds(70));
        assertThat(windowAt(Duration.ofSeconds(119))).isEqualTo(Duration.ofSeconds(119));
        assertThat(windowAt(Duration.ofMinutes(1))).isEqualTo(Duration.ofMinutes(1));
    }

    @Test
    void peopleWhoNeverAnswerUseUpTheTimeToTheVeryEndAndNobodyGetsLessThanTheMinimum() {
        for (int seconds = 60; seconds <= 3600; seconds++) {
            Instant now = CLOSE.minusSeconds(seconds);
            while (now.isBefore(CLOSE)) {
                Instant deadline = window.expiresAt(now, CLOSE).orElseThrow();
                assertThat(Duration.between(now, deadline)).isBetween(Duration.ofMinutes(1), Duration.ofMinutes(5));
                now = deadline;
            }
            assertThat(now).isEqualTo(CLOSE);
        }
    }

    @Test
    void withLessThanTheMinimumLeftThereIsNoOffer() {
        assertThat(window.expiresAt(CLOSE.minusSeconds(59), CLOSE)).isEmpty();
        assertThat(window.expiresAt(CLOSE, CLOSE)).isEmpty();
        assertThat(window.expiresAt(CLOSE.plusSeconds(1), CLOSE)).isEmpty();
    }

    @Test
    void oneRoundMeansAFixedWindowCutOffAtTheClose() {
        OfferWindow fixed = new OfferWindow(Duration.ofMinutes(1), Duration.ofMinutes(5), 1);

        assertThat(fixed.expiresAt(CLOSE.minusSeconds(3600), CLOSE)).contains(CLOSE.minusSeconds(3300));
        assertThat(fixed.expiresAt(CLOSE.minusSeconds(180), CLOSE)).contains(CLOSE);
    }

    @Test
    void impossibleSettingsAreRefused() {
        assertThatThrownBy(() -> new OfferWindow(Duration.ZERO, Duration.ofMinutes(5), 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OfferWindow(Duration.ofMinutes(6), Duration.ofMinutes(5), 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OfferWindow(Duration.ofMinutes(1), Duration.ofMinutes(5), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private Duration windowAt(Duration left) {
        Instant now = CLOSE.minus(left);
        return Duration.between(now, window.expiresAt(now, CLOSE).orElseThrow());
    }
}
