package com.seatrelay.relay;

import com.seatrelay.relay.RelayException.Code;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 취소표를 다음 사람에게 넘기는 규칙. 공연 하나를 바꾸는 일은 모두 여기를 지난다. 알림을 보내는 쪽(NoticeStore)만 여기를 거치지 않고, 알렸다는
 * 표시와 늦은 알림의 마감을 고친다.
 *
 * <p>제안은 일행이 나란히 앉을 붙은 좌석 묶음 하나다. 둘이 온 사람이 앞에 있어도 한 자리만 비었으면 그 자리는 혼자 온 뒷사람에게 간다. 앞사람을
 * 기다리며 비워 두지 않는 까닭은 docs/adr/0003-parties.md에 있다.
 *
 * <p>부르는 쪽은 그 공연의 배타 잠금을 쥐고, 잠근 뒤에 읽은 시각을 {@code now}로 넘긴다. 그래서 여기에는 시계도 잠금도 없고, 한 공연의
 * 좌석과 줄은 한 번에 하나씩 바뀐다고 믿어도 된다. 알렸다는 표시와 마감만 그사이에도 바뀔 수 있어서, 만료할 때는 고치고 돌려받은 행을 본다.
 * {@link #joinIfNothingFits}만 공유 잠금으로 부른다.
 *
 * <p>새 짝이 생길 수 있는 일(좌석이 비거나, 빈 좌석이 있을 때 줄에 서거나 돌아오는 일)은 모두 {@link #offerEmptySeats}로 끝난다.
 * 수락과 제안 없이 나가는 일은 짝을 만들지 않고, {@link #joinIfNothingFits}는 그 일행이 앉을 묶음이 비어 있지 않을 때만 세운다. 그래서 제안할
 * 시간이 남아 있는 동안에는 커밋된 순간마다 "빈 좌석 묶음과 그것을 받을 수 있는 사람"이 함께 있지 않다. 서버가 죽었다 살아나도 따로 복구할 것이
 * 없는 까닭이다.
 *
 * <p>마감이 지난 제안에는 {@link #expireOverdue}가 아직 지나가지 않았어도 답할 수 없다. 답이 받아들여지는지가 스위퍼가 언제 도는지에
 * 따라 달라지면 안 된다. 좌석은 만료 처리가 끝나야 비므로, 그 사이에 다른 좌석이 나오면 누가 어느 좌석을 받는지는 달라질 수 있다.
 * {@link #OUTAGE}가 더 지나서야 발견한 제안에는 시간을 새로 준다.
 */
public class RelayEngine {

    /**
     * 서버가 하나라도 살아 있으면 마감이 지난 제안은 대개 5초 안에 끝난다(약속 P6). 이만큼 지나도록 아무도 끝내지 않았으면 서버나 DB가 멈춰
     * 있었던 것으로 보고, 답할 수 없었을 사람에게 시간을 새로 준다. 늦게 발견한 것을 보고 짐작할 뿐이다. 오래 멈췄더라도 마감 뒤 이만큼이
     * 지나기 전에 깨어났으면 걸리지 않고, 제안 수천 개가 한꺼번에 마감돼 밀리면 멈춘 적이 없어도 뒤쪽이 걸릴 수 있다.
     */
    public static final Duration OUTAGE = Duration.ofSeconds(10);

    private final RelayStore store;
    private final OfferWindow window;
    private final int maxOffers;

    /** @param maxOffers 한 번 줄을 서서 받을 수 있는 제안의 수 */
    public RelayEngine(RelayStore store, OfferWindow window, int maxOffers) {
        if (maxOffers < 1) {
            throw new IllegalArgumentException("maxOffers must be at least 1: " + maxOffers);
        }
        this.store = store;
        this.window = window;
        this.maxOffers = maxOffers;
    }

    /**
     * 줄에 세우는 것만으로 끝나면 세운다. 그 밖에 할 일이 있으면(이 일행이 앉을 묶음이 비어 있거나, 이 사람이 답하지 않고 넘긴 제안이 남아
     * 있으면) 아무것도 하지 않고 빈 값을 돌려준다. 그때는 배타 잠금으로 {@link #join}을 부른다.
     *
     * <p>좌석을 비우는 일은 배타 잠금이 있어야 한다. 공유 잠금을 쥔 동안에는 여기서 본 "앉을 묶음이 없다"가 커밋할 때까지 맞다.
     */
    public Optional<Waiting> joinIfNothingFits(Show show, String userId, int partySize, String requestId, Instant now) {
        Optional<Waiting> answered = store.findByRequest(show.id(), userId, requestId);
        if (answered.isPresent()) {
            return answered;
        }
        Optional<Waiting> live = store.findLive(show.id(), userId);
        if (live.isPresent()) {
            if (store.findOpenOffer(live.get().id()).filter(offer -> isOverdue(offer, now)).isPresent()) {
                return Optional.empty();
            }
            store.rememberRequest(requestId, live.get());
            return live;
        }
        requireJoinable(show, partySize, now);
        if (new EmptySeats(store.findEmptySeats(show.id())).longestRun() >= partySize) {
            return Optional.empty();
        }
        return Optional.of(store.joinLine(show.id(), userId, partySize, requestId, now));
    }

    /**
     * 줄에 세운다. 받을 수 있는 묶음이 비어 있으면 바로 제안한다. 이미 서 있으면 인원을 바꿔 등록해도 전에 선 대기를 그대로 돌려준다. 인원을
     * 바꾸려면 나갔다가 다시 선다.
     *
     * <p>같은 요청이 다시 오면 전에 알려 준 대기를 돌려준다. 이미 끝난 대기여도 새로 세우지 않는다. 멈췄던 서버가 한참 뒤에 깨어나 쥐고
     * 있던 요청을 마저 처리할 때, 그사이 줄에서 나간 사람을 다시 세우면 안 된다.
     */
    public Waiting join(Show show, String userId, int partySize, String requestId, Instant now) {
        Optional<Waiting> answered = store.findByRequest(show.id(), userId, requestId);
        if (answered.isPresent()) {
            return answered.get();
        }
        Optional<Waiting> live = store.findLive(show.id(), userId);
        Optional<Assignment> overdue = live.flatMap(waiting -> store.findOpenOffer(waiting.id()))
                .map(offer -> forgiveOutage(show, offer, now))
                .filter(offer -> isOverdue(offer, now));
        if (live.isPresent() && overdue.isEmpty()) {
            store.rememberRequest(requestId, live.get());
            return live.get();
        }
        requireJoinable(show, partySize, now);
        // 답하지 않고 시간을 넘긴 대기는 스위퍼가 아직 지나가지 않았어도 끝난 것이다. 맨 뒤에 새로 선다. 알리지 못한 제안이었고 그것이 마지막이
        // 아니었으면 대기가 끝나지 않으므로, 새로 서지 않고 제 순번에 그대로 선다.
        overdue.ifPresent(offer -> expire(offer, now));
        Waiting waiting = store.joinLine(show.id(), userId, partySize, requestId, now);
        offerEmptySeats(show, now);
        return waiting(show, waiting.id(), userId);
    }

    /** 줄에서 나간다. 제안을 받아 둔 채 나가면 그 제안은 거절한 것으로 친다. 이미 끝난 대기면 그대로 돌려준다. */
    public Waiting leave(Show show, long waitingId, String userId, Instant now) {
        Waiting waiting = waiting(show, waitingId, userId);
        switch (waiting.status()) {
            case WAITING -> store.leaveLine(waitingId, WaitingStatus.WAITING, WaitingStatus.LEFT, now);
            case OFFERED -> {
                Assignment offer = forgiveOutage(show, store.findOpenOffer(waitingId).orElseThrow(), now);
                if (isOverdue(offer, now)) {
                    expire(offer, now);
                    // 알리지 못한 제안이라 줄로 돌아왔어도, 나가겠다고 한 사람이다.
                    if (waiting(show, waitingId, userId).status() == WaitingStatus.WAITING) {
                        store.leaveLine(waitingId, WaitingStatus.WAITING, WaitingStatus.LEFT, now);
                    }
                } else {
                    store.release(offer, AssignmentStatus.DECLINED, now);
                    store.leaveLine(waitingId, WaitingStatus.OFFERED, WaitingStatus.LEFT, now);
                }
                offerEmptySeats(show, now);
            }
            case SEATED, LAPSED, LEFT -> {
                return waiting;
            }
        }
        return waiting(show, waitingId, userId);
    }

    /** 제안을 수락해 예매를 확정한다. 이미 확정된 제안이면 그대로 돌려준다(응답을 못 받고 다시 보낸 요청). */
    public Assignment accept(Show show, long assignmentId, String userId, Instant now) {
        Assignment offer = assignment(show, assignmentId, userId);
        switch (offer.status()) {
            case OFFERED -> store.confirm(requireInTime(show, offer, now), now);
            case CONFIRMED -> {
                return offer;
            }
            case EXPIRED -> throw expired();
            case DECLINED, CANCELLED -> throw alreadyAnswered();
        }
        return assignment(show, assignmentId, userId);
    }

    /**
     * 제안을 거절한다. 같은 순번으로 줄에 돌아가고, 이 묶음의 좌석은 다시 제안받지 않는다. 마지막 제안이었으면 줄에서 나간다. 끝까지 끌다가 거절하기를
     * 되풀이하는 사람이 앞에 몇 명만 있어도 끝내 비는 좌석이 늘기 때문이다.
     */
    public Assignment decline(Show show, long assignmentId, String userId, Instant now) {
        Assignment offer = assignment(show, assignmentId, userId);
        switch (offer.status()) {
            case OFFERED -> {
                keepPlace(store.release(requireInTime(show, offer, now), AssignmentStatus.DECLINED, now), WaitingStatus.LEFT, now);
                offerEmptySeats(show, now);
            }
            case DECLINED -> {
                return offer;
            }
            case EXPIRED -> throw expired();
            case CONFIRMED, CANCELLED -> throw alreadyAnswered();
        }
        return assignment(show, assignmentId, userId);
    }

    /** 확정된 예매를 통째로 취소한다. 좌석은 곧바로 다음 사람에게 제안된다. */
    public Assignment cancel(Show show, long assignmentId, String userId, Instant now) {
        Assignment ticket = assignment(show, assignmentId, userId);
        switch (ticket.status()) {
            case CONFIRMED -> {
                store.release(ticket, AssignmentStatus.CANCELLED, now);
                offerEmptySeats(show, now);
            }
            case CANCELLED -> {
                return ticket;
            }
            case OFFERED, DECLINED, EXPIRED ->
                    throw new RelayException(Code.NOT_CONFIRMED, "확정된 예매가 아니라 취소할 수 없습니다.");
        }
        return assignment(show, assignmentId, userId);
    }

    /** 마감이 지난 제안을 {@code limit}개까지 만료하고 그 좌석을 다음 사람에게 넘긴다. 처리한 수를 돌려준다. */
    public int expireOverdue(Show show, Instant now, int limit) {
        List<Assignment> overdue = store.findOverdueOffers(show.id(), now, limit);
        for (Assignment offer : overdue) {
            if (isOverdue(forgiveOutage(show, offer, now), now)) {
                expire(offer, now);
            }
        }
        if (!overdue.isEmpty()) {
            offerEmptySeats(show, now);
        }
        return overdue.size();
    }

    /**
     * 알렸는데 답하지 않은 사람은 줄에서 뺀다. 알리지 못했거나 너무 늦게 알렸으면 답할 수 없었던 사람이다. 거절한 사람처럼 제 순번을 지킨다.
     */
    private void expire(Assignment offer, Instant now) {
        // 읽고 나서 고치기 전에 알렸다는 표시가 들어왔을 수 있다. 그래서 offer가 아니라 돌려받은 행을 본다.
        Assignment expired = store.release(offer, AssignmentStatus.EXPIRED, now);
        boolean couldAnswer = expired.notifiedAt() != null
                && !expired.notifiedAt().plus(window.leastToAnswer()).isAfter(expired.expiresAt());
        if (couldAnswer) {
            store.leaveLine(expired.waitingId(), WaitingStatus.OFFERED, WaitingStatus.LAPSED, now);
        } else {
            keepPlace(expired, WaitingStatus.LAPSED, now);
        }
    }

    /** 받은 묶음을 놓은 사람을 제 순번으로 돌려보낸다. 그것이 마지막 제안이었으면 {@code ifLast}로 줄에서 뺀다. */
    private void keepPlace(Assignment over, WaitingStatus ifLast, Instant now) {
        if (store.findWaiting(over.waitingId()).orElseThrow().offers() < maxOffers) {
            store.returnToLine(over.waitingId());
        } else {
            store.leaveLine(over.waitingId(), WaitingStatus.OFFERED, ifLast, now);
        }
    }

    /**
     * 빈 좌석을 줄의 앞에서부터 나눠 준다. 받을 수 있는 묶음이 없는 사람은 건너뛴다. 나눠 주는 동안 빈 좌석은 줄어들기만 하므로, 건너뛴 사람을 다시
     * 볼 일이 없다. 한 번 지나가면 "빈 좌석 묶음과 그것을 받을 수 있는 사람"이 남지 않는다.
     *
     * <p>실험 5는 이 메서드만 갈아 끼워 다른 방식과 견준다.
     */
    protected void offerEmptySeats(Show show, Instant now) {
        Optional<Instant> expiresAt = window.expiresAt(now, show.offersCloseAt());
        if (expiresAt.isEmpty()) {
            return;
        }
        EmptySeats empty = new EmptySeats(store.findEmptySeats(show.id()));
        long after = 0;
        // 대개는 첫 사람이 다 받는다. 그러고도 빈 좌석이 남으면 두 배씩 늘려 읽는다.
        for (int limit = 1; empty.longestRun() > 0; limit *= 2) {
            // 지금 가장 길게 이어진 빈 좌석에도 앉을 수 없는 일행은 읽지 않는다.
            int maxParty = Math.min(empty.longestRun(), show.maxParty());
            List<Candidate> read = store.findInLine(show.id(), maxParty, after, limit);
            for (Candidate next : read) {
                empty.blockFor(next).ifPresent(seats -> {
                    store.offer(next.waiting(), seats, now, expiresAt.get());
                    empty.take(seats);
                });
                after = next.waiting().id();
            }
            if (read.size() < limit) {
                return;
            }
        }
    }

    /** 새로 줄을 설 수 없으면 거절한다. 이미 서 있는 사람에게는 묻지 않는다. 마감이 막 지나 스위퍼를 기다리는 사람에게만 묻는다. */
    private void requireJoinable(Show show, int partySize, Instant now) {
        if (window.expiresAt(now, show.offersCloseAt()).isEmpty()) {
            throw new RelayException(Code.SHOW_CLOSED, "마감이 가까워 더 이상 대기를 받지 않습니다.");
        }
        if (partySize > show.maxParty()) {
            throw new RelayException(Code.PARTY_TOO_LARGE, "이 공연에서는 " + show.maxParty() + "명까지 나란히 앉을 수 있습니다.");
        }
    }

    /** 아직 답할 수 있는 제안이면 돌려주고, 마감이 지났으면 거절한다. */
    private Assignment requireInTime(Show show, Assignment offer, Instant now) {
        Assignment open = forgiveOutage(show, offer, now);
        if (isOverdue(open, now)) {
            throw expired();
        }
        return open;
    }

    /** 서버가 모두 멈춰 있던 동안 마감이 지난 제안이면 지금 제안한 것처럼 시간을 새로 준다. 공연 마감이 가까워 줄 시간이 없으면 그대로 둔다. */
    private Assignment forgiveOutage(Show show, Assignment offer, Instant now) {
        if (now.isBefore(offer.expiresAt().plus(OUTAGE))) {
            return offer;
        }
        return window.expiresAt(now, show.offersCloseAt()).map(until -> store.extend(offer, until)).orElse(offer);
    }

    private static boolean isOverdue(Assignment offer, Instant now) {
        return !now.isBefore(offer.expiresAt());
    }

    private Waiting waiting(Show show, long waitingId, String userId) {
        return store.findWaiting(waitingId)
                .filter(found -> found.showId() == show.id() && found.userId().equals(userId))
                .orElseThrow(() -> new RelayException(Code.NOT_FOUND, "대기를 찾을 수 없습니다."));
    }

    private Assignment assignment(Show show, long assignmentId, String userId) {
        return store.findAssignment(assignmentId)
                .filter(found -> found.showId() == show.id() && found.userId().equals(userId))
                .orElseThrow(() -> new RelayException(Code.NOT_FOUND, "제안이나 예매를 찾을 수 없습니다."));
    }

    private static RelayException expired() {
        return new RelayException(Code.OFFER_EXPIRED, "답할 시간이 지났습니다.");
    }

    private static RelayException alreadyAnswered() {
        return new RelayException(Code.OFFER_ALREADY_ANSWERED, "이미 답한 제안입니다.");
    }
}
