package com.seatrelay.lab;

/**
 * 취소표를 다음 사람에게 넘기는 방법 하나로 도는 서버 한 대. {@link RaceLab}이 방법마다 서버 두세 대에 똑같이 겹치는 요청을 준다.
 */
interface Contender {

    /** 받아 주면 참, 규칙에 따라 거절하면 거짓. */
    boolean accept(long offerId, String userId);

    void decline(long offerId, String userId);

    void cancel(long ticketId, String userId);

    void join(long showId, String userId, int partySize);

    /** 마감이 지난 제안을 만료하고, 그 좌석을 받을 수 있는 맨 앞사람에게 제안한다. */
    void sweep(long showId);

    /** 다른 요청과 부딪쳐서 처음부터 다시 한 트랜잭션의 수. */
    default int retries() {
        return 0;
    }
}
