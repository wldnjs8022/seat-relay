package com.seatrelay.service;

import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.RelayEngine;
import com.seatrelay.relay.RelayException;
import com.seatrelay.relay.RelayException.Code;
import com.seatrelay.relay.RelayStore;
import com.seatrelay.relay.Show;
import com.seatrelay.relay.Waiting;
import com.seatrelay.store.ShowLock;
import com.seatrelay.store.ShowStore;
import com.seatrelay.store.ShowStore.ShowAt;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.LongConsumer;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 규칙({@link RelayEngine})을 트랜잭션, 공연 잠금, DB 시각 안에서 돌린다.
 *
 * <p>순서가 중요하다. 문({@link ShowGate})을 지나고, 트랜잭션을 열고, 공연을 잠그고, 그 뒤에 시각과 상태를 읽는다. 잠그기 전에 읽은
 * 것은 쓰지 않는다. 배정과 대기의 공연 번호와 주인은 바뀌지 않으므로 먼저 읽어도 된다. 그래서 남의 것이면 줄을 세우지 않고 거절한다.
 */
@Service
public class RelayService {

    /** 문 앞에서 이만큼 기다려도 차례가 오지 않으면 503으로 답한다. 다른 제한 시간과 어떻게 맞물리는지는 application.yml에 있다. */
    static final Duration PATIENCE = Duration.ofSeconds(2);
    /** 문과 잠금을 두 번 지나는 등록이 모두 합쳐 기다리는 시간. 한 번 지나는 요청이 가장 오래 기다릴 때(문 2초, 잠금 2초)와 같다. */
    static final Duration JOIN_PATIENCE = Duration.ofSeconds(4);
    /** 스위퍼가 공연 하나의 잠금을 기다리는 시간. */
    static final Duration SWEEPER_PATIENCE = Duration.ofMillis(300);
    /** PostgreSQL이 lock_timeout이 지났다고 알리는 코드. */
    private static final String LOCK_NOT_AVAILABLE = "55P03";

    private final ShowGate gate = new ShowGate(PATIENCE);
    private final RelayEngine engine;
    private final RelayStore store;
    private final ShowStore shows;
    private final ShowLock lock;
    private final TransactionTemplate transaction;

    public RelayService(RelayStore store, ShowStore shows, ShowLock lock, RelayProperties properties,
            PlatformTransactionManager transactionManager) {
        this.engine = new RelayEngine(store, properties.offerWindow(), properties.maxOffers());
        this.store = store;
        this.shows = shows;
        this.lock = lock;
        this.transaction = new TransactionTemplate(transactionManager);
        // REPEATABLE READ면 잠금을 기다리기 전의 스냅숏으로 읽어서 앞사람이 커밋한 것을 못 본다.
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public Waiting join(long showId, String userId, int partySize, String requestId) {
        long start = System.nanoTime();
        Optional<Waiting> joined = gate.together(showId, () -> locked(showId, lock::shared,
                (show, now) -> engine.joinIfNothingFits(show, userId, partySize, requestId, now)));
        if (joined.isPresent()) {
            return joined.get();
        }
        // 줄에 세우는 것으로 끝나지 않으면 공유 잠금을 놓고 배타 잠금으로 처음부터 다시 한다. 쥔 채로 올리면 둘이 서로를 기다린다.
        // 이번에는 처음에 쓰고 남은 시간만 기다린다. 문 앞에서 반, 잠금 앞에서 반이다.
        long left = JOIN_PATIENCE.toNanos() - (System.nanoTime() - start);
        Duration half = Duration.ofNanos(Math.max(0, left) / 2);
        return gate.alone(showId, half, () -> locked(showId, id -> lock.exclusive(id, half),
                (show, now) -> engine.join(show, userId, partySize, requestId, now)));
    }

    public Waiting leave(long waitingId, String userId) {
        return alone(showOfWaiting(waitingId, userId), (show, now) -> engine.leave(show, waitingId, userId, now));
    }

    public Assignment accept(long assignmentId, String userId) {
        return alone(showOfAssignment(assignmentId, userId), (show, now) -> engine.accept(show, assignmentId, userId, now));
    }

    public Assignment decline(long assignmentId, String userId) {
        return alone(showOfAssignment(assignmentId, userId), (show, now) -> engine.decline(show, assignmentId, userId, now));
    }

    public Assignment cancel(long assignmentId, String userId) {
        return alone(showOfAssignment(assignmentId, userId), (show, now) -> engine.cancel(show, assignmentId, userId, now));
    }

    /**
     * 마감이 지난 제안을 {@code limit}개까지 만료하고 다음 사람에게 넘긴다. 처리한 수를 돌려준다.
     *
     * <p>스위퍼는 서버에 하나뿐이라 문을 지나지 않고, DB 잠금도 잠깐만 기다린다. 막힌 공연 하나를 기다리느라 다른 공연의 만료가 늦어지면
     * 안 된다.
     */
    public int expireOverdue(long showId, int limit) {
        return locked(showId, id -> lock.exclusive(id, SWEEPER_PATIENCE),
                (show, now) -> engine.expireOverdue(show, now, limit));
    }

    private <T> T alone(long showId, BiFunction<Show, Instant, T> work) {
        return gate.alone(showId, () -> locked(showId, lock::exclusive, work));
    }

    private <T> T locked(long showId, LongConsumer lockMode, BiFunction<Show, Instant, T> work) {
        try {
            return transaction.execute(status -> {
                lockMode.accept(showId);
                ShowAt at = shows.findWithDbTime(showId)
                        .orElseThrow(() -> new RelayException(Code.NOT_FOUND, "공연을 찾을 수 없습니다."));
                return work.apply(at.show(), at.now());
            });
        } catch (UncategorizedSQLException e) {
            // 공연 잠금을 기다리다, 또는 같은 사람의 등록 둘이 겹쳐 앞의 것이 끝나기를 기다리다 시간이 다 됐다. 스프링의 기본 번역기는
            // PostgreSQL의 코드표를 보지 않아서 이것을 잠금 실패로 옮겨 주지 않는다. 그대로 두면 503이 아니라 500으로 답하게 된다.
            if (LOCK_NOT_AVAILABLE.equals(e.getSQLException().getSQLState())) {
                throw new CannotAcquireLockException("Gave up waiting for a lock in show " + showId, e);
            }
            throw e;
        }
    }

    private long showOfWaiting(long waitingId, String userId) {
        return store.findWaiting(waitingId).filter(found -> found.userId().equals(userId)).map(Waiting::showId)
                .orElseThrow(() -> new RelayException(Code.NOT_FOUND, "대기를 찾을 수 없습니다."));
    }

    private long showOfAssignment(long assignmentId, String userId) {
        return store.findAssignment(assignmentId).filter(found -> found.userId().equals(userId)).map(Assignment::showId)
                .orElseThrow(() -> new RelayException(Code.NOT_FOUND, "제안이나 예매를 찾을 수 없습니다."));
    }
}
