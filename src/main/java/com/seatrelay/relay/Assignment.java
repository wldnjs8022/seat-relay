package com.seatrelay.relay;

import java.time.Instant;

/**
 * 좌석 하나가 한 사람에게 간 기록. 처음 예매한 표도, 제안받은 취소표도 배정이다.
 *
 * @param waitingId 제안을 받은 대기. 처음 예매한 표면 null이다.
 * @param expiresAt 답할 수 있는 마감. 처음 예매한 표면 null이다.
 */
public record Assignment(long id, long showId, long seatId, Long waitingId, String userId, AssignmentStatus status,
        Instant offeredAt, Instant expiresAt, Instant confirmedAt, Instant endedAt) {
}
