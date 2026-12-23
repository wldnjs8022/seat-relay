package com.seatrelay.relay;

/** 배정 하나의 상태. 전이는 docs/design.md의 "상태"에 있다. */
public enum AssignmentStatus {
    /** 제안했고 답을 기다린다. */
    OFFERED,
    /** 예매가 확정됐다. */
    CONFIRMED,
    /** 제안받은 사람이 거절했다. */
    DECLINED,
    /** 제안 시간이 지났다. */
    EXPIRED,
    /** 확정된 예매를 취소했다. */
    CANCELLED;

    /** 좌석을 쥐고 있는가. 좌석 하나에 이런 배정은 하나뿐이다. */
    public boolean holdsSeat() {
        return this == OFFERED || this == CONFIRMED;
    }
}
