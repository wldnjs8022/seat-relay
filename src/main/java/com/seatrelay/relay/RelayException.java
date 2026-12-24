package com.seatrelay.relay;

/** 규칙이 받아들이지 않은 요청. 아무것도 바꾸지 않고 던진다. */
public class RelayException extends RuntimeException {

    public enum Code {
        /** 없거나 남의 것이다. 둘을 구별해 알려 주지 않는다. */
        NOT_FOUND,
        /** 마감이 가까워 이제 줄을 서도 제안받을 수 없다. */
        SHOW_CLOSED,
        /** 이 공연장에서는 이만큼 나란히 앉을 수 없다. 줄에 세우면 끝없이 맨 앞에서 기다린다. */
        PARTY_TOO_LARGE,
        /** 답할 시간이 지났다. */
        OFFER_EXPIRED,
        /** 이미 다르게 답한 제안이다. */
        OFFER_ALREADY_ANSWERED,
        /** 확정된 예매가 아니라 취소할 수 없다. */
        NOT_CONFIRMED
    }

    private final Code code;

    public RelayException(Code code, String message) {
        super(message);
        this.code = code;
    }

    public Code code() {
        return code;
    }
}
