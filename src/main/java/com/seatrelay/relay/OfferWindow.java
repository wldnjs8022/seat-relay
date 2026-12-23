package com.seatrelay.relay;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

/**
 * 한 사람에게 답할 시간을 얼마나 줄지 정한다.
 *
 * <p>남은 시간을 {@code rounds}명이 똑같이 나눠 가진다고 보고 한 사람 몫을 준다. 마감이 가까울수록 짧아져서 좌석이 마감 전에 여러
 * 사람을 거칠 수 있다. 몫은 {@code max}를 넘지 않고, {@code min}보다 짧아질 것 같으면 나누는 사람 수를 줄인다. {@code rounds}가
 * 1이면 {@code max}로 고정이되, 공연 마감이 그보다 가까우면 마감까지다.
 */
public record OfferWindow(Duration min, Duration max, int rounds) {

    public OfferWindow {
        if (min.isNegative() || min.isZero() || min.compareTo(max) > 0) {
            throw new IllegalArgumentException("offer window needs 0 < min <= max: " + min + ", " + max);
        }
        if (rounds < 1) {
            throw new IllegalArgumentException("rounds must be at least 1: " + rounds);
        }
    }

    /** 지금 제안하면 언제까지 답해야 하는가. 남은 시간이 {@code min}보다 짧으면 제안하지 않으므로 빈 값이다. */
    public Optional<Instant> expiresAt(Instant now, Instant closeAt) {
        Duration left = Duration.between(now, closeAt);
        if (left.compareTo(min) < 0) {
            return Optional.empty();
        }
        // 남은 시간이 min의 2.5배면 셋이 아니라 둘이 나눈다. min씩 떼어 주면 끝에 아무에게도 못 줄 자투리가 남는다.
        long people = Math.min(rounds, left.dividedBy(min));
        Duration share = left.dividedBy(people);
        Duration window = share.compareTo(max) > 0 ? max : share;
        // DB의 timestamptz는 마이크로초까지라서 여기서 맞춰 둔다.
        return Optional.of(now.plus(window).truncatedTo(ChronoUnit.MICROS));
    }
}
