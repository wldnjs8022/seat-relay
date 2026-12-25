package com.seatrelay.relay;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * 약속 P1~P10(docs/design.md)을 어겼는지 테이블에 남은 행과 통신사가 받아 둔 알림만 읽어 찾는다. 테스트와 실험이 함께 쓴다.
 *
 * <p>규칙 코드({@link RelayEngine})를 부르지 않는다. 배정과 대기의 시각을 순서대로 따라가며 그때그때의 줄과 빈 좌석을 다시 만든다. 그리고
 * 제안마다 "그 좌석을 하나라도 쓰는 묶음을 받을 수 있는 더 앞선 사람이 있었나"를, 순간마다 "빈 묶음과 그것을 받을 수 있는 사람이 함께 있었나"를
 * 본다. 한 트랜잭션이 한 일은 시각이 모두 같으므로, 시각이 같으면 좌석이 비고 사람이 줄에 서는 일을 먼저 보고 제안은 번호 순서대로 하나씩 본다.
 *
 * <p>적힌 시각의 순서를 커밋한 순서로 읽는다. 이 서버는 공연 잠금을 얻은 다음에 시각을 읽으므로 그래도 된다. DB의 시계가 도중에 뒤로
 * 갔거나 공연을 잠그지 않는 구현이라면, 지킨 약속도 어긴 것으로 셀 수 있다.
 */
public final class RelayPromises {

    /** 좌석을 쥐고 있는 배정의 상태. */
    private static final Set<AssignmentStatus> HOLDING = EnumSet.of(AssignmentStatus.OFFERED, AssignmentStatus.CONFIRMED);

    /**
     * 통신사가 받아 둔 알림 하나.
     *
     * @param offerId 알림에 적힌 제안의 번호
     * @param seats 알림에 적힌 좌석의 위치
     * @param until 알림에 적힌 마감
     */
    public record Delivered(long offerId, String to, Set<Integer> seats, Instant until) {
    }

    private final RelaySnapshot snapshot;
    private final Map<Long, Waiting> waitings;
    private final Duration minWindow;
    private final int maxOffers;
    private final List<String> broken = new ArrayList<>();

    private RelayPromises(RelaySnapshot snapshot, Duration minWindow, int maxOffers) {
        this.snapshot = snapshot;
        this.waitings = snapshot.waitings().stream().collect(Collectors.toMap(Waiting::id, Function.identity()));
        this.minWindow = minWindow;
        this.maxOffers = maxOffers;
    }

    /**
     * P1~P5, P7, P10을 어긴 것을 한 줄씩 돌려준다. 비어 있으면 모두 지켰다. 줄은 "P1 ", "P4 "처럼 약속의 번호로 시작한다.
     *
     * @param minWindow 답할 시간의 최솟값. 마감까지 이보다 적게 남으면 제안하지 않으므로 그때의 빈 좌석은 어긴 것이 아니다.
     * @param maxOffers 한 번 줄을 서서 받을 수 있는 제안의 수
     */
    public static List<String> broken(RelaySnapshot snapshot, Duration minWindow, int maxOffers) {
        RelayPromises check = new RelayPromises(snapshot, minWindow, maxOffers);
        check.oneHolderPerSeat();
        check.waitingsMatchTheirOffers();
        check.deadlinesWereKept();
        check.partiesSitTogether();
        check.replay();
        return check.broken;
    }

    /**
     * P6을 어긴 것. 마감이 지나고 {@code patience}가 더 흐르도록 끝나지 않은 제안이다. 좌석이 "제안 중"으로 묶여 있을 뿐 빈 것은 아니라서
     * 나머지 약속으로는 드러나지 않는다.
     *
     * @param now 테이블을 읽은 순간의 DB 시각
     */
    public static List<String> late(RelaySnapshot snapshot, Instant now, Duration patience) {
        return snapshot.assignments().stream()
                .filter(offer -> offer.status() == AssignmentStatus.OFFERED || offer.status() == AssignmentStatus.EXPIRED)
                .filter(offer -> offer.expiresAt().plus(patience).isBefore(offer.endedAt() == null ? now : offer.endedAt()))
                .map(offer -> "P6 offer " + offer.id() + " of " + name(offer.seats()) + " ended at " + offer.endedAt()
                        + ", more than " + patience + " after " + offer.expiresAt())
                .toList();
    }

    /**
     * 답할 시간을 새로 받은 제안. 마감을 10초 넘게 지나서야 발견하면 만료하지 않고 마감을 미루므로 {@link #late}로는 보이지 않는다. 서버가 하나라도
     * 살아 있었고 밀린 제안이 수천 개가 아니었다면 비어 있어야 한다.
     *
     * @param window 제안한 때부터 마감까지 가장 긴 시간. 답할 시간의 최댓값에, 알림이 늦으면 미뤄 주는 시간을 더한 것이다. 밤을 빼고 세면 쓸 수 없다.
     */
    public static List<String> prolonged(RelaySnapshot snapshot, Duration window) {
        return snapshot.assignments().stream()
                .filter(offer -> offer.waitingId() != null && offer.offeredAt().plus(window).isBefore(offer.expiresAt()))
                .map(offer -> "P6 offer " + offer.id() + " of " + name(offer.seats()) + " was made at " + offer.offeredAt()
                        + " but got time until " + offer.expiresAt())
                .toList();
    }

    /**
     * P8을 어긴 것. 제안하고 {@code patience}가 지나도록 알리지 못한 제안이다. 그 전에 답이 왔거나 끝난 것은 괜찮다. DB와 서버 하나와 통신사가 살아
     * 있었고 알림이 밀리지 않았다면 비어 있어야 한다.
     *
     * @param now 테이블을 읽은 순간의 DB 시각
     */
    public static List<String> untold(RelaySnapshot snapshot, Instant now, Duration patience) {
        return snapshot.assignments().stream().filter(offer -> offer.waitingId() != null)
                .filter(offer -> Stream.of(offer.notifiedAt(), offer.confirmedAt(), offer.endedAt(), now).filter(Objects::nonNull)
                        .min(Comparator.naturalOrder()).orElseThrow().isAfter(offer.offeredAt().plus(patience)))
                .map(offer -> "P8 offer " + offer.id() + " to " + offer.userId() + " was made at " + offer.offeredAt()
                        + " and told at " + offer.notifiedAt())
                .toList();
    }

    /**
     * P8과 P9를 어긴 것. 알렸다고 적힌 제안의 알림은 통신사가 정말로 받았다. 통신사가 받은 알림은 모두 커밋한 제안의 것이고, 사람과 좌석이 맞고, 적힌
     * 마감까지는 답할 수 있다.
     *
     * @param delivered 통신사가 이 공연의 것으로 받아 둔 알림
     */
    public static List<String> misdelivered(RelaySnapshot snapshot, List<Delivered> delivered) {
        Map<Long, Assignment> offers = snapshot.assignments().stream().filter(offer -> offer.waitingId() != null)
                .collect(Collectors.toMap(Assignment::id, Function.identity()));
        Stream<String> neverArrived = offers.values().stream().filter(offer -> offer.notifiedAt() != null)
                .filter(offer -> delivered.stream()
                        .noneMatch(notice -> isAbout(notice, offer) && notice.until().equals(offer.expiresAt())))
                .map(offer -> "P8 offer " + offer.id() + " to " + offer.userId() + " is written down as told at "
                        + offer.notifiedAt() + ", but the carrier has no such notice");
        Stream<String> untrue = delivered.stream().filter(notice -> !offers.containsKey(notice.offerId())
                        || !isAbout(notice, offers.get(notice.offerId()))
                        || notice.until().isAfter(offers.get(notice.offerId()).expiresAt()))
                .map(notice -> "P9 the carrier has " + notice + ", but the offer is " + offers.get(notice.offerId()));
        return Stream.concat(neverArrived, untrue).toList();
    }

    private static boolean isAbout(Delivered notice, Assignment offer) {
        return notice.offerId() == offer.id() && notice.to().equals(offer.userId())
                && notice.seats().equals(positions(offer.seats()).boxed().collect(Collectors.toSet()));
    }

    /** P1. 지금뿐 아니라 지난 어느 순간에도 좌석을 둘이 쥔 적이 없다. */
    private void oneHolderPerSeat() {
        Map<Integer, List<Assignment>> byPosition = new HashMap<>();
        for (Assignment assignment : snapshot.assignments()) {
            positions(assignment.seats()).forEach(position ->
                    byPosition.computeIfAbsent(position, key -> new ArrayList<>()).add(assignment));
        }
        for (RelaySnapshot.Seat seat : snapshot.seats()) {
            List<Assignment> history = byPosition.getOrDefault(seat.position(), List.of());
            long live = history.stream().filter(assignment -> HOLDING.contains(assignment.status())).count();
            // 주인이 없으면 마지막 주인이 놓은 때부터 빈 것이다. 먼저 갖춰진 묶음을 이 시각으로 고르므로 때까지 맞아야 한다.
            Instant released = history.stream().max(Comparator.comparing(Assignment::id)).map(Assignment::endedAt).orElse(null);
            boolean matches = live > 0 ? seat.emptySince() == null
                    : seat.emptySince() != null && seat.emptySince().equals(released);
            if (!matches) {
                broken.add("P1 seat " + seat.position() + " emptySince=" + seat.emptySince() + " but live assignments=" + live
                        + ", last released at " + released);
            }
            noOverlap(seat.position(), history);
        }
    }

    /**
     * P2와 P10. 대기의 상태와 끝난 때가 그 대기가 받은 제안들과 맞는다. 제안이 두 번 끝났다면 둘이 어긋난다. 알렸는데 시간을 넘긴 사람은 그때
     * 줄에서 빠지고, 알리지 못했거나 답하기에 너무 늦게 알린 사람은 제안을 다 썼을 때만 빠진다.
     */
    private void waitingsMatchTheirOffers() {
        Map<Long, List<Assignment>> byWaiting = snapshot.assignments().stream().filter(offer -> offer.waitingId() != null)
                .collect(Collectors.groupingBy(Assignment::waitingId));
        for (Waiting waiting : snapshot.waitings()) {
            List<Assignment> offers = byWaiting.getOrDefault(waiting.id(), List.of());
            long open = offers.stream().filter(offer -> offer.status() == AssignmentStatus.OFFERED).count();
            List<Instant> confirmed = offers.stream().map(Assignment::confirmedAt).filter(Objects::nonNull).toList();
            // 줄에서 빠질 만한 만료. 제때 알렸는데 답이 없었거나, 그러지는 못했지만 받을 수 있는 마지막 제안이었다.
            boolean usedUp = offers.size() >= maxOffers;
            List<Instant> expired = offers.stream().filter(offer -> offer.status() == AssignmentStatus.EXPIRED)
                    .filter(offer -> toldInTime(offer) || usedUp && offer == offers.getLast())
                    .map(Assignment::endedAt).toList();
            List<Instant> ended = Collections.singletonList(waiting.endedAt());
            boolean matches = switch (waiting.status()) {
                case WAITING -> open == 0 && confirmed.isEmpty() && expired.isEmpty() && !usedUp;
                case LEFT -> open == 0 && confirmed.isEmpty() && expired.isEmpty();
                case OFFERED -> open == 1 && confirmed.isEmpty() && expired.isEmpty();
                // 수락하거나 마감을 넘긴 대기는 바로 그때 끝난다.
                case SEATED -> open == 0 && confirmed.equals(ended) && expired.isEmpty();
                case LAPSED -> open == 0 && confirmed.isEmpty() && expired.equals(ended);
            };
            if (!matches) {
                boolean blameless = waiting.status() == WaitingStatus.LAPSED && expired.isEmpty() && !offers.isEmpty()
                        && offers.getLast().status() == AssignmentStatus.EXPIRED;
                broken.add((blameless ? "P10" : "P2") + " waiting " + waiting.id() + " is " + waiting.status() + " and ended at "
                        + waiting.endedAt() + ", but its offers are " + offers.stream().map(Assignment::status).toList()
                        + ", told at " + offers.stream().map(Assignment::notifiedAt).toList() + ", confirmed at " + confirmed
                        + ", ended at " + offers.stream().map(Assignment::endedAt).toList());
            }
            // 알림은 제안에 적힌 사람에게 간다.
            offers.stream().filter(offer -> !offer.userId().equals(waiting.userId())).forEach(offer ->
                    broken.add("P2 offer " + offer.id() + " was made to " + offer.userId() + ", but waiting " + waiting.id()
                            + " is of " + waiting.userId()));
            if (waiting.offers() != offers.size() || offers.size() > maxOffers) {
                broken.add("P2 waiting " + waiting.id() + " counts " + waiting.offers() + " offers and got " + offers.size()
                        + ", of at most " + maxOffers);
            }
        }
    }

    /** 알리고도 마감까지 가장 짧은 답할 시간의 절반은 남아 있었다. */
    private boolean toldInTime(Assignment offer) {
        return offer.notifiedAt() != null
                && Duration.between(offer.notifiedAt(), offer.expiresAt()).compareTo(minWindow.dividedBy(2)) >= 0;
    }

    /** P3. 수락과 거절은 마감 전에, 만료는 마감 뒤에 일어났다. */
    private void deadlinesWereKept() {
        for (Assignment offer : snapshot.assignments()) {
            if (offer.waitingId() == null) {
                continue;
            }
            Instant deadline = offer.expiresAt();
            if (!deadline.isAfter(offer.offeredAt()) || deadline.isAfter(snapshot.show().offersCloseAt())) {
                broken.add("P3 offer " + offer.id() + " has an impossible deadline " + deadline);
            }
            if (offer.confirmedAt() != null && !offer.confirmedAt().isBefore(deadline)) {
                broken.add("P3 offer " + offer.id() + " was accepted at " + offer.confirmedAt() + ", after " + deadline);
            }
            if (offer.status() == AssignmentStatus.DECLINED && !offer.endedAt().isBefore(deadline)) {
                broken.add("P3 offer " + offer.id() + " was declined at " + offer.endedAt() + ", after " + deadline);
            }
            if (offer.status() == AssignmentStatus.EXPIRED && offer.endedAt().isBefore(deadline)) {
                broken.add("P3 offer " + offer.id() + " expired at " + offer.endedAt() + ", before " + deadline);
            }
        }
    }

    /** P7. 제안은 인원만큼이고, 묶음의 위치마다 정말로 좌석이 있다. 줄이 바뀌는 곳을 넘는 묶음은 붙은 좌석이 아니다. */
    private void partiesSitTogether() {
        Set<Integer> seats = snapshot.seats().stream().map(RelaySnapshot.Seat::position).collect(Collectors.toSet());
        for (Assignment assignment : snapshot.assignments()) {
            if (!positions(assignment.seats()).allMatch(seats::contains)) {
                broken.add("P7 assignment " + assignment.id() + " covers " + name(assignment.seats())
                        + ", but not all of them are seats");
            }
            Waiting waiting = waitings.get(assignment.waitingId());
            if (waiting != null && assignment.seats().count() != waiting.partySize()) {
                broken.add("P7 offer " + assignment.id() + " of " + name(assignment.seats()) + " went to waiting "
                        + waiting.id() + ", a party of " + waiting.partySize());
            }
        }
    }

    /** P4와 P5. 시각의 순서대로 따라가며 줄과 빈 좌석을 다시 만들어 본다. */
    private void replay() {
        TreeMap<Instant, List<Runnable>> changes = new TreeMap<>();
        TreeMap<Instant, List<Assignment>> offers = new TreeMap<>();
        TreeSet<Long> line = new TreeSet<>();
        TreeSet<Integer> empty = new TreeSet<>();
        Map<Long, Set<Integer>> offered = new HashMap<>();

        for (Waiting waiting : snapshot.waitings()) {
            at(changes, waiting.joinedAt()).add(() -> line.add(waiting.id()));
            if (waiting.endedAt() != null) {
                at(changes, waiting.endedAt()).add(() -> line.remove(waiting.id()));
            }
        }
        for (Assignment assignment : snapshot.assignments()) {
            if (assignment.waitingId() != null) {
                at(offers, assignment.offeredAt()).add(assignment);
                changes.computeIfAbsent(assignment.offeredAt(), time -> new ArrayList<>());
            }
            if (assignment.endedAt() != null) {
                at(changes, assignment.endedAt()).add(() -> {
                    positions(assignment.seats()).forEach(empty::add);
                    Waiting waiting = waitings.get(assignment.waitingId());
                    // 거절했거나, 알리지 못한 채 시간이 지났다.
                    boolean stillInLine = waiting != null && assignment.status() != AssignmentStatus.CANCELLED
                            && !assignment.endedAt().equals(waiting.endedAt());
                    if (stillInLine) {
                        line.add(waiting.id());
                    }
                });
            }
        }

        Instant lastOffer = snapshot.show().offersCloseAt().minus(minWindow);
        changes.forEach((time, happened) -> {
            happened.forEach(Runnable::run);
            for (Assignment offer : offers.getOrDefault(time, List.of()).stream()
                    .sorted(Comparator.comparing(Assignment::id)).toList()) {
                Set<Integer> given = positions(offer.seats()).boxed().collect(Collectors.toSet());
                if (!line.contains(offer.waitingId())
                        || roomFor(offer.waitingId(), empty, offered).noneMatch(offer.seats()::equals)) {
                    broken.add("P4 offer " + offer.id() + " of " + name(offer.seats()) + " went to waiting "
                            + offer.waitingId() + ", who could not take it at " + time);
                }
                line.headSet(offer.waitingId()).stream()
                        .filter(ahead -> roomFor(ahead, empty, offered).anyMatch(offer.seats()::overlaps))
                        .findFirst().ifPresent(ahead ->
                                broken.add("P4 offer " + offer.id() + " of " + name(offer.seats()) + " went to waiting "
                                        + offer.waitingId() + " past waiting " + ahead + " at " + time));
                line.remove(offer.waitingId());
                empty.removeAll(given);
                offered.computeIfAbsent(offer.waitingId(), id -> new HashSet<>()).addAll(given);
            }
            if (!time.isAfter(lastOffer) && !empty.isEmpty()) {
                line.stream().flatMap(id -> roomFor(id, empty, offered).limit(1).map(room -> "P5 " + name(room)
                        + " stood empty after " + time + " while waiting " + id + " could take it"))
                        .findFirst().ifPresent(broken::add);
            }
        });
    }

    /** 줄에 선 이 사람이 지금 받을 수 있는 묶음. 인원만큼 붙은 빈 좌석이고, 전에 제안받은 좌석은 들어 있지 않다. */
    private Stream<SeatBlock> roomFor(long waitingId, Set<Integer> empty, Map<Long, Set<Integer>> offered) {
        Set<Integer> before = offered.getOrDefault(waitingId, Set.of());
        return empty.stream().map(first -> new SeatBlock(first, waitings.get(waitingId).partySize()))
                .filter(room -> positions(room).allMatch(position -> empty.contains(position) && !before.contains(position)));
    }

    private static IntStream positions(SeatBlock seats) {
        return IntStream.range(seats.first(), seats.first() + seats.count());
    }

    private static String name(SeatBlock seats) {
        return seats.count() == 1 ? "seat " + seats.first() : "seats " + seats.first() + "-" + seats.last();
    }

    private void noOverlap(int position, List<Assignment> history) {
        List<Assignment> ordered = history.stream().sorted(Comparator.comparing(RelayPromises::startedAt)
                .thenComparing(Assignment::id)).toList();
        for (int i = 1; i < ordered.size(); i++) {
            Instant ended = ordered.get(i - 1).endedAt();
            if (ended == null || ended.isAfter(startedAt(ordered.get(i)))) {
                broken.add("P1 seat " + position + " was held by assignments " + ordered.get(i - 1).id() + " and "
                        + ordered.get(i).id() + " at the same time");
            }
        }
    }

    private static Instant startedAt(Assignment assignment) {
        return assignment.offeredAt() != null ? assignment.offeredAt() : assignment.confirmedAt();
    }

    private static <T> List<T> at(Map<Instant, List<T>> events, Instant time) {
        return events.computeIfAbsent(time, key -> new ArrayList<>());
    }
}
