package com.seatrelay.relay;

import java.time.Instant;

/**
 * 붙은 좌석 묶음 하나가 한 사람에게 간 기록. 처음 예매한 표도, 제안받은 취소표도 배정이다. 묶음은 통째로 제안하고, 통째로 답하고, 통째로 취소한다.
 *
 * @param waitingId 제안을 받은 대기. 처음 예매한 표면 null이다.
 * @param expiresAt 답할 수 있는 마감. 처음 예매한 표면 null이다.
 * @param notifiedAt 통신사가 알림을 받아 두었다는 답을 적은 때. 아직 알리지 못했으면 null이다.
 */
public record Assignment(long id, long showId, SeatBlock seats, Long waitingId, String userId, AssignmentStatus status,
        Instant offeredAt, Instant expiresAt, Instant notifiedAt, Instant confirmedAt, Instant endedAt) {
}
