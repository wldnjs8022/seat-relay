package com.seatrelay.relay;

import java.time.Instant;
import java.util.List;

/** 공연 하나의 모든 행. {@link RelayPromises}가 읽는다. */
public record RelaySnapshot(Show show, List<Seat> seats, List<Waiting> waitings, List<Assignment> assignments) {

    /**
     * @param position 좌석의 위치. 이어지면 붙은 좌석이다.
     * @param emptySince 주인이 있으면 null
     */
    public record Seat(int position, Instant emptySince) {
    }
}
