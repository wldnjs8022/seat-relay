package com.seatrelay.lab;

import static org.assertj.core.api.Assertions.assertThat;

import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.AssignmentStatus;
import com.seatrelay.relay.InMemoryRelayStore;
import com.seatrelay.relay.Match;
import com.seatrelay.relay.OfferWindow;
import com.seatrelay.relay.RelayEngine;
import com.seatrelay.relay.Show;
import com.seatrelay.relay.Waiting;
import com.seatrelay.relay.WaitingStatus;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.SplittableRandom;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 실험 3. 한 사람에게 답할 시간을 얼마나 줄까.
 *
 * <p>공연 하나의 마감 전 24시간(전날 18시부터 당일 18시까지)을 가상 시간으로 돌린다. 규칙은 서버와 같은 {@link RelayEngine}이고
 * 저장소만 메모리다. 사람들이 언제 취소하고({@link Cancelling}) 알림을 얼마 만에 보는지는({@link Crowd}) 실제 데이터가 아니라 가정이다.
 * 그래서 둘 다 바꿔 가며 열두 상황을 본다. 열에 아홉은 자정부터 8시까지 자느라 그때 온 알림을 아침에 본다고 보되, 이 가정 하나가 결론을
 * 정하지 않는지 보려고 밤에도 깨어 있는 사람들을 따로 둔다.
 *
 * <p>정책마다 똑같은 공연을 준다. 취소가 나오는 때도, 같은 사람이 n번째 제안에 보이는 반응도 정책과 상관없이 같다. 차이는 정책에서만
 * 온다. 견주는 정책을 일부러 허술하게 만들지 않으려고 둘을 맞췄다. 고정 시간도 마감을 넘지 않게 잘라서 마지막 1분까지 제안한다. 그리고
 * 받고 싶었는데 늦은 사람은 그때 맨 뒤에 다시 선다. 다시 서지 않는다고 하면 짧은 시간은 줄이 바닥나서 좌석을 비우는데, 그것은 답할 시간이
 * 아니라 줄의 길이를 잰 것이다.
 */
@Tag("lab")
@Tag("window")
class OfferWindowLab {

    private static final int SHOWS = 200;
    private static final Duration BEFORE_CLOSE = Duration.ofHours(24);
    private static final Instant START = Instant.parse("2100-01-01T18:00:00Z");
    private static final Instant CLOSE = START.plus(BEFORE_CLOSE);

    private static final Instant MIDNIGHT = START.plus(Duration.ofHours(6));
    private static final Instant MORNING = START.plus(Duration.ofHours(14));

    private static final int CANCELLED_SEATS = 40;
    private static final int WAITING_AT_START = 300;
    private static final int JOINING_LATER = 100;

    private static final int MAX_OFFERS = 2;
    private static final int NO_LIMIT = Integer.MAX_VALUE;

    /**
     * 제안을 받은 사람들.
     *
     * @param medianMinutes 알림을 보고 답하기까지 걸리는 시간의 중앙값. 로그 정규 분포다.
     * @param spread 그 분포의 폭. 1.2면 열에 한 명은 중앙값의 4.7배가 넘게 걸린다.
     * @param neverSees 끝내 보지 못하는 사람의 비율
     * @param accepts 본 사람 가운데 받겠다는 사람의 비율
     * @param sleeps 자정부터 8시까지 자는 사람의 비율. 그때 온 알림은 8시부터 본다.
     */
    private record Crowd(String name, double medianMinutes, double spread, double neverSees, double accepts, double sleeps) {

        private Reaction react(long show, long person, int nth, Instant offeredAt) {
            SplittableRandom random = new SplittableRandom(show * 1_000_003 + person * 31 + nth);
            boolean sees = random.nextDouble() >= neverSees;
            boolean willing = random.nextDouble() < accepts;
            double minutes = medianMinutes * Math.exp(spread * gaussian(random));
            boolean asleep = random.nextDouble() < sleeps && !offeredAt.isBefore(MIDNIGHT) && offeredAt.isBefore(MORNING);
            Instant noticedFrom = asleep ? MORNING : offeredAt;
            return new Reaction(sees, willing, noticedFrom.plusMillis((long) (minutes * 60_000)));
        }
    }

    private record Reaction(boolean sees, boolean accepts, Instant answersAt) {
    }

    /** 취소가 나오는 때. {@code late}만큼은 마감 직전에 몰리고(마감까지 남은 시간이 평균 한 시간인 지수 분포), 나머지는 하루에 고르다. */
    private record Cancelling(String name, double late) {

        private Duration beforeClose(SplittableRandom random) {
            double minutes = random.nextDouble() < late ? -60 * Math.log(1 - random.nextDouble())
                    : random.nextDouble() * BEFORE_CLOSE.toMinutes();
            return Duration.ofMillis((long) (Math.min(minutes, BEFORE_CLOSE.toMinutes() - 1) * 60_000) + 1);
        }
    }

    private record Policy(String name, OfferWindow window) {
    }

    /**
     * @param willing 시간이 넉넉했다면 공연 마감 전에 받겠다고 답했을 사람
     * @param tooLate 그 가운데 답하기 전에 시간이 지난 사람
     * @param lapsed 시간 안에 답하지 않아 줄에서 빠진 횟수. 늦은 사람은 다시 줄을 서므로 한 사람이 여러 번 빠지기도 한다
     * @param declinedOut 마지막 제안을 거절해 줄에서 빠진 사람. 끌기만 하는 사람은 세지 않는다
     * @param resaleMinutes 다시 팔린 취소표마다, 취소된 때부터 새 주인이 확정한 때까지
     */
    private record Tally(int released, int willing, int tooLate, int lapsed, int declinedOut, List<Long> resaleMinutes) {

        private static final Tally NOTHING = new Tally(0, 0, 0, 0, 0, List.of());

        private Tally plus(Tally other) {
            return new Tally(released + other.released, willing + other.willing, tooLate + other.tooLate,
                    lapsed + other.lapsed, declinedOut + other.declinedOut,
                    Stream.concat(resaleMinutes.stream(), other.resaleMinutes.stream()).toList());
        }

        private double unsoldPercent() {
            return 100.0 * (released - resaleMinutes.size()) / released;
        }

        private long resaleMinutesAt(double share) {
            return resaleMinutes.stream().sorted().skip((long) (resaleMinutes.size() * share)).findFirst().orElse(0L);
        }

        private double tooLatePercent() {
            return 100.0 * tooLate / willing;
        }
    }

    private record Row(Cancelling cancelling, Crowd crowd, Policy policy, Tally tally) {
    }

    private record Event(Instant at, int order, Runnable happen) {
    }

    @Test
    void howLongShouldOnePersonHave() throws IOException {
        List<Crowd> crowds = List.of(
                new Crowd("바로 보는 사람들 (중앙값 1분)", 1, 1.2, 0.15, 0.7, 0.9),
                new Crowd("보통 (중앙값 3분)", 3, 1.2, 0.25, 0.7, 0.9),
                new Crowd("늦게 보는 사람들 (중앙값 10분)", 10, 1.2, 0.35, 0.7, 0.9),
                new Crowd("보통인데 밤에도 보는 사람들 (중앙값 3분)", 3, 1.2, 0.25, 0.7, 0));
        List<Cancelling> cancellings = List.of(
                new Cancelling("하루에 고르게", 0), new Cancelling("절반은 마감 직전", 0.5), new Cancelling("거의 다 마감 직전", 0.9));
        List<Policy> policies = new ArrayList<>();
        for (int minutes : new int[] {5, 10, 15, 20, 30, 60, 120, 240}) {
            policies.add(fixed(minutes));
        }
        for (int max : new int[] {30, 60, 120, 240, 480}) {
            for (int rounds : new int[] {2, 3, 4}) {
                policies.add(shrinking(2, max, rounds));
            }
        }
        policies.add(shrinking(1, 480, 2));
        policies.add(shrinking(3, 480, 2));

        List<Row> rows = cancellings.stream().flatMap(cancelling -> crowds.stream().flatMap(crowd -> policies.parallelStream()
                .map(policy -> new Row(cancelling, crowd, policy,
                        simulate(cancelling, crowd, 0, policy.window(), MAX_OFFERS))))).toList();

        StringBuilder csv = new StringBuilder("취소가 나오는 때,사람들,정책,나온 취소표,끝내 비운 비율(%),받으려 했지만 늦은 비율(%),"
                + "답하지 못해 줄에서 빠진 횟수(공연마다),새 주인을 만나기까지(분) 중앙값,열에 아홉\n");
        for (Row row : rows) {
            csv.append("%s,%s,%s,%d,%.2f,%.2f,%.1f,%d,%d%n".formatted(row.cancelling().name(), row.crowd().name(),
                    row.policy().name(), row.tally().released(), row.tally().unsoldPercent(), row.tally().tooLatePercent(),
                    (double) row.tally().lapsed() / SHOWS, row.tally().resaleMinutesAt(0.5), row.tally().resaleMinutesAt(0.9)));
        }
        System.out.println(csv);
        Files.writeString(Path.of("docs/results/window.csv"), csv);
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.tally().released()).isEqualTo(SHOWS * CANCELLED_SEATS);
            assertThat(row.tally().willing()).isPositive();
        });
    }

    /**
     * 맨 앞의 몇 사람이 제안을 받을 때마다 마감 직전까지 끌다가 거절한다. 더 좋은 자리를 기다리는 사람이라면 이렇게 하는 것이 이득이다. 받을 수
     * 있는 제안의 수를 묶지 않으면 좌석이 마감까지 그 사람들 사이를 돈다.
     */
    @Test
    void whatIfPeopleAtTheFrontHoldEveryOfferAndThenDecline() throws IOException {
        Crowd crowd = new Crowd("보통 (중앙값 3분)", 3, 1.2, 0.25, 0.7, 0.9);
        record Case(Cancelling cancelling, Policy policy, int maxOffers, int stallers) {
        }
        List<Case> cases = new ArrayList<>();
        for (Cancelling cancelling : List.of(new Cancelling("하루에 고르게", 0), new Cancelling("절반은 마감 직전", 0.5),
                new Cancelling("거의 다 마감 직전", 0.9))) {
            for (Policy policy : List.of(shrinking(2, 480, 2), fixed(10))) {
                for (int maxOffers : new int[] {NO_LIMIT, 3, 2, 1}) {
                    for (int stallers : new int[] {0, 5, 10, 20}) {
                        cases.add(new Case(cancelling, policy, maxOffers, stallers));
                    }
                }
            }
        }
        List<String> lines = cases.parallelStream().map(one -> {
            Tally tally = simulate(one.cancelling(), crowd, one.stallers(), one.policy().window(), one.maxOffers());
            return "%s,%s,%s,%d,%.2f,%.1f%n".formatted(one.cancelling().name(), one.policy().name(),
                    one.maxOffers() == NO_LIMIT ? "제한 없음" : one.maxOffers() + "번", one.stallers(), tally.unsoldPercent(),
                    (double) tally.declinedOut() / SHOWS);
        }).toList();

        String csv = "취소가 나오는 때,정책,한 사람이 받을 수 있는 제안,끌다가 거절하는 사람,끝내 비운 비율(%),"
                + "끌지 않았는데 제안을 다 써서 줄에서 빠진 사람(공연마다)\n" + String.join("", lines);
        System.out.println(csv);
        Files.writeString(Path.of("docs/results/window-stall.csv"), csv);
    }

    private static Policy fixed(int minutes) {
        return new Policy("고정 " + minutes + "분", new OfferWindow(Duration.ofMinutes(1), Duration.ofMinutes(minutes), 1));
    }

    private static Policy shrinking(int min, int max, int rounds) {
        return new Policy("남은 시간의 1/" + rounds + " (" + min + "분~" + max + "분)",
                new OfferWindow(Duration.ofMinutes(min), Duration.ofMinutes(max), rounds));
    }

    private static Tally simulate(Cancelling cancelling, Crowd crowd, int stallers, OfferWindow window, int maxOffers) {
        return LongStream.range(0, SHOWS).mapToObj(show -> simulate(show, cancelling, crowd, stallers, window, maxOffers))
                .reduce(Tally.NOTHING, Tally::plus);
    }

    private static Tally simulate(long showNumber, Cancelling cancelling, Crowd crowd, int stallers, OfferWindow window,
            int maxOffers) {
        Show show = new Show(1, "simulated", CLOSE);
        SplittableRandom random = new SplittableRandom(showNumber);
        PriorityQueue<Event> events = new PriorityQueue<>(Comparator.comparing(Event::at).thenComparing(Event::order));
        List<Reaction> missed = new ArrayList<>();
        int[] willing = {0};
        int[] offers = new int[WAITING_AT_START + JOINING_LATER + 1];
        Instant lastJoin = CLOSE.minus(window.min());
        RelayEngine[] engine = new RelayEngine[1];

        InMemoryRelayStore store = new InMemoryRelayStore(show, CANCELLED_SEATS, START.minusSeconds(1)) {
            @Override
            public void offer(Match match, Instant now, Instant expiresAt) {
                super.offer(match, now, expiresAt);
                int person = person(match.waiting().userId());
                Assignment offer = findOpenOffer(match.waiting().id()).orElseThrow();
                Reaction reaction = person <= stallers ? new Reaction(true, false, expiresAt.minusMillis(1))
                        : crowd.react(showNumber, person, offers[person]++, now);
                Instant answersAt = reaction.answersAt();
                boolean wouldTakeIt = reaction.sees() && reaction.accepts() && answersAt.isBefore(CLOSE);
                if (wouldTakeIt) {
                    willing[0]++;
                }
                if (reaction.sees() && answersAt.isBefore(expiresAt)) {
                    events.add(new Event(answersAt, events.size(), () -> {
                        if (reaction.accepts()) {
                            engine[0].accept(show, offer.id(), offer.userId(), answersAt);
                        } else {
                            engine[0].decline(show, offer.id(), offer.userId(), answersAt);
                        }
                    }));
                } else if (wouldTakeIt) {
                    missed.add(reaction);
                    if (!answersAt.isAfter(lastJoin)) {
                        events.add(new Event(answersAt, events.size(),
                                () -> engine[0].join(show, offer.userId(), "after-" + offer.id(), answersAt)));
                    }
                }
            }
        };
        engine[0] = new RelayEngine(store, window, maxOffers);

        for (int person = 1; person <= WAITING_AT_START + JOINING_LATER; person++) {
            String userId = "person-" + person;
            Instant at = person <= WAITING_AT_START ? START
                    : START.plusMillis(random.nextLong(BEFORE_CLOSE.toMillis() * 9 / 10));
            events.add(new Event(at, person, () -> engine[0].join(show, userId, "1", at)));
        }
        for (int seat = 1; seat <= CANCELLED_SEATS; seat++) {
            long ticket = seat;
            Instant at = CLOSE.minus(cancelling.beforeClose(random));
            events.add(new Event(at, 1000 + seat, () -> engine[0].cancel(show, ticket, "buyer-" + ticket, at)));
        }

        while (true) {
            Instant deadline = store.nextDeadline().orElse(CLOSE);
            Event next = events.peek();
            // 만료가 새 제안을 만들고, 그 제안의 답이 지금 맨 앞의 일보다 먼저일 수 있다. 그래서 하나씩만 하고 다시 본다.
            if (next != null && next.at().isBefore(deadline)) {
                events.poll().happen().run();
            } else if (store.nextDeadline().isPresent()) {
                engine[0].expireOverdue(show, deadline, 50);
            } else {
                break;
            }
        }

        // 처음 표의 배정 번호는 좌석 번호와 같다.
        List<Assignment> assignments = store.snapshot().assignments();
        List<Long> resaleMinutes = assignments.stream()
                .filter(assignment -> assignment.waitingId() != null && assignment.status() == AssignmentStatus.CONFIRMED)
                .map(resold -> Duration.between(assignments.get((int) resold.seatId() - 1).endedAt(), resold.confirmedAt())
                        .toMinutes()).toList();
        List<Waiting> waitings = store.snapshot().waitings();
        int lapsed = (int) waitings.stream().filter(waiting -> waiting.status() == WaitingStatus.LAPSED).count();
        // 이 시뮬레이션에서 스스로 나가는 사람은 없다. 나갔다면 마지막 제안을 거절한 것이다.
        int declinedOut = (int) waitings.stream()
                .filter(waiting -> waiting.status() == WaitingStatus.LEFT && person(waiting.userId()) > stallers).count();
        int released = (int) assignments.stream()
                .filter(assignment -> assignment.waitingId() == null && assignment.status() == AssignmentStatus.CANCELLED).count();
        return new Tally(released, willing[0], missed.size(), lapsed, declinedOut, resaleMinutes);
    }

    private static int person(String userId) {
        return Integer.parseInt(userId.substring("person-".length()));
    }

    private static double gaussian(SplittableRandom random) {
        return Math.sqrt(-2 * Math.log(1 - random.nextDouble())) * Math.cos(2 * Math.PI * random.nextDouble());
    }
}
