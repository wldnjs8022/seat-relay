package com.seatrelay.relay;

import java.time.Instant;

/**
 * 한 사람이 한 공연에 선 줄. {@code id}가 작을수록 앞이다.
 *
 * @param partySize 인원. 이만큼 붙은 좌석을 기다린다.
 * @param offers 지금까지 받은 제안의 수
 */
public record Waiting(long id, long showId, String userId, int partySize, WaitingStatus status, int offers, Instant joinedAt,
        Instant endedAt) {
}
