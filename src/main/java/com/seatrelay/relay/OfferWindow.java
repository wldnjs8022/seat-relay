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
 *
 * <p>{@code night}에는 시간을 세지 않는다. 자는 사람은 답할 수 없다. 밤에 온 사람에게 맞춰 {@code max}를 늘리면 낮에도 좌석이 그만큼 오래 묶인다.
 *
 * <p>답할 시간은 알린 때부터 센다. 다만 제안하고 {@code noticeGrace}가 지나면 알리지 못했어도 센다. 끝없이 기다리면 끝내 알릴 수 없는 사람의 좌석이
 * 공연 마감까지 묶인다. 이 값들을 고른 까닭은 docs/adr/0002-offer-window.md와 docs/adr/0004-count-from-notice.md에 있다.
 */
public record OfferWindow(Duration min, Duration max, int rounds, Night night, Duration noticeGrace) {

    public OfferWindow {
        if (min.isNegative() || min.isZero() || min.compareTo(max) > 0) {
            throw new IllegalArgumentException("offer window needs 0 < min <= max: " + min + ", " + max);
        }
        if (rounds < 1) {
            throw new IllegalArgumentException("rounds must be at least 1: " + rounds);
        }
        if (noticeGrace.isNegative()) {
            throw new IllegalArgumentException("notice grace must not be negative: " + noticeGrace);
        }
    }

    /** 지금 제안하면 언제까지 답해야 하는가. 남은 시간이 {@code min}보다 짧으면 제안하지 않으므로 빈 값이다. */
    public Optional<Instant> expiresAt(Instant now, Instant closeAt) {
        // 밤을 빼면 min도 남지 않을 때는 밤에도 센다. 그러지 않으면 밤에 마감하는 공연에서 자정 뒤에 나온 취소표를 아무에게도 주지 못한다.
        return expiresAt(now, closeAt, night).or(() -> expiresAt(now, closeAt, Night.NONE));
    }

    private Optional<Instant> expiresAt(Instant now, Instant closeAt, Night night) {
        long left = night.awake(now, closeAt).toNanos();
        // 남은 시간이 min의 2.5배면 셋이 아니라 둘이 나눈다. min씩 떼어 주면 끝에 아무에게도 못 줄 자투리가 남는다.
        long people = Math.min(rounds, left / min.toNanos());
        if (people == 0) {
            return Optional.empty();
        }
        Duration window = Duration.ofNanos(Math.min(left / people, max.toNanos()));
        // DB의 timestamptz는 마이크로초까지라서 여기서 맞춰 둔다.
        return Optional.of(night.after(now, window).truncatedTo(ChronoUnit.MICROS));
    }

    /**
     * 지금 알린다면 언제까지 답해야 하는가. 제안할 때는 곧바로 알린다고 보고 마감을 정했으므로, 알림이 늦었으면 지금 제안했다면 정했을 마감으로 미룬다.
     * 당기는 일은 없다. 그래야 먼저 나간 알림에 적힌 마감까지는 답할 수 있다.
     *
     * <p>조금({@code min}의 4분의 1까지) 미뤄질 때는 그대로 둔다. 보내던 서버가 죽어 몇 초 뒤에 다시 보내는 알림은 먼저 것과 내용이 같아야 통신사가 거를
     * 수 있다.
     *
     * @param expiresAt 지금 적혀 있는 마감
     */
    public Instant whenTold(Instant offeredAt, Instant expiresAt, Instant now, Instant closeAt) {
        Instant graceEnds = offeredAt.plus(noticeGrace);
        return expiresAt(now.isBefore(graceEnds) ? now : graceEnds, closeAt)
                .filter(later -> later.isAfter(expiresAt.plus(min.dividedBy(4)))).orElse(expiresAt);
    }

    /** 알린 때부터 마감까지 적어도 이만큼은 있어야 한다. 몇 초 남기고 알린 다음 답하지 않았다고 줄에서 빼면 안 된다. 시계로 잰 시간이라 밤도 센다. */
    public Duration leastToAnswer() {
        return min.dividedBy(2);
    }
}
