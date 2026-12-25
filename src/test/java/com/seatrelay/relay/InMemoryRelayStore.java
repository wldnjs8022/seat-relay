package com.seatrelay.relay;

import com.seatrelay.relay.RelaySnapshot.Seat;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.IntStream;

/**
 * 공연 하나를 담는 메모리 저장소. 규칙의 단위 테스트, PostgreSQL 저장소와 견주기, 시뮬레이션에서 쓴다.
 *
 * <p>만들면 모든 좌석이 예매돼 있다. 예매마다 확정된 배정이 하나씩 있고, 산 사람의 이름은 첫 좌석의 위치를 따서 "buyer-1", "buyer-3"이다.
 * 잠금이 없으므로 한 스레드에서만 쓴다.
 */
public class InMemoryRelayStore implements RelayStore {

    private final Show show;
    /** 모든 좌석의 위치. */
    private final TreeSet<Integer> seats = new TreeSet<>();
    /** 빈 좌석의 위치와 그 좌석이 빈 때. */
    private final TreeMap<Integer, Instant> empty = new TreeMap<>();
    private final Map<Long, Waiting> waitings = new TreeMap<>();
    /** 사람마다 아직 끝나지 않은 대기. */
    private final Map<String, Long> live = new HashMap<>();
    private final Map<Long, Assignment> assignments = new TreeMap<>();

    /** 사람과 요청 번호로 찾는, 그 요청에 알려 준 대기. */
    private final Map<List<String>, Long> requests = new HashMap<>();
    private final TreeSet<Long> line = new TreeSet<>();
    private final Map<Long, List<SeatBlock>> offeredTo = new HashMap<>();
    private final TreeSet<Assignment> openOffers =
            new TreeSet<>(Comparator.comparing(Assignment::expiresAt).thenComparing(Assignment::id));

    /** 좌석이 1번부터 {@code seatCount}번까지 한 줄로 붙어 있고, 모두 한 장씩 따로 팔렸다. */
    public InMemoryRelayStore(Show show, int seatCount, Instant soldAt) {
        this(show, IntStream.rangeClosed(1, seatCount).mapToObj(position -> new SeatBlock(position, 1)).toList(), soldAt);
    }

    public InMemoryRelayStore(Show show, List<SeatBlock> bookings, Instant soldAt) {
        this.show = show;
        for (SeatBlock booking : bookings) {
            positions(booking).forEach(seats::add);
            put(new Assignment(assignments.size() + 1, show.id(), booking, null, "buyer-" + booking.first(),
                    AssignmentStatus.CONFIRMED, null, null, null, soldAt, null));
        }
    }

    public RelaySnapshot snapshot() {
        return new RelaySnapshot(show,
                seats.stream().map(position -> new Seat(position, empty.get(position))).toList(),
                List.copyOf(waitings.values()), List.copyOf(assignments.values()));
    }

    /** 다음에 만료될 제안의 마감. */
    public Optional<Instant> nextDeadline() {
        return openOffers.isEmpty() ? Optional.empty() : Optional.of(openOffers.first().expiresAt());
    }

    /** 묶음의 위치마다 좌석이 있는가. 비어 있는지는 묻지 않는다. */
    protected boolean exists(SeatBlock block) {
        return seats.subSet(block.first(), true, block.last(), true).size() == block.count();
    }

    /** 답을 기다리는 제안. 먼저 마감되는 것부터다. */
    protected Collection<Assignment> openOffers() {
        return Collections.unmodifiableCollection(openOffers);
    }

    /** 줄에 서 있는 사람. 앞사람부터다. */
    protected Iterable<Waiting> line() {
        return line.stream().map(waitings::get)::iterator;
    }

    /** 이 사람에게 이 묶음의 좌석을 하나라도 제안한 적이 있는가. */
    protected boolean wasOffered(Waiting waiting, SeatBlock seats) {
        return candidate(waiting).offered().stream().anyMatch(seats::overlaps);
    }

    /** 빈 좌석이 {@code emptySince}뿐이라면 규칙이 이 사람에게 고를 묶음. */
    protected Optional<SeatBlock> blockFor(Waiting waiting, NavigableMap<Integer, Instant> emptySince) {
        return new EmptySeats(emptySince).blockFor(candidate(waiting));
    }

    private Candidate candidate(Waiting waiting) {
        return new Candidate(waiting, List.copyOf(offeredTo.getOrDefault(waiting.id(), List.of())));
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
    public NavigableMap<Integer, Instant> findEmptySeats(long showId) {
        return Collections.unmodifiableNavigableMap(empty);
    }

    @Override
    public List<Candidate> findInLine(long showId, int maxParty, long after, int limit) {
        return line.tailSet(after, false).stream().map(waitings::get).filter(waiting -> waiting.partySize() <= maxParty)
                .limit(limit).map(this::candidate).toList();
    }

    @Override
    public Optional<Waiting> findByRequest(long showId, String userId, String requestId) {
        return Optional.ofNullable(requests.get(List.of(userId, requestId))).map(waitings::get);
    }

    @Override
    public Optional<Waiting> findLive(long showId, String userId) {
        return Optional.ofNullable(live.get(userId)).map(waitings::get);
    }

    @Override
    public Waiting joinLine(long showId, String userId, int partySize, String requestId, Instant now) {
        Waiting joined = findLive(showId, userId).orElseGet(() ->
                new Waiting(waitings.size() + 1, showId, userId, partySize, WaitingStatus.WAITING, 0, now, null));
        waitings.put(joined.id(), joined);
        live.put(userId, joined.id());
        line.add(joined.id());
        rememberRequest(requestId, joined);
        return joined;
    }

    @Override
    public void rememberRequest(String requestId, Waiting waiting) {
        requests.put(List.of(waiting.userId(), requestId), waiting.id());
    }

    @Override
    public void offer(Waiting waiting, SeatBlock block, Instant now, Instant expiresAt) {
        put(new Assignment(assignments.size() + 1, show.id(), block, waiting.id(), waiting.userId(),
                AssignmentStatus.OFFERED, now, expiresAt, null, null, null));
        offeredTo.computeIfAbsent(waiting.id(), id -> new ArrayList<>()).add(block);
        positions(block).forEach(empty::remove);
        line.remove(waiting.id());
        waitings.put(waiting.id(), new Waiting(waiting.id(), waiting.showId(), waiting.userId(), waiting.partySize(),
                WaitingStatus.OFFERED, waiting.offers() + 1, waiting.joinedAt(), null));
    }

    @Override
    public Assignment extend(Assignment offer, Instant expiresAt) {
        openOffers.remove(offer);
        Assignment extended = new Assignment(offer.id(), offer.showId(), offer.seats(), offer.waitingId(), offer.userId(),
                AssignmentStatus.OFFERED, offer.offeredAt(), expiresAt, null, null, null);
        put(extended);
        return extended;
    }

    @Override
    public void confirm(Assignment offer, Instant now) {
        openOffers.remove(offer);
        put(new Assignment(offer.id(), offer.showId(), offer.seats(), offer.waitingId(), offer.userId(),
                AssignmentStatus.CONFIRMED, offer.offeredAt(), offer.expiresAt(), offer.notifiedAt(), now, null));
        put(waitings.get(offer.waitingId()), WaitingStatus.SEATED, now);
    }

    @Override
    public Assignment release(Assignment assignment, AssignmentStatus endedAs, Instant now) {
        if (assignment.status() == AssignmentStatus.OFFERED) {
            openOffers.remove(assignment);
        }
        Assignment ended = new Assignment(assignment.id(), assignment.showId(), assignment.seats(), assignment.waitingId(),
                assignment.userId(), endedAs, assignment.offeredAt(), assignment.expiresAt(), assignment.notifiedAt(),
                assignment.confirmedAt(), now);
        put(ended);
        positions(assignment.seats()).forEach(position -> empty.put(position, now));
        return ended;
    }

    /** 답을 기다리는 제안을 받은 사람에게 알렸다고 적는다. 서버에서는 규칙이 아니라 알림을 보내는 쪽(NoticeStore)이 적는다. */
    public Assignment markTold(Assignment offer, Instant now) {
        openOffers.remove(offer);
        Assignment told = new Assignment(offer.id(), offer.showId(), offer.seats(), offer.waitingId(), offer.userId(),
                AssignmentStatus.OFFERED, offer.offeredAt(), offer.expiresAt(), now, null, null);
        put(told);
        return told;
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

    private static IntStream positions(SeatBlock block) {
        return IntStream.rangeClosed(block.first(), block.last());
    }

    private void put(Assignment assignment) {
        assignments.put(assignment.id(), assignment);
        if (assignment.status() == AssignmentStatus.OFFERED) {
            openOffers.add(assignment);
        }
    }

    private void put(Waiting waiting, WaitingStatus status, Instant endedAt) {
        waitings.put(waiting.id(), new Waiting(waiting.id(), waiting.showId(), waiting.userId(), waiting.partySize(), status,
                waiting.offers(), waiting.joinedAt(), endedAt));
        if (endedAt != null) {
            live.remove(waiting.userId());
        }
    }
}
