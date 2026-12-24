package com.seatrelay.relay;

import java.time.Instant;
import java.util.List;

/** 공연 하나의 모든 행. {@link RelayPromises}가 읽는다. */
public record RelaySnapshot(Show show, List<Seat> seats, List<Waiting> waitings, List<Assignment> assignments) {

    /** @param emptySince 주인이 있으면 null */
    public record Seat(long id, Instant emptySince) {
    }
}
