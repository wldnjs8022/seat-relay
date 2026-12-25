package com.seatrelay.relay;

import java.time.Duration;

/** 테스트와 실험에서 쓰는 답할 시간. 밤에도 세고, 알림이 늦어도 미뤄 주지 않는다. */
public final class Windows {

    private Windows() {
    }

    public static OfferWindow fixed(Duration length) {
        return sharing(length, length, 1);
    }

    /** 남은 시간을 {@code rounds}명이 나눈다. */
    public static OfferWindow sharing(Duration min, Duration max, int rounds) {
        return new OfferWindow(min, max, rounds, Night.NONE, Duration.ZERO);
    }
}
