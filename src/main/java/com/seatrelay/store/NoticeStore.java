package com.seatrelay.store;

import com.seatrelay.relay.OfferWindow;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * 보낼 알림을 집고, 알렸다고 적는다. 답을 기다리는 제안 가운데 알렸다는 표시가 없는 것이 곧 보낼 알림이다. 그래서 커밋한 제안만 알리고, 커밋한
 * 제안은 빠뜨리지 않는다.
 *
 * <p>공연을 잠그지 않는다. 문장 하나하나가 트랜잭션이라서, 통신사를 기다리는 동안에는 연결도 행도 쥐고 있지 않다.
 */
@Repository
public class NoticeStore {

    /** 집은 서버가 이만큼 지나도록 알렸다고 적지 않으면 다른 서버가 다시 집는다. */
    public static final Duration LEASE = Duration.ofSeconds(5);
    /**
     * 집었던 알림을 같은 서버가 다시 집을 때는 다른 서버에게 이만큼 양보한다. 그러지 않으면 통신사가 저에게만 답하지 않는 서버가 같은 알림을 집고 실패하기를
     * 되풀이하고, 멀쩡한 서버에게는 차례가 잘 오지 않는다.
     */
    public static final Duration YIELDS = Duration.ofSeconds(1);

    /** @param until 지금 알린다면 답해야 하는 때 */
    private record Claimed(Notice notice, Instant until) {
    }

    private final JdbcClient jdbc;
    private final UUID me = UUID.randomUUID();

    public NoticeStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 보낼 때가 된 알림을 {@code limit}개까지 집는다. 알림이 늦었으면 마감도 미룬다. 여러 서버가 함께 불러도 같은 것을 집지 않는다. 수락이나 만료가 쥔
     * 행은 기다리지 않고 두고 간다. 마감이 얼마 남지 않은 제안은 집지 않는다.
     *
     * <p>한 번도 집지 않은 것을 먼저 집는다. 그런 것은 {@code notice_due_at}이 {@code offered_at}보다 늦지 않다. 한 번 집으면 늦어진다. 오래된
     * 것부터 집으면, 통신사가 답하지 않을 때 다시 보내는 것들이 자리를 다 차지해 새 제안이 뒤에서 기다린다.
     *
     * <p>마감 조건을 {@code expires_at > ...}로 쓰지 않는다. 그렇게 쓰면 PostgreSQL이 마감 인덱스를 골라, 이미 알린 제안까지 모두 읽을 때가 있다.
     * 통계가 낡으면 이렇게 써도 그럴 때가 있다.
     */
    public List<Notice> claim(int limit, OfferWindow window) {
        List<Claimed> claimed = jdbc.sql("""
                        WITH due AS (
                            SELECT id FROM assignments
                            WHERE status = 'OFFERED' AND notified_at IS NULL AND notice_due_at <= now()
                                AND expires_at - now() >= :least * interval '1 ms'
                                AND (notice_claimed_by IS DISTINCT FROM :me OR notice_due_at <= now() - :yields * interval '1 ms')
                            ORDER BY notice_due_at > offered_at, notice_due_at
                            LIMIT :limit
                            FOR UPDATE SKIP LOCKED)
                        UPDATE assignments a
                        SET notice_due_at = now() + :lease * interval '1 ms', notice_claimed_by = :me
                        FROM due, shows
                        WHERE a.id = due.id AND shows.id = a.show_id
                        RETURNING a.id, a.show_id, a.user_id, a.offered_at, a.expires_at, now() AS claimed_at,
                                  shows.offers_close_at, %s
                        """.formatted(BoardReader.LABELS))
                .param("limit", limit)
                .param("least", window.leastToAnswer().toMillis())
                .param("me", me)
                .param("yields", YIELDS.toMillis())
                .param("lease", LEASE.toMillis())
                .query((rs, row) -> {
                    Instant until = JdbcRelayStore.instant(rs, "expires_at");
                    return new Claimed(new Notice(rs.getLong("id"), rs.getLong("show_id"), rs.getString("user_id"),
                            BoardReader.labels(rs), until),
                            window.whenTold(JdbcRelayStore.instant(rs, "offered_at"), until,
                                    JdbcRelayStore.instant(rs, "claimed_at"), JdbcRelayStore.instant(rs, "offers_close_at")));
                })
                .list();
        return claimed.stream().map(this::postpone).flatMap(Optional::stream).toList();
    }

    /**
     * 늦은 알림이면 마감을 미룬다. 새 마감을 적은 알림은 새 마감을 커밋한 뒤에 보내야 한다. 거꾸로 하면 그 사이에 죽었을 때 알림에 적힌 때보다 먼저 좌석이
     * 넘어간다. 그사이 제안이 끝났거나 다른 서버가 먼저 미뤘으면 보내지 않도록 빈 값을 돌려준다.
     *
     * <p>공연을 잠그지 않아도 만료와 부딪히지 않는다. 마감이 얼마 남지 않은 제안은 집지 않기 때문이다. 집어 놓고 멈췄던 서버가 마감 뒤에 깨어나 미루는
     * 일은 있을 수 있다. 그 순간에 만료하던 트랜잭션은 테이블의 제약({@code expired_after_deadline})이 되돌리고, 스위퍼가 다시 와서 본다.
     */
    private Optional<Notice> postpone(Claimed claimed) {
        Notice notice = claimed.notice();
        if (claimed.until().equals(notice.until())) {
            return Optional.of(notice);
        }
        int postponed = jdbc.sql("""
                        UPDATE assignments SET expires_at = :until
                        WHERE id = :id AND status = 'OFFERED' AND notified_at IS NULL AND expires_at = :was
                        """)
                .param("until", JdbcRelayStore.utc(claimed.until()))
                .param("id", notice.offerId())
                .param("was", JdbcRelayStore.utc(notice.until()))
                .update();
        return postponed == 0 ? Optional.empty()
                : Optional.of(new Notice(notice.offerId(), notice.showId(), notice.to(), notice.seats(), claimed.until()));
    }

    /**
     * 떠나지도 못한 알림을 돌려놓는다. 다른 서버는 곧바로 집을 수 있다. 다만 다른 트랜잭션이 쥔 행은 두고 간다. 그런 것은 집은 지 5초가 지나야 다시
     * 집힌다.
     *
     * <p>맨 뒤에 놓는다. 그래야 아무도 보내지 못하는 동안에도 모두 돌아가며 집혀서 마감이 미뤄진다.
     */
    public void putBack(List<Notice> neverLeft) {
        if (neverLeft.isEmpty()) {
            return;
        }
        jdbc.sql("""
                        UPDATE assignments SET notice_due_at = now()
                        WHERE id IN (SELECT id FROM assignments
                                     WHERE id IN (:ids) AND status = 'OFFERED'
                                     FOR UPDATE SKIP LOCKED)
                        """)
                .param("ids", neverLeft.stream().map(Notice::offerId).toList())
                .update();
    }

    /**
     * 통신사가 이 알림들을 받아 두었다고 적는다. 그사이 제안이 끝났거나 마감이 바뀐 것은 적지 않는다. 마감이 바뀐 제안은 새 마감으로 다시 알려야 한다.
     *
     * <p>한 문장으로 적는다. 하나씩 적으면 그때마다 연결을 빌려야 해서, 요청이 몰려 연결이 모자랄 때 알림이 밀린다. 다른 트랜잭션이 쥔 행은 두고 간다.
     * 여럿을 쥔 채로 기다리면 만료와 교착이 될 수 있다.
     *
     * <p>공연을 잠그지 않아도 만료와 어긋나지 않는다. 만료도 이 행을 고치므로 둘 가운데 하나가 먼저다. 이 표시가 먼저면 만료가 고친 행에 표시가 들어
     * 있고, 만료가 먼저면 여기서 고칠 행이 없다.
     *
     * @return 두고 간 것. 조금 뒤에 다시 적지 않으면 같은 알림이 한 번 더 간다. 두고 가는 일은 아무 탈이 없어도 생긴다. 다른 서버가 집으러 왔다가 이미
     *         집힌 것을 보고 지나갈 때도, 그 문장이 끝날 때까지는 행을 쥐기 때문이다.
     */
    public List<Notice> markTold(List<Notice> told) {
        if (told.isEmpty()) {
            return List.of();
        }
        List<Object[]> keys = told.stream()
                .map(notice -> new Object[] {notice.offerId(), JdbcRelayStore.utc(notice.until())}).toList();
        int written = jdbc.sql("""
                        UPDATE assignments SET notified_at = clock_timestamp()
                        WHERE id IN (SELECT id FROM assignments
                                     WHERE (id, expires_at) IN (:told) AND status = 'OFFERED' AND notified_at IS NULL
                                     FOR UPDATE SKIP LOCKED)
                        """)
                .param("told", keys)
                .update();
        if (written == told.size()) {
            return List.of();
        }
        List<Long> left = jdbc.sql("""
                        SELECT id FROM assignments
                        WHERE (id, expires_at) IN (:told) AND status = 'OFFERED' AND notified_at IS NULL
                        """)
                .param("told", keys)
                .query(Long.class).list();
        return told.stream().filter(notice -> left.contains(notice.offerId())).toList();
    }
}
