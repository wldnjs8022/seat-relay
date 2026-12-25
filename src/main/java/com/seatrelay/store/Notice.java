package com.seatrelay.store;

import java.time.Instant;
import java.util.List;

/**
 * 제안을 받은 사람에게 보내는 알림.
 *
 * @param until 답할 수 있는 마지막 때
 */
public record Notice(long offerId, long showId, String to, List<String> seats, Instant until) {

    /** 다시 보내도 같은 번호다. 통신사가 이것으로 겹친 알림을 거른다. 번호가 같으면 내용도 같아야 하므로, 바뀔 수 있는 마감도 넣는다. */
    public String key() {
        return offerId + "-" + until;
    }
}
