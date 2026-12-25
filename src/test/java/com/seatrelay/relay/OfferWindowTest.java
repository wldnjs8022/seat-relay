package com.seatrelay.relay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Optional;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

class OfferWindowTest {

    private static final Instant CLOSE = Instant.parse("2026-12-24T19:00:00Z");
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final String EVE = "2026-12-24T";

    private final OfferWindow window = Windows.sharing(Duration.ofMinutes(1), Duration.ofMinutes(5), 6);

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
        OfferWindow fixed = Windows.sharing(Duration.ofMinutes(1), Duration.ofMinutes(5), 1);

        assertThat(fixed.expiresAt(CLOSE.minusSeconds(3600), CLOSE)).contains(CLOSE.minusSeconds(3300));
        assertThat(fixed.expiresAt(CLOSE.minusSeconds(180), CLOSE)).contains(CLOSE);
    }

    /** 공연 마감은 서울 18시다. 밤은 자정부터 8시까지다. */
    @Test
    void theNightDoesNotCount() {
        OfferWindow window = upToAnHour(night("00:00", "08:00"));

        assertThat(deadline(window, "2026-12-23T22:30", "2026-12-24T18:00")).isEqualTo("2026-12-23T23:30");
        // 자정에 딱 맞게 끝나면 아침까지 끌지 않는다.
        assertThat(deadline(window, "2026-12-23T23:00", "2026-12-24T18:00")).isEqualTo("2026-12-24T00:00");
        assertThat(deadline(window, "2026-12-23T23:50", "2026-12-24T18:00")).isEqualTo("2026-12-24T08:50");
        assertThat(deadline(window, "2026-12-24T03:00", "2026-12-24T18:00")).isEqualTo("2026-12-24T09:00");
        assertThat(deadline(window, "2026-12-24T17:00", "2026-12-24T18:00")).isEqualTo("2026-12-24T17:30");
        // 마감이 아침 9시면 밤에 나온 좌석은 한 시간을 둘이 나눈다.
        assertThat(deadline(window, "2026-12-24T03:00", "2026-12-24T09:00")).isEqualTo("2026-12-24T08:30");
    }

    @Test
    void theNightMayStartBeforeMidnight() {
        OfferWindow window = upToAnHour(night("22:00", "07:00"));

        assertThat(deadline(window, "2026-12-23T21:30", "2026-12-24T18:00")).isEqualTo("2026-12-24T07:30");
        assertThat(deadline(window, "2026-12-23T23:00", "2026-12-24T18:00")).isEqualTo("2026-12-24T08:00");
        assertThat(deadline(window, "2026-12-24T03:00", "2026-12-24T18:00")).isEqualTo("2026-12-24T08:00");
    }

    /** 공연 마감이 밤이다. 자정이 지나면 세지 않는 시간만 남는다. */
    @Test
    void whenOnlyTheNightIsLeftItCounts() {
        OfferWindow window = upToAnHour(night("00:00", "08:00"));

        assertThat(deadline(window, "2026-12-24T00:30", "2026-12-24T01:30")).isEqualTo("2026-12-24T01:00");
        assertThat(deadline(window, "2026-12-23T23:59", "2026-12-24T01:59")).isEqualTo("2026-12-24T00:59");
    }

    /** 마감이 언제든, 지금이 언제든 제안하면 최소는 주고 공연 마감을 넘기지 않는다. 줄 시간이 있는데 제안하지 않는 일도 없다. */
    @Test
    void whateverTheTimeADeadlineIsNeitherTooSoonNorAfterTheClose() {
        OfferWindow window = upToAnHour(night("22:00", "07:00"));
        SplittableRandom random = new SplittableRandom(1);
        for (int i = 0; i < 100_000; i++) {
            Instant now = CLOSE.minusSeconds(random.nextInt(86_400));
            Instant close = now.plusMillis(random.nextLong(Duration.ofDays(3).toMillis()));
            Optional<Instant> deadline = window.expiresAt(now, close);

            assertThat(deadline.isPresent()).isEqualTo(!close.isBefore(now.plus(window.min())));
            deadline.ifPresent(at -> assertThat(at).isBetween(now.plus(window.min()), close));
        }
    }

    @Test
    void impossibleSettingsAreRefused() {
        assertThatThrownBy(() -> Windows.sharing(Duration.ZERO, Duration.ofMinutes(5), 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Windows.sharing(Duration.ofMinutes(6), Duration.ofMinutes(5), 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Windows.sharing(Duration.ofMinutes(1), Duration.ofMinutes(5), 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OfferWindow(Duration.ofMinutes(1), Duration.ofMinutes(5), 1, Night.NONE,
                Duration.ofMinutes(-1))).isInstanceOf(IllegalArgumentException.class);
    }

    /** 17시에 한 제안이다. 공연 마감은 18시다. 알림은 5분까지 기다려 준다. */
    @Test
    void whoIsToldLateGetsTheLostTimeBackUpToTheGrace() {
        OfferWindow window = upToAnHour(Night.NONE);

        assertThat(whenTold(window, "17:00", "17:30", "17:00")).isEqualTo("17:30");
        assertThat(whenTold(window, "17:00", "17:30", "17:04")).isEqualTo("17:32");
        assertThat(whenTold(window, "17:00", "17:30", "17:05")).isEqualTo("17:32:30");
        assertThat(whenTold(window, "17:00", "17:30", "17:20")).isEqualTo("17:32:30");
    }

    /** 30초(최소 시간의 4분의 1)까지는 그대로 둔다. 먼저 미뤄 둔 마감에서도 마찬가지다. */
    @Test
    void aNoticeSentAgainShortlyAfterHasTheSameDeadline() {
        OfferWindow window = upToAnHour(Night.NONE);

        assertThat(whenTold(window, "17:00", "17:30", "17:01")).isEqualTo("17:30");
        assertThat(whenTold(window, "17:00", "17:30", "17:01:01")).isEqualTo("17:30:30.500");
        assertThat(whenTold(window, "17:00", "17:30:30.500", "17:02:01")).isEqualTo("17:30:30.500");
        assertThat(whenTold(window, "17:00", "17:30:30.500", "17:02:02")).isEqualTo("17:31:01");
    }

    @Test
    void nearTheCloseThereIsNoTimeToGiveBack() {
        OfferWindow window = upToAnHour(Night.NONE);

        assertThat(whenTold(window, "17:57", "18:00", "17:58")).isEqualTo("18:00");
        assertThat(whenTold(window, "17:57", "18:00", "17:59")).isEqualTo("18:00");
    }

    /** 기다려 주는 동안에 알린 사람에게는 최소 시간의 4분의 3은 남는다. 공연 마감이 그보다 가까울 때만 빼고. */
    @Test
    void wheneverSomeoneIsToldTheDeadlineIsNeverPulledAndLeavesTimeToAnswer() {
        OfferWindow window = upToAnHour(night("22:00", "07:00"));
        SplittableRandom random = new SplittableRandom(1);
        for (int i = 0; i < 100_000; i++) {
            Instant offeredAt = CLOSE.minusSeconds(random.nextInt(86_400));
            Instant close = offeredAt.plusMillis(random.nextLong(window.min().toMillis(), Duration.ofDays(2).toMillis()));
            Instant deadline = window.expiresAt(offeredAt, close).orElseThrow();
            Instant now = offeredAt;
            while (now.isBefore(deadline)) {
                Instant told = window.whenTold(offeredAt, deadline, now, close);
                assertThat(told).isBetween(deadline, close);
                if (!now.isAfter(offeredAt.plus(window.noticeGrace())) && !now.isAfter(close.minus(window.min()))) {
                    assertThat(told).isAfterOrEqualTo(now.plus(window.min().multipliedBy(3).dividedBy(4)));
                }
                deadline = told;
                now = now.plusMillis(random.nextInt(60_000));
            }
        }
    }

    private static OfferWindow upToAnHour(Night night) {
        return new OfferWindow(Duration.ofMinutes(2), Duration.ofHours(1), 2, night, Duration.ofMinutes(5));
    }

    /** 크리스마스 이브의 일이다. 공연 마감은 18시다. */
    private static String whenTold(OfferWindow window, String offered, String deadline, String now) {
        Instant told = window.whenTold(at(EVE + offered), at(EVE + deadline), at(EVE + now), at(EVE + "18:00"));
        return LocalTime.ofInstant(told, SEOUL).toString();
    }

    private static Night night(String from, String until) {
        return new Night(LocalTime.parse(from), LocalTime.parse(until), SEOUL);
    }

    private static String deadline(OfferWindow window, String now, String close) {
        Instant deadline = window.expiresAt(at(now), at(close)).orElseThrow();
        return LocalDateTime.ofInstant(deadline, SEOUL).toString();
    }

    private static Instant at(String seoul) {
        return LocalDateTime.parse(seoul).atZone(SEOUL).toInstant();
    }

    private Duration windowAt(Duration left) {
        Instant now = CLOSE.minus(left);
        return Duration.between(now, window.expiresAt(now, CLOSE).orElseThrow());
    }
}
