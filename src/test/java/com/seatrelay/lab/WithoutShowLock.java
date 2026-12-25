package com.seatrelay.lab;

import com.seatrelay.relay.Candidate;
import com.seatrelay.relay.EmptySeats;
import com.seatrelay.relay.SeatBlock;
import com.seatrelay.relay.Waiting;
import com.seatrelay.store.JdbcRelayStore;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 공연 잠금 없이 같은 일을 하는 서비스. 겹치는 요청을 막는 방법은 {@link Way}에 따라 다르고, 테이블과 빈 좌석과 줄을 읽는 SQL은 이
 * 프로젝트와 같다. 규칙은 실험에서 쓰이는 것만 옮겼다. 알리지 못한 사람의 순번을 지키거나 제안을 두 번까지만 주는 규칙은 없다.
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

    private record Row(long id, long showId, int firstPosition, int lastPosition, Long waitingId, String status,
            OffsetDateTime expiresAt, OffsetDateTime now) {

        private boolean isOpen() {
            return status.equals("OFFERED") && expiresAt.isAfter(now);
        }
    }

    private final JdbcClient jdbc;
    private final JdbcRelayStore store;
    private final TransactionTemplate transaction;
    private final Way way;
    private final AtomicInteger retries = new AtomicInteger();

    WithoutShowLock(LabDatabase db, Way way) {
        this.jdbc = db.serviceJdbc;
        this.store = new JdbcRelayStore(jdbc);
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
                emptySeats(offer);
            }
            return offer.showId();
        });
    }

    @Override
    public void cancel(long ticketId, String userId) {
        changeThenOffer(() -> {
            Row ticket = read(ticketId);
            if (ticket.status().equals("CONFIRMED") && change(ticket, "CANCELLED", "ended_at")) {
                emptySeats(ticket);
            }
            return ticket.showId();
        });
    }

    @Override
    public void join(long showId, String userId, int partySize) {
        changeThenOffer(() -> {
            jdbc.sql("""
                            INSERT INTO waitings (show_id, user_id, party_size, status, joined_at)
                            VALUES (:showId, :userId, :partySize, 'WAITING', clock_timestamp())
                            """)
                    .param("showId", showId).param("userId", userId).param("partySize", partySize).update();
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
                    emptySeats(offer);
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
            while (inTransaction(() -> walkTheLine(showId))) {
                // 하나 제안하고 커밋한 뒤 다시 본다.
            }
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
                        SELECT id, show_id, first_position, last_position, waiting_id, status, expires_at,
                               clock_timestamp() AS now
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

    private void emptySeats(Row row) {
        jdbc.sql("UPDATE seats SET empty_since = :now WHERE show_id = :showId AND position BETWEEN :first AND :last")
                .param("now", row.now()).param("showId", row.showId())
                .param("first", row.firstPosition()).param("last", row.lastPosition()).update();
    }

    /**
     * 빈 좌석을 줄의 앞에서부터 나눠 준다. 공연 잠금이 없으면 그사이에도 남이 좌석을 비우고 줄을 서므로, 하나라도 나눠 줬으면 처음부터 다시 본다.
     * SERIALIZABLE은 다시 읽어도 처음에 본 그대로라서 한 번만 본다.
     */
    private boolean offerEmptySeats(long showId) {
        while (walkTheLine(showId) && way.isolation() == TransactionDefinition.ISOLATION_READ_COMMITTED) {
            // 다시 본다.
        }
        return true;
    }

    /** @return 나눠 줬거나, 고른 것을 남이 먼저 가져갔으면 참 */
    private boolean walkTheLine(long showId) {
        boolean lookAgain = false;
        EmptySeats empty = new EmptySeats(findEmptySeats(showId));
        long after = 0;
        // 이 구현처럼, 빈 좌석이 없으면 줄을 읽지 않는다. 읽으면 SERIALIZABLE에서 등록끼리도 부딪친다.
        while (empty.longestRun() > 0) {
            // 한 명씩 읽는다. 미리 읽어 두면 READ COMMITTED는 그사이에 바뀐 것을 모르고, SERIALIZABLE은 읽은 만큼 더 부딪친다.
            List<Candidate> next = store.findInLine(showId, Math.min(empty.longestRun(), 4), after, 1);
            if (next.isEmpty()) {
                break;
            }
            Waiting waiting = next.getFirst().waiting();
            Optional<SeatBlock> seats = empty.blockFor(next.getFirst());
            if (seats.isPresent() && lock(waiting, seats.get())) {
                offer(waiting, seats.get());
                if (way.twoTransactions()) {
                    // 여러 사람의 행을 쥔 채 다음 사람을 찾으면 그런 트랜잭션끼리 서로를 기다린다. 어차피 나눠 커밋하니 제안마다 커밋한다.
                    return true;
                }
                empty.take(seats.get());
                lookAgain = true;
            } else if (seats.isPresent() && way.rowLock() == RowLock.WAIT) {
                return true;
            }
            after = waiting.id();
        }
        return lookAgain;
    }

    /** SKIP LOCKED는 좌석을 먼저 잠그고 사람을 잠근다. 남이 잠근 좌석은 없는 것으로 친다. */
    private NavigableMap<Integer, Instant> findEmptySeats(long showId) {
        if (way.rowLock() != RowLock.SKIP) {
            return store.findEmptySeats(showId);
        }
        NavigableMap<Integer, Instant> emptySince = new TreeMap<>();
        jdbc.sql("""
                        SELECT position, empty_since FROM seats WHERE show_id = :showId AND empty_since IS NOT NULL
                        FOR UPDATE SKIP LOCKED
                        """)
                .param("showId", showId)
                .query(rs -> {
                    emptySince.put(rs.getInt("position"), rs.getObject("empty_since", OffsetDateTime.class).toInstant());
                });
        return emptySince;
    }

    /**
     * 고른 사람과 좌석을 잠근다. 줄 사람이 정해진 다음에 잠그는 까닭은, 받지 못할 사람까지 잠그면 남들도 그 사람을 건너뛰기 때문이다. 기다리는
     * 잠금은 사람부터 건다. 좌석부터 걸면 서로를 기다리는 일이 잦다.
     *
     * @return 잠그고 보니 남이 벌써 가져갔으면 거짓
     */
    private boolean lock(Waiting waiting, SeatBlock seats) {
        return switch (way.rowLock()) {
            case NONE -> true;
            case SKIP -> lockPerson(waiting, "FOR UPDATE SKIP LOCKED");
            case WAIT -> lockPerson(waiting, "FOR UPDATE") && jdbc.sql("""
                            SELECT id FROM seats
                            WHERE show_id = :showId AND position BETWEEN :first AND :last AND empty_since IS NOT NULL
                            ORDER BY position
                            FOR UPDATE
                            """)
                    .param("showId", waiting.showId()).param("first", seats.first()).param("last", seats.last())
                    .query(Long.class).list().size() == seats.count();
        };
    }

    private boolean lockPerson(Waiting waiting, String how) {
        return jdbc.sql("SELECT id FROM waitings WHERE id = :id AND status = 'WAITING' " + how)
                .param("id", waiting.id()).query(Long.class).optional().isPresent();
    }

    private void offer(Waiting waiting, SeatBlock seats) {
        jdbc.sql("UPDATE seats SET empty_since = NULL WHERE show_id = :showId AND position BETWEEN :first AND :last")
                .param("showId", waiting.showId()).param("first", seats.first()).param("last", seats.last()).update();
        jdbc.sql("UPDATE waitings SET status = 'OFFERED', offers = offers + 1 WHERE id = :id")
                .param("id", waiting.id()).update();
        jdbc.sql("""
                        INSERT INTO assignments (show_id, first_position, seat_count, waiting_id, user_id, status, offered_at,
                                                 expires_at)
                        SELECT :showId, :first, :count, :waitingId, :userId, 'OFFERED', now, now + interval '10 minutes'
                        FROM (SELECT clock_timestamp() AS now) t
                        """)
                .param("showId", waiting.showId()).param("first", seats.first()).param("count", seats.count())
                .param("waitingId", waiting.id()).param("userId", waiting.userId()).update();
    }
}
