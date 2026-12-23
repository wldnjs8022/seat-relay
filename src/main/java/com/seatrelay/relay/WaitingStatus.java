package com.seatrelay.relay;

/** 대기 하나의 상태. 전이는 docs/design.md의 "상태"에 있다. */
public enum WaitingStatus {
    /** 줄에 서 있다. */
    WAITING,
    /** 좌석을 제안받고 답할 차례다. */
    OFFERED,
    /** 제안을 수락해 좌석을 얻었다. */
    SEATED,
    /** 시간 안에 답이 없어 줄에서 빠졌다. */
    LAPSED,
    /** 스스로 나갔거나, 마지막 제안을 거절했다. */
    LEFT;

    /** 아직 줄에 있는가. 한 사람은 한 공연에 살아 있는 대기를 하나만 가진다. */
    public boolean isLive() {
        return this == WAITING || this == OFFERED;
    }
}
