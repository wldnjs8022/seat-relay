package com.seatrelay.lab;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 공연 잠금 없이 같은 일을 하는 서비스. 규칙과 테이블은 이 프로젝트와 같고, 겹치는 요청을 막는 방법만 {@link Way}에 따라 다르다.
 *
 * <p>좌석을 비우거나 줄을 바꾸는 요청은 모두 끝에 배정까지 한다. 그러니 한쪽이 먼저 커밋했다면 다른 쪽이 짝을 짓는다. 교착이나 직렬화
 * 실패로 되돌려진 트랜잭션은 처음부터 다시 한다. 상대를 일부러 허술하게 만들면 견주는 뜻이 없다.
 */
final class WithoutShowLock implements Contender {

    /** 다음 사람과 좌석을 고를 때 거는 행 잠금. */
    enum RowLock { NONE, WAIT, SKIP }

    /**
     * @param conditional 상태를 바꿀 때 지금 상태를 조건으로 단다. 아니면 읽어서 확인한 뒤 번호로만 고친다. JPA의 더티 체킹이 이 모양이다.
     * @param rowLock 다음 사람과 좌석을 고를 때 거는 행 잠금
     * @param twoTransactions 상태를 바꿔 커밋한 뒤, 다음 사람은 새 트랜잭션에서 고른다
     * @param isolation 격리 수준({@link TransactionDefinition}의 상수)
     */
    record Way(boolean conditional, RowLock rowLock, boolean twoTransactions, int isolation) {

        static Way readCommitted(boolean conditional, RowLock rowLock) {
            return new Way(conditional, rowLock, false, TransactionDefinition.ISOLATION_READ_COMMITTED);
        }
    }

    private record Row(long id, long showId, long seatId, Long waitingId, String status, OffsetDateTime expiresAt,
            OffsetDateTime now) {

        private boolean isOpen() {
            return status.equals("OFFERED") && expiresAt.isAfter(now);
        }
    }

    private record Pair(long showId, long seatId, long waitingId, String userId) {
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final Way way;
    private final AtomicInteger retries = new AtomicInteger();

    WithoutShowLock(LabDatabase db, Way way) {
        this.jdbc = db.serviceJdbc;
        this.way = way;
        this.transaction = new TransactionTemplate(db.serviceTransactions);
        this.transaction.setIsolationLevel(way.isolation());
    }

    @Override
    public boolean accept(long offerId, String userId) {
        return inTransaction(() -> {
            Row offer = read(offerId);
            if (!offer.isOpen() || !change(offer, "CONFIRMED", "confirmed_at")) {
                return false;
            }
            leaveLine(offer, "SEATED");
            return true;
        });
    }

    @Override
    public void decline(long offerId, String userId) {
        changeThenOffer(() -> {
            Row offer = read(offerId);
            if (offer.isOpen() && change(offer, "DECLINED", "ended_at")) {
                jdbc.sql("UPDATE waitings SET status = 'WAITING' WHERE id = :id").param("id", offer.waitingId()).update();
                emptySeat(offer);
            }
            return offer.showId();
        });
    }

    @Override
    public void cancel(long ticketId, String userId) {
        changeThenOffer(() -> {
            Row ticket = read(ticketId);
            if (ticket.status().equals("CONFIRMED") && change(ticket, "CANCELLED", "ended_at")) {
                emptySeat(ticket);
            }
            return ticket.showId();
        });
    }

    @Override
    public void join(long showId, String userId) {
        changeThenOffer(() -> {
            jdbc.sql("""
                            INSERT INTO waitings (show_id, user_id, status, joined_at)
                            VALUES (:showId, :userId, 'WAITING', clock_timestamp())
                            """)
                    .param("showId", showId).param("userId", userId).update();
            return showId;
        });
    }

    @Override
    public void sweep(long showId) {
        changeThenOffer(() -> {
            List<Long> overdue = jdbc.sql("""
                            SELECT id FROM assignments
                            WHERE show_id = :showId AND status = 'OFFERED' AND expires_at <= clock_timestamp()
                            """)
                    .param("showId", showId).query(Long.class).list();
            for (long offerId : overdue) {
                Row offer = read(offerId);
                if (offer.status().equals("OFFERED") && change(offer, "EXPIRED", "ended_at")) {
                    leaveLine(offer, "LAPSED");
                    emptySeat(offer);
                }
            }
            return showId;
        });
    }

    @Override
    public int retries() {
        return retries.get();
    }

    /** @param change 상태를 바꾸고 공연 번호를 돌려준다 */
    private void changeThenOffer(LongSupplier change) {
        if (way.twoTransactions()) {
            long showId = inTransaction(change::getAsLong);
            inTransaction(() -> offerEmptySeats(showId));
        } else {
            inTransaction(() -> offerEmptySeats(change.getAsLong()));
        }
    }

    private <T> T inTransaction(Supplier<T> work) {
        while (true) {
            try {
                return transaction.execute(tx -> work.get());
            } catch (PessimisticLockingFailureException e) {
                retries.incrementAndGet();
            }
        }
    }

    private Row read(long assignmentId) {
        return jdbc.sql("""
                        SELECT id, show_id, seat_id, waiting_id, status, expires_at, clock_timestamp() AS now
                        FROM assignments WHERE id = :id
                        """)
                .param("id", assignmentId).query(Row.class).single();
    }

    private boolean change(Row row, String status, String at) {
        return jdbc.sql("UPDATE assignments SET status = :status, " + at + " = :now WHERE id = :id"
                        + (way.conditional() ? " AND status = :before" : ""))
                .param("status", status).param("now", row.now()).param("id", row.id()).param("before", row.status())
                .update() == 1;
    }

    private void leaveLine(Row offer, String status) {
        jdbc.sql("UPDATE waitings SET status = :status, ended_at = :now WHERE id = :id")
                .param("status", status).param("now", offer.now()).param("id", offer.waitingId()).update();
    }

    private void emptySeat(Row row) {
        jdbc.sql("UPDATE seats SET empty_since = :now WHERE id = :id")
                .param("now", row.now()).param("id", row.seatId()).update();
    }

    private int offerEmptySeats(long showId) {
        int offered = 0;
        for (Optional<Pair> pair = nextPair(showId); pair.isPresent(); pair = nextPair(showId)) {
            offer(pair.get());
            offered++;
        }
        return offered;
    }

    /** 이 구현의 쿼리처럼, 빈 좌석이 없으면 줄을 읽지 않는다. 읽으면 SERIALIZABLE에서 등록끼리도 부딪쳐 재시도가 여덟 배로 는다. */
    private Optional<Pair> nextPair(long showId) {
        return way.rowLock() == RowLock.SKIP ? skipToNextPair(showId) : jdbc.sql("""
                        SELECT w.show_id, s.id AS seat_id, w.id AS waiting_id, w.user_id
                        FROM waitings w
                        JOIN seats s ON s.show_id = w.show_id AND s.empty_since IS NOT NULL
                        WHERE w.show_id = :showId AND w.status = 'WAITING'
                          AND NOT EXISTS (SELECT 1 FROM assignments a WHERE a.waiting_id = w.id AND a.seat_id = s.id)
                          AND EXISTS (SELECT 1 FROM seats WHERE show_id = :showId AND empty_since IS NOT NULL)
                        ORDER BY w.id, s.empty_since, s.id
                        LIMIT 1
                        """ + (way.rowLock() == RowLock.WAIT ? "FOR UPDATE OF w, s" : ""))
                .param("showId", showId).query(Pair.class).optional();
    }

    /**
     * 좌석을 먼저 잠그고 사람을 잠근다. 위의 문장에 SKIP LOCKED만 붙이면, 좌석이 이미 잠겨 있어서 버린 짝의 사람까지 잠근 채로 남아 남들도 그
     * 사람을 건너뛴다. 기다리는 잠금을 이 순서로 걸면 서로를 기다리는 일이 잦으므로 여기서만 쓴다.
     */
    private Optional<Pair> skipToNextPair(long showId) {
        List<Long> empty = jdbc.sql("""
                        SELECT id FROM seats WHERE show_id = :showId AND empty_since IS NOT NULL ORDER BY empty_since, id
                        """)
                .param("showId", showId).query(Long.class).list();
        for (long seatId : empty) {
            if (jdbc.sql("SELECT id FROM seats WHERE id = :id AND empty_since IS NOT NULL FOR UPDATE SKIP LOCKED")
                    .param("id", seatId).query(Long.class).optional().isEmpty()) {
                continue;
            }
            Optional<Pair> pair = jdbc.sql("""
                            SELECT w.show_id, CAST(:seatId AS bigint) AS seat_id, w.id AS waiting_id, w.user_id
                            FROM waitings w
                            WHERE w.show_id = :showId AND w.status = 'WAITING'
                              AND NOT EXISTS (SELECT 1 FROM assignments a WHERE a.waiting_id = w.id AND a.seat_id = :seatId)
                            ORDER BY w.id
                            LIMIT 1
                            FOR UPDATE OF w SKIP LOCKED
                            """)
                    .param("showId", showId).param("seatId", seatId).query(Pair.class).optional();
            if (pair.isPresent()) {
                return pair;
            }
        }
        return Optional.empty();
    }

    private void offer(Pair pair) {
        jdbc.sql("UPDATE seats SET empty_since = NULL WHERE id = :id").param("id", pair.seatId()).update();
        jdbc.sql("UPDATE waitings SET status = 'OFFERED' WHERE id = :id").param("id", pair.waitingId()).update();
        jdbc.sql("""
                        INSERT INTO assignments (show_id, seat_id, waiting_id, user_id, status, offered_at, expires_at)
                        SELECT :showId, :seatId, :waitingId, :userId, 'OFFERED', now, now + interval '10 minutes'
                        FROM (SELECT clock_timestamp() AS now) t
                        """)
                .param("showId", pair.showId()).param("seatId", pair.seatId()).param("waitingId", pair.waitingId())
                .param("userId", pair.userId()).update();
    }
}
