package com.seatrelay.relay;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 약속 P1~P6(docs/design.md)을 어겼는지 테이블에 남은 행만 읽어 찾는다. 테스트와 실험이 함께 쓴다.
 *
 * <p>규칙 코드({@link RelayEngine})를 부르지 않는다. 배정과 대기의 시각을 순서대로 되감아 그때그때의 줄과 빈 좌석을 다시 만들고,
 * 제안마다 "그 순간 이 좌석을 받을 수 있는 더 앞선 사람이 있었나"를, 순간마다 "받을 사람이 있는데 빈 좌석이 있었나"를 본다. 한
 * 트랜잭션이 한 일은 시각이 모두 같으므로, 시각이 같은 일은 한꺼번에 일어난 것으로 다룬다.
 *
 * <p>시각의 순서를 일어난 순서로 읽는다. DB의 시계가 도중에 뒤로 가면 지킨 약속도 어긴 것으로 볼 수 있다.
 */
public final class RelayPromises {

    /** 좌석을 쥐고 있는 배정의 상태. */
    private static final Set<AssignmentStatus> HOLDING = EnumSet.of(AssignmentStatus.OFFERED, AssignmentStatus.CONFIRMED);

    private final RelaySnapshot snapshot;
    private final Duration minWindow;
    private final List<String> broken = new ArrayList<>();

    private RelayPromises(RelaySnapshot snapshot, Duration minWindow) {
        this.snapshot = snapshot;
        this.minWindow = minWindow;
    }

    /**
     * P1~P5를 어긴 것을 한 줄씩 돌려준다. 비어 있으면 모두 지켰다. 줄은 "P1 ", "P4 "처럼 약속의 번호로 시작한다.
     *
     * @param minWindow 답할 시간의 최솟값. 마감까지 이보다 적게 남으면 제안하지 않으므로 그때의 빈 좌석은 어긴 것이 아니다.
     */
    public static List<String> broken(RelaySnapshot snapshot, Duration minWindow) {
        RelayPromises check = new RelayPromises(snapshot, minWindow);
        check.oneHolderPerSeat();
        check.waitingsMatchTheirOffers();
        check.deadlinesWereKept();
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
                .map(offer -> "P6 offer " + offer.id() + " of seat " + offer.seatId() + " ended at " + offer.endedAt()
                        + ", more than " + patience + " after " + offer.expiresAt())
                .toList();
    }

    /**
     * 답할 시간을 새로 받은 제안. 마감을 10초 넘게 지나서야 발견하면 만료하지 않고 마감을 미루므로 {@link #late}로는 보이지 않는다. 답할 시간이
     * {@code window}로 고정이고 서버가 하나라도 살아 있었고 밀린 제안이 수천 개가 아니었다면 비어 있어야 한다.
     */
    public static List<String> prolonged(RelaySnapshot snapshot, Duration window) {
        return snapshot.assignments().stream()
                .filter(offer -> offer.waitingId() != null && offer.offeredAt().plus(window).isBefore(offer.expiresAt()))
                .map(offer -> "P6 offer " + offer.id() + " of seat " + offer.seatId() + " was made at " + offer.offeredAt()
                        + " but got time until " + offer.expiresAt())
                .toList();
    }

    /** P1. 지금뿐 아니라 지난 어느 순간에도 좌석을 둘이 쥔 적이 없다. */
    private void oneHolderPerSeat() {
        Map<Long, List<Assignment>> bySeat = groupBy(snapshot.assignments(), Assignment::seatId);
        for (RelaySnapshot.Seat seat : snapshot.seats()) {
            List<Assignment> history = bySeat.getOrDefault(seat.id(), List.of());
            long live = history.stream().filter(assignment -> HOLDING.contains(assignment.status())).count();
            if (live > 1) {
                broken.add("P1 seat " + seat.id() + " has " + live + " live assignments");
            }
            if ((seat.emptySince() == null) != (live == 1)) {
                broken.add("P1 seat " + seat.id() + " emptySince=" + seat.emptySince() + " but live assignments=" + live);
            }
            noOverlap("P1 seat " + seat.id(), history);
        }
    }

    /** P2. 대기의 상태가 그 대기가 받은 제안들과 맞는다. 제안이 두 번 끝났다면 둘이 어긋난다. */
    private void waitingsMatchTheirOffers() {
        Map<Long, List<Assignment>> byWaiting = groupBy(
                snapshot.assignments().stream().filter(assignment -> assignment.waitingId() != null).toList(),
                Assignment::waitingId);
        for (Waiting waiting : snapshot.waitings()) {
            List<Assignment> offers = byWaiting.getOrDefault(waiting.id(), List.of());
            long open = offers.stream().filter(offer -> offer.status() == AssignmentStatus.OFFERED).count();
            long won = offers.stream().filter(offer -> offer.confirmedAt() != null
                    && offer.confirmedAt().equals(waiting.endedAt())).count();
            long confirmed = offers.stream().filter(offer -> offer.confirmedAt() != null).count();
            long expired = offers.stream().filter(offer -> offer.status() == AssignmentStatus.EXPIRED).count();
            boolean matches = switch (waiting.status()) {
                case WAITING, LEFT -> open == 0 && confirmed == 0 && expired == 0;
                case OFFERED -> open == 1 && confirmed == 0 && expired == 0;
                case SEATED -> open == 0 && confirmed == 1 && won == 1 && expired == 0;
                case LAPSED -> open == 0 && confirmed == 0 && expired == 1;
            };
            if (!matches) {
                broken.add("P2 waiting " + waiting.id() + " is " + waiting.status() + " but its offers are "
                        + offers.stream().map(Assignment::status).toList());
            }
            if (waiting.offers() != offers.size()) {
                broken.add("P2 waiting " + waiting.id() + " counts " + waiting.offers() + " offers but got " + offers.size());
            }
            Set<Long> seats = new HashSet<>();
            for (Assignment offer : offers) {
                if (!seats.add(offer.seatId())) {
                    broken.add("P2 waiting " + waiting.id() + " was offered seat " + offer.seatId() + " twice");
                }
            }
            noOverlap("P2 waiting " + waiting.id(), offers);
        }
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

    /** P4와 P5. 시각 순서대로 줄과 빈 좌석을 되감는다. */
    private void replay() {
        TreeMap<Instant, List<Runnable>> changes = new TreeMap<>();
        TreeMap<Instant, List<Assignment>> offers = new TreeMap<>();
        TreeSet<Long> line = new TreeSet<>();
        TreeSet<Long> empty = new TreeSet<>();
        Map<Long, Set<Long>> offered = new HashMap<>();
        Map<Long, Waiting> waitings =
                snapshot.waitings().stream().collect(Collectors.toMap(Waiting::id, Function.identity()));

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
                    empty.add(assignment.seatId());
                    Waiting waiting = assignment.waitingId() == null ? null : waitings.get(assignment.waitingId());
                    boolean stillInLine = waiting != null && assignment.status() == AssignmentStatus.DECLINED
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
                for (long ahead : line.headSet(offer.waitingId())) {
                    if (!offered.getOrDefault(ahead, Set.of()).contains(offer.seatId())) {
                        broken.add("P4 offer " + offer.id() + " of seat " + offer.seatId() + " went to waiting "
                                + offer.waitingId() + " past waiting " + ahead + " at " + time);
                        break;
                    }
                }
                line.remove(offer.waitingId());
                empty.remove(offer.seatId());
                offered.computeIfAbsent(offer.waitingId(), id -> new HashSet<>()).add(offer.seatId());
            }
            if (!time.isAfter(lastOffer)) {
                for (long seatId : empty) {
                    line.stream().filter(id -> !offered.getOrDefault(id, Set.of()).contains(seatId)).findFirst()
                            .ifPresent(id -> broken.add("P5 seat " + seatId + " stood empty after " + time
                                    + " while waiting " + id + " could take it"));
                }
            }
        });
    }

    private void noOverlap(String whose, List<Assignment> history) {
        List<Assignment> ordered = history.stream().sorted(Comparator.comparing(RelayPromises::startedAt)
                .thenComparing(Assignment::id)).toList();
        for (int i = 1; i < ordered.size(); i++) {
            Instant ended = ordered.get(i - 1).endedAt();
            if (ended == null || ended.isAfter(startedAt(ordered.get(i)))) {
                broken.add(whose + " was held by assignments " + ordered.get(i - 1).id() + " and "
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

    private static Map<Long, List<Assignment>> groupBy(Collection<Assignment> all, Function<Assignment, Long> key) {
        return all.stream().collect(Collectors.groupingBy(key));
    }
}
