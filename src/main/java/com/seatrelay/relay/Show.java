package com.seatrelay.relay;

import java.time.Instant;

/**
 * 공연 회차.
 *
 * @param offersCloseAt 이 뒤에는 취소표를 제안하지 않는다.
 * @param maxParty 함께 줄을 설 수 있는 가장 큰 인원. 이 공연장에서 나란히 앉을 수 있는 만큼이고, 많아도 4명이다.
 */
public record Show(long id, String title, Instant offersCloseAt, int maxParty) {
}
