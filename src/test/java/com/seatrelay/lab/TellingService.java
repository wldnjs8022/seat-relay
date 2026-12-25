package com.seatrelay.lab;

import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.RelayStore;
import com.seatrelay.relay.Waiting;
import com.seatrelay.service.Carrier;
import com.seatrelay.service.RelayProperties;
import com.seatrelay.service.RelayService;
import com.seatrelay.store.Notice;
import com.seatrelay.store.ShowLock;
import com.seatrelay.store.ShowStore;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 제안을 만든 스레드가 커밋한 뒤 스스로 알리고 나서 답하는 서비스. 실험 7과 8의 비교 대상이다. 한 번 보내고 만다.
 *
 * <p>공연 잠금과 연결뿐 아니라 세마포어까지 놓은 뒤에 보낸다. 스프링의 {@code @TransactionalEventListener}로 보내면 그때까지 연결과 세마포어를
 * 쥐고 있어서, 통신사가 느릴 때 그 공연이 통째로 멈춘다. 그것은 이 저장소의 사정이지 이 방법의 흠이 아니다.
 */
class TellingService extends RelayService {

    /** 이 스레드가 커밋했고 아직 알리지 않은 제안. */
    static final ThreadLocal<List<Notice>> COMMITTED = ThreadLocal.withInitial(ArrayList::new);

    private final Carrier carrier;

    TellingService(RelayStore store, ShowStore shows, ShowLock lock, RelayProperties properties,
            PlatformTransactionManager transactions, Carrier carrier) {
        super(store, shows, lock, properties, transactions);
        this.carrier = carrier;
    }

    @Override
    public Waiting join(long showId, String userId, int partySize, String requestId) {
        return thenTell(() -> super.join(showId, userId, partySize, requestId));
    }

    @Override
    public Waiting leave(long waitingId, String userId) {
        return thenTell(() -> super.leave(waitingId, userId));
    }

    @Override
    public Assignment decline(long assignmentId, String userId) {
        return thenTell(() -> super.decline(assignmentId, userId));
    }

    @Override
    public Assignment cancel(long assignmentId, String userId) {
        return thenTell(() -> super.cancel(assignmentId, userId));
    }

    @Override
    public int expireOverdue(long showId, int limit) {
        return thenTell(() -> super.expireOverdue(showId, limit));
    }

    private <T> T thenTell(Supplier<T> work) {
        T answer = work.get();
        List<Notice> committed = COMMITTED.get();
        COMMITTED.remove();
        committed.forEach(notice -> TellingStore.tellOnce(carrier, notice));
        return answer;
    }
}
