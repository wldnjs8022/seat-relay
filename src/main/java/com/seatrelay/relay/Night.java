package com.seatrelay.relay;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;

/** 답할 시간을 세지 않는 밤. 날마다 {@code from}부터 {@code until} 전까지다. 자정을 넘어도 되고, 둘이 같으면 밤이 없다. */
public record Night(LocalTime from, LocalTime until, ZoneId zone) {

    public static final Night NONE = new Night(LocalTime.MIDNIGHT, LocalTime.MIDNIGHT, ZoneOffset.UTC);

    private record Span(Instant start, Instant end) {
    }

    /** {@code start}부터 {@code end}까지 밤을 빼고 센 시간. */
    public Duration awake(Instant start, Instant end) {
        if (isNever()) {
            return start.isBefore(end) ? Duration.between(start, end) : Duration.ZERO;
        }
        Duration awake = Duration.ZERO;
        Instant at = start;
        while (at.isBefore(end)) {
            Span night = firstEndingAfter(at);
            if (at.isBefore(night.start())) {
                awake = awake.plus(Duration.between(at, night.start().isBefore(end) ? night.start() : end));
            }
            at = night.end();
        }
        return awake;
    }

    /** {@code start}부터 밤을 빼고 세어 {@code length}가 지나는 가장 이른 때. */
    public Instant after(Instant start, Duration length) {
        if (isNever()) {
            return start.plus(length);
        }
        Instant at = start;
        Duration left = length;
        while (true) {
            Span night = firstEndingAfter(at);
            if (at.isBefore(night.start())) {
                Duration day = Duration.between(at, night.start());
                if (left.compareTo(day) <= 0) {
                    return at.plus(left);
                }
                left = left.minus(day);
            }
            at = night.end();
        }
    }

    private boolean isNever() {
        return from.equals(until);
    }

    /** {@code at}이 밤이면 그 밤이고, 아니면 다음 밤이다. */
    private Span firstEndingAfter(Instant at) {
        LocalDate morning = LocalDate.ofInstant(at, zone);
        if (!on(morning, until).isAfter(at)) {
            morning = morning.plusDays(1);
        }
        return new Span(on(from.isBefore(until) ? morning : morning.minusDays(1), from), on(morning, until));
    }

    private Instant on(LocalDate day, LocalTime time) {
        return day.atTime(time).atZone(zone).toInstant();
    }
}
