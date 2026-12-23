package com.seatrelay.relay;

import java.time.Instant;

/**
 * 한 사람이 한 공연에 선 줄. {@code id}가 작을수록 앞이다.
 *
 * @param requestId 이 줄을 세운 요청의 번호. 부르는 쪽이 짓는다.
 * @param offers 지금까지 받은 제안의 수
 */
public record Waiting(long id, long showId, String userId, String requestId, WaitingStatus status, int offers,
        Instant joinedAt, Instant endedAt) {
}
