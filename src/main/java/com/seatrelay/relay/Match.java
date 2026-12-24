package com.seatrelay.relay;

/** 빈 좌석 하나와 그 좌석을 받을 수 있는 맨 앞 사람. */
public record Match(long seatId, Waiting waiting) {
}
