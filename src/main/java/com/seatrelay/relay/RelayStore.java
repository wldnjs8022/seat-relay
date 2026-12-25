package com.seatrelay.relay;

import java.time.Instant;
import java.util.List;
import java.util.NavigableMap;
import java.util.Optional;

/**
 * 좌석, 대기, 배정을 읽고 쓰는 곳. 규칙은 모른다. 규칙은 {@link RelayEngine}에 있다.
 *
 * <p>서버는 PostgreSQL(JdbcRelayStore)을 쓰고, 규칙의 단위 테스트와 시뮬레이션은 메모리 저장소를 쓴다. 둘이 같게 움직이는지는
 * 같은 일을 시켜 견주는 테스트가 확인한다.
 */
public interface RelayStore {

    Optional<Waiting> findWaiting(long waitingId);

    Optional<Assignment> findAssignment(long assignmentId);

    /** 이 대기가 답할 차례인 제안. */
    Optional<Assignment> findOpenOffer(long waitingId);

    /** 마감이 지났는데 아직 끝나지 않은 제안. 마감이 이른 것부터 {@code limit}개. */
    List<Assignment> findOverdueOffers(long showId, Instant now, int limit);

    /** 비어 있는 좌석의 위치와 그 좌석이 빈 때. */
    NavigableMap<Integer, Instant> findEmptySeats(long showId);

    /**
     * 줄에 서 있는 사람을 앞에서부터 {@code limit}명까지. 번호가 {@code after}보다 큰 대기만 보고, 일행이 {@code maxParty}명을 넘으면 건너뛴다.
     */
    List<Candidate> findInLine(long showId, int maxParty, long after, int limit);

    /** 이 사람이 같은 번호로 보낸 등록 요청에 알려 준 대기. 이미 끝난 것이어도 그것이다. */
    Optional<Waiting> findByRequest(long showId, String userId, String requestId);

    /** 이 사람의 살아 있는 대기. */
    Optional<Waiting> findLive(long showId, String userId);

    /** 줄에 세우고 그 요청을 적어 둔다. 그사이 이 사람의 살아 있는 대기가 생겼으면 새로 만들지 않고 그것을 돌려준다. */
    Waiting joinLine(long showId, String userId, int partySize, String requestId, Instant now);

    /** 이 요청에 이 대기를 알려 준다고 적어 둔다. */
    void rememberRequest(String requestId, Waiting waiting);

    /** 제안을 만든다. 묶음의 좌석마다 주인이 생기고, 대기는 OFFERED가 되고 받은 제안의 수가 하나 는다. */
    void offer(Waiting waiting, SeatBlock seats, Instant now, Instant expiresAt);

    /** 열린 제안의 마감을 미룬다. 전에 알렸더라도 새 마감은 아직 알리지 못한 것이다. 마감이 바뀐 제안을 돌려준다. */
    Assignment extend(Assignment offer, Instant expiresAt);

    /** 제안을 확정한다. 대기는 SEATED로 끝난다. */
    void confirm(Assignment offer, Instant now);

    /** 배정을 끝내고 묶음의 좌석을 모두 비운다. 끝난 배정을 돌려준다. */
    Assignment release(Assignment assignment, AssignmentStatus endedAs, Instant now);

    /** 제안이 끝난 사람을 원래 순번으로 돌려보낸다. */
    void returnToLine(long waitingId);

    /** {@code from}이던 대기를 줄에서 뺀다. */
    void leaveLine(long waitingId, WaitingStatus from, WaitingStatus endedAs, Instant now);
}
