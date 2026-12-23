package com.seatrelay.relay;

import java.time.Instant;

/** 공연 회차. {@code offersCloseAt} 뒤에는 취소표를 제안하지 않는다. */
public record Show(long id, String title, Instant offersCloseAt) {
}
