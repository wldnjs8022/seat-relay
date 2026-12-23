package com.seatrelay.relay;

import com.seatrelay.relay.RelaySnapshot.Seat;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 공연 하나를 담는 메모리 저장소. 규칙의 단위 테스트, PostgreSQL 저장소와 견주기, 답할 시간 시뮬레이션에서 쓴다.
 *
 * <p>좌석 번호는 1부터다. 만들면 좌석마다 처음 예매한 사람("buyer-1", "buyer-2", ...)의 확정된 배정이 하나씩 있다. 잠금이 없으므로
 * 한 스레드에서만 쓴다.
 */
public class InMemoryRelayStore implements RelayStore {

    private final Show show;
    private final Map<Long, Seat> seats = new TreeMap<>();
    private final Map<Long, Waiting> waitings = new TreeMap<>();
    private final Map<Long, Assignment> assignments = new TreeMap<>();

    /** 사람과 요청 번호로 찾는, 그 요청에 알려 준 대기. */
    private final Map<List<String>, Long> requests = new HashMap<>();
    private final TreeSet<Long> line = new TreeSet<>();
    private final Map<Long, Set<Long>> seatsOfferedTo = new HashMap<>();
    private final TreeSet<Seat> emptySeats =
            new TreeSet<>(Comparator.comparing(Seat::emptySince).thenComparing(Seat::id));
    private final TreeSet<Assignment> openOffers =
            new TreeSet<>(Comparator.comparing(Assignment::expiresAt).thenComparing(Assignment::id));

    public InMemoryRelayStore(Show show, int seatCount, Instant soldAt) {
        this.show = show;
        for (long seatId = 1; seatId <= seatCount; seatId++) {
            seats.put(seatId, new Seat(seatId, null));
            put(new Assignment(assignments.size() + 1, show.id(), seatId, null, "buyer-" + seatId,
                    AssignmentStatus.CONFIRMED, null, null, soldAt, null));
        }
    }

    public RelaySnapshot snapshot() {
        return new RelaySnapshot(show, List.copyOf(seats.values()), List.copyOf(waitings.values()),
                List.copyOf(assignments.values()));
    }

    /** 다음에 만료될 제안의 마감. */
    public Optional<Instant> nextDeadline() {
        return openOffers.isEmpty() ? Optional.empty() : Optional.of(openOffers.first().expiresAt());
    }

    @Override
    public Optional<Waiting> findWaiting(long waitingId) {
        return Optional.ofNullable(waitings.get(waitingId));
    }

    @Override
    public Optional<Assignment> findAssignment(long assignmentId) {
        return Optional.ofNullable(assignments.get(assignmentId));
    }

    @Override
    public Optional<Assignment> findOpenOffer(long waitingId) {
        return openOffers.stream().filter(offer -> offer.waitingId() == waitingId).findFirst();
    }

    @Override
    public List<Assignment> findOverdueOffers(long showId, Instant now, int limit) {
        List<Assignment> overdue = new ArrayList<>();
        for (Assignment offer : openOffers) {
            if (offer.expiresAt().isAfter(now) || overdue.size() == limit) {
                break;
            }
            overdue.add(offer);
        }
        return overdue;
    }

    @Override
    public boolean hasEmptySeat(long showId) {
        return !emptySeats.isEmpty();
    }

    @Override
    public Optional<Waiting> findByRequest(long showId, String userId, String requestId) {
        return Optional.ofNullable(requests.get(List.of(userId, requestId))).map(waitings::get);
    }

    @Override
    public Optional<Waiting> findLive(long showId, String userId) {
        return waitings.values().stream()
                .filter(waiting -> waiting.userId().equals(userId) && waiting.status().isLive()).findFirst();
    }

    @Override
    public Waiting joinLine(long showId, String userId, String requestId, Instant now) {
        Waiting joined = new Waiting(waitings.size() + 1, showId, userId, WaitingStatus.WAITING, 0, now, null);
        waitings.put(joined.id(), joined);
        line.add(joined.id());
        rememberRequest(requestId, joined);
        return joined;
    }

    @Override
    public void rememberRequest(String requestId, Waiting waiting) {
        requests.put(List.of(waiting.userId(), requestId), waiting.id());
    }

    @Override
    public Optional<Match> nextMatch(long showId) {
        Match best = null;
        for (Seat seat : emptySeats) {
            for (long waitingId : line) {
                if (best != null && waitingId >= best.waiting().id()) {
                    break;
                }
                if (!seatsOfferedTo.getOrDefault(waitingId, Set.of()).contains(seat.id())) {
                    best = new Match(seat.id(), waitings.get(waitingId));
                    break;
                }
            }
        }
        return Optional.ofNullable(best);
    }

    @Override
    public void offer(Match match, Instant now, Instant expiresAt) {
        Waiting waiting = match.waiting();
        put(new Assignment(assignments.size() + 1, show.id(), match.seatId(), waiting.id(), waiting.userId(),
                AssignmentStatus.OFFERED, now, expiresAt, null, null));
        seatsOfferedTo.computeIfAbsent(waiting.id(), id -> new HashSet<>()).add(match.seatId());
        Seat seat = seats.get(match.seatId());
        emptySeats.remove(seat);
        seats.put(seat.id(), new Seat(seat.id(), null));
        line.remove(waiting.id());
        waitings.put(waiting.id(), new Waiting(waiting.id(), waiting.showId(), waiting.userId(), WaitingStatus.OFFERED,
                waiting.offers() + 1, waiting.joinedAt(), null));
    }

    @Override
    public Assignment extend(Assignment offer, Instant expiresAt) {
        openOffers.remove(offer);
        Assignment extended = new Assignment(offer.id(), offer.showId(), offer.seatId(), offer.waitingId(), offer.userId(),
                AssignmentStatus.OFFERED, offer.offeredAt(), expiresAt, null, null);
        put(extended);
        return extended;
    }

    @Override
    public void confirm(Assignment offer, Instant now) {
        openOffers.remove(offer);
        put(new Assignment(offer.id(), offer.showId(), offer.seatId(), offer.waitingId(), offer.userId(),
                AssignmentStatus.CONFIRMED, offer.offeredAt(), offer.expiresAt(), now, null));
        put(waitings.get(offer.waitingId()), WaitingStatus.SEATED, now);
    }

    @Override
    public void release(Assignment assignment, AssignmentStatus endedAs, Instant now) {
        if (assignment.status() == AssignmentStatus.OFFERED) {
            openOffers.remove(assignment);
        }
        put(new Assignment(assignment.id(), assignment.showId(), assignment.seatId(), assignment.waitingId(),
                assignment.userId(), endedAs, assignment.offeredAt(), assignment.expiresAt(), assignment.confirmedAt(),
                now));
        Seat empty = new Seat(assignment.seatId(), now);
        seats.put(empty.id(), empty);
        emptySeats.add(empty);
    }

    @Override
    public void returnToLine(long waitingId) {
        put(waitings.get(waitingId), WaitingStatus.WAITING, null);
        line.add(waitingId);
    }

    @Override
    public void leaveLine(long waitingId, WaitingStatus from, WaitingStatus endedAs, Instant now) {
        line.remove(waitingId);
        put(waitings.get(waitingId), endedAs, now);
    }

    private void put(Assignment assignment) {
        assignments.put(assignment.id(), assignment);
        if (assignment.status() == AssignmentStatus.OFFERED) {
            openOffers.add(assignment);
        }
    }

    private void put(Waiting waiting, WaitingStatus status, Instant endedAt) {
        waitings.put(waiting.id(), new Waiting(waiting.id(), waiting.showId(), waiting.userId(), status,
                waiting.offers(), waiting.joinedAt(), endedAt));
    }
}
