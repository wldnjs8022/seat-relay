package com.seatrelay.lab;

import static com.seatrelay.lab.Simulation.CANCELLED_SEATS;
import static org.assertj.core.api.Assertions.assertThat;

import com.seatrelay.lab.Simulation.Allocation;
import com.seatrelay.lab.Simulation.Cancelling;
import com.seatrelay.lab.Simulation.Crowd;
import com.seatrelay.lab.Simulation.House;
import com.seatrelay.lab.Simulation.Notices;
import com.seatrelay.lab.Simulation.Outcome;
import com.seatrelay.lab.Simulation.Rules;
import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.AssignmentStatus;
import com.seatrelay.relay.OfferWindow;
import com.seatrelay.relay.SeatBlock;
import com.seatrelay.relay.Waiting;
import com.seatrelay.relay.WaitingStatus;
import com.seatrelay.relay.Windows;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 실험 3. 한 사람에게 답할 시간을 얼마나 줄까. 모두 한 장씩 사고 한 장씩 기다리는 공연을 {@link Simulation}으로 돌린다.
 *
 * <p>사람들이 언제 취소하고 알림을 얼마 만에 보는지는 가정이다. 그래서 둘 다 바꿔 가며 열두 상황을 본다. 열에 아홉은 자정부터 8시까지 자느라
 * 그때 온 알림을 아침에 본다고 보되, 이 가정 하나가 결론을 정하지 않는지 보려고 밤에도 깨어 있는 사람들을 따로 둔다.
 *
 * <p>견주는 정책을 일부러 허술하게 만들지 않으려고, 고정 시간도 마감을 넘지 않게 잘라서 마지막 1분까지 제안한다.
 */
@Tag("lab")
@Tag("window")
class OfferWindowLab {

    private static final int SHOWS = 200;
    private static final int MAX_OFFERS = 2;
    private static final int NO_LIMIT = Integer.MAX_VALUE;

    record Policy(String name, OfferWindow window) {
    }

    /** 견주는 정책 스물다섯. 실험 6도 이것과 견준다. */
    static List<Policy> policies() {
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
        return policies;
    }

    /**
     * @param willing 시간이 넉넉했다면 공연 마감 전에 받겠다는 답이 왔을 제안. 사람이 아니라 제안의 수다
     * @param tooLate 그 가운데 답이 오기 전에 시간이 지난 것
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

    @Test
    void howLongShouldOnePersonHave() throws IOException {
        List<Crowd> crowds = List.of(
                new Crowd("바로 보는 사람들 (중앙값 1분)", 1, 1.2, 0.15, 0.7, 0.9),
                new Crowd("보통 (중앙값 3분)", 3, 1.2, 0.25, 0.7, 0.9),
                new Crowd("늦게 보는 사람들 (중앙값 10분)", 10, 1.2, 0.35, 0.7, 0.9),
                new Crowd("보통인데 밤에도 보는 사람들 (중앙값 3분)", 3, 1.2, 0.25, 0.7, 0));
        List<Cancelling> cancellings = List.of(
                new Cancelling("하루에 고르게", 0), new Cancelling("절반은 마감 직전", 0.5), new Cancelling("거의 다 마감 직전", 0.9));
        // 안쪽 스트림만 병렬로 만들면 flatMap이 차례로 돌린다. 경우를 다 펼친 뒤에 나란히 돌린다.
        List<Supplier<Row>> cases = cancellings.stream().flatMap(cancelling -> crowds.stream().flatMap(crowd ->
                policies().stream().map(policy -> (Supplier<Row>) () -> new Row(cancelling, crowd, policy,
                        simulate(cancelling, crowd, 0, policy.window(), MAX_OFFERS))))).toList();
        List<Row> rows = cases.parallelStream().map(Supplier::get).toList();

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

    static Policy fixed(int minutes) {
        return new Policy("고정 " + minutes + "분", Windows.sharing(Duration.ofMinutes(1), Duration.ofMinutes(minutes), 1));
    }

    static Policy shrinking(int min, int max, int rounds) {
        return new Policy("남은 시간의 1/" + rounds + " (" + min + "분~" + max + "분)",
                Windows.sharing(Duration.ofMinutes(min), Duration.ofMinutes(max), rounds));
    }

    private static Tally simulate(Cancelling cancelling, Crowd crowd, int stallers, OfferWindow window, int maxOffers) {
        Rules rules = new Rules(window, maxOffers, Allocation.OF_THE_SERVER);
        return LongStream.range(0, SHOWS)
                .mapToObj(show -> Simulation.run(show, cancelling, crowd, Notices.AT_ONCE, stallers, House.ofSingles(), rules))
                .map(outcome -> tally(outcome, stallers))
                .reduce(Tally.NOTHING, Tally::plus);
    }

    private static Tally tally(Outcome outcome, int stallers) {
        List<Assignment> assignments = outcome.after().assignments();
        Map<SeatBlock, Instant> released = assignments.stream()
                .filter(assignment -> assignment.waitingId() == null && assignment.status() == AssignmentStatus.CANCELLED)
                .collect(Collectors.toMap(Assignment::seats, Assignment::endedAt));
        List<Long> resaleMinutes = assignments.stream()
                .filter(assignment -> assignment.waitingId() != null && assignment.status() == AssignmentStatus.CONFIRMED)
                .map(resold -> Duration.between(released.get(resold.seats()), resold.confirmedAt()).toMinutes()).toList();
        List<Waiting> waitings = outcome.after().waitings();
        int lapsed = (int) waitings.stream().filter(waiting -> waiting.status() == WaitingStatus.LAPSED).count();
        // 이 시뮬레이션에서 스스로 나가는 사람은 없다. 나갔다면 마지막 제안을 거절한 것이다.
        int declinedOut = (int) waitings.stream().filter(waiting -> waiting.status() == WaitingStatus.LEFT
                && Simulation.person(waiting.userId()) > stallers).count();
        return new Tally(released.size(), outcome.willing(), outcome.tooLate(), lapsed, declinedOut, resaleMinutes);
    }
}
