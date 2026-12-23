package com.seatrelay.relay;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

/**
 * 한 사람에게 답할 시간을 얼마나 줄지 정한다.
 *
 * <p>남은 시간을 {@code rounds}로 나눈 만큼 주되 {@code min}보다 짧게도 {@code max}보다 길게도 주지 않는다. 마감이 가까울수록
 * 짧아져서 좌석이 마감 전에 여러 사람을 거칠 수 있다. {@code rounds}가 1이면 늘 {@code max}인 고정 시간이다.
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
        Duration share = left.dividedBy(rounds);
        Duration window = share.compareTo(min) < 0 ? min : share.compareTo(max) > 0 ? max : share;
        // DB의 timestamptz는 마이크로초까지라서 여기서 맞춰 둔다.
        return Optional.of(now.plus(window).truncatedTo(ChronoUnit.MICROS));
    }
}
