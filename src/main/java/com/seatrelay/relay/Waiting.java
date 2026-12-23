package com.seatrelay.relay;

import java.time.Instant;

/** 한 사람이 한 공연에 선 줄. {@code id}가 작을수록 앞이다. */
public record Waiting(long id, long showId, String userId, WaitingStatus status, Instant joinedAt, Instant endedAt) {
}
