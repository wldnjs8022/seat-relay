package com.seatrelay.lab;

import static com.seatrelay.lab.Simulation.CANCELLED_SEATS;
import static com.seatrelay.lab.Simulation.CLOSE;
import static org.assertj.core.api.Assertions.assertThat;

import com.seatrelay.lab.Simulation.Allocation;
import com.seatrelay.lab.Simulation.Cancelling;
import com.seatrelay.lab.Simulation.Crowd;
import com.seatrelay.lab.Simulation.Floor;
import com.seatrelay.lab.Simulation.House;
import com.seatrelay.lab.Simulation.Match;
import com.seatrelay.lab.Simulation.Notices;
import com.seatrelay.lab.Simulation.Outcome;
import com.seatrelay.lab.Simulation.Rules;
import com.seatrelay.relay.OfferWindow;
import com.seatrelay.relay.SeatBlock;
import com.seatrelay.relay.Waiting;
import com.seatrelay.relay.Windows;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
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
import java.util.Random;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToDoubleFunction;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 실험 5. 앞사람은 둘이 왔는데 한 자리만 비었다. 옆자리가 날 때까지 비워 둘까, 혼자 온 뒷사람에게 줄까.
 *
 * <p>규칙은 서버의 것을 그대로 쓰고 빈 좌석을 누구에게 줄지만 바꾼다. 번호가 같은 공연에서는 어느 방식이든 같은 예매가 같은 때에 취소되고,
 * 같은 일행이 같은 차례로 줄을 선다.
 *
 * <p>견주는 것은 둘이고 분모는 모두 40이다. 취소표 40장 가운데 끝내 빈 것과, 줄의 앞에서부터 센 40명 가운데 새치기당한 사람이다. 빈 좌석 하나를
 * 새치기당한 사람 다섯과 같게 쳐서 손해 하나로 합친다. 이 채점 기준과 상황 열({@link #SCENES})과 방식 아홉은 한 번도 돌려 보기 전에
 * 정했다. {@link #EXACT_FIT_IN_FRONT}와 뒤의 두 실험은 첫 결과를 본 뒤에 더했다.
 *
 * <p>답할 시간은 이 실험을 하던 때 서버의 것이다. 그 뒤로 서버는 밤을 빼고 최대 1시간을 준다(docs/adr/0004-count-from-notice.md).
 */
@Tag("lab")
@Tag("party")
class PartyLab {

    private static final int SHOWS = 400;
    private static final int PEOPLE_FOR_A_SEAT = 5;

    private static final Crowd CROWD = new Crowd("보통 (중앙값 3분)", 3, 1.2, 0.25, 0.7, 0.9);
    private static final OfferWindow WINDOW = Windows.sharing(Duration.ofMinutes(2), Duration.ofHours(8), 2);
    private static final int MAX_OFFERS = 2;

    private record Policy(String name, Allocation allocation) {
    }

    private static final Policy OURS = new Policy("앉을 수 있는 맨 앞사람에게", Allocation.OF_THE_SERVER);
    private static final Policy STRICT = keeping("엄격한 순번제", PartyLab::everySeat, since -> CLOSE);
    private static final Policy BESIDE_AN_OFFER =
            keeping("옆자리가 답을 기다릴 때만 비워 두기", PartyLab::besideAnOpenOffer, since -> CLOSE);
    private static final Policy EXACT_FIT_IN_FRONT =
            new Policy("길이가 꼭 맞는 일행이 앞의 20팀 안에 있으면 먼저 주기", floor -> exactFitFirst(floor, 20));
    private static final Policy STRICT_UNTIL_THE_LAST_DAY =
            keeping("마감 하루 전까지만 엄격한 순번제", PartyLab::everySeat, since -> CLOSE.minus(Duration.ofDays(1)));
    private static final List<Policy> POLICIES = List.of(OURS, STRICT,
            keeping("일행마다 한 곳만 비워 두기", PartyLab::oneBlock, since -> CLOSE),
            keeping("한 곳만 남은 시간의 절반까지", PartyLab::oneBlock,
                    since -> since.plus(Duration.between(since, CLOSE).dividedBy(2))),
            keeping("한 곳만 4시간까지", PartyLab::oneBlock, since -> since.plus(Duration.ofHours(4))),
            keeping("한 곳만 1시간까지", PartyLab::oneBlock, since -> since.plus(Duration.ofHours(1))),
            keeping("한 곳만 10분까지", PartyLab::oneBlock, since -> since.plus(Duration.ofMinutes(10))),
            BESIDE_AN_OFFER,
            new Policy("길이가 꼭 맞는 일행에게 먼저 주기", floor -> exactFitFirst(floor, Integer.MAX_VALUE)),
            EXACT_FIT_IN_FRONT);

    /** 한 번에 1, 2, 3, 4장을 사거나 기다리는 사람의 비율. */
    private record Mix(int one, int two, int three, int four) {

        private int draw(SplittableRandom random) {
            int percent = random.nextInt(one + two + three + four);
            return percent < one ? 1 : percent < one + two ? 2 : percent < one + two + three ? 3 : 4;
        }
    }

    /** 인터파크의 2018년 공연 예매. 한 번에 1장이 46%, 2장이 40%, 3장이 8%, 4장 이상이 6%였다. 나머지 비율은 지어낸 것이다. */
    private static final Mix USUAL = new Mix(46, 40, 8, 6);
    private static final Mix ONE_BY_ONE = new Mix(100, 0, 0, 0);
    private static final Mix MOSTLY_ALONE = new Mix(80, 16, 2, 2);
    private static final Mix COUPLES = new Mix(15, 75, 5, 5);
    private static final Mix FAMILIES = new Mix(10, 30, 25, 35);

    private static final Cancelling EVENLY = new Cancelling("하루에 고르게", 0);
    private static final Cancelling HALF_LATE = new Cancelling("절반은 마감 직전", 0.5);
    private static final Cancelling LATE = new Cancelling("거의 다 마감 직전", 0.9);
    private static final Cancelling TWO_WEEKS = new Cancelling("두 주에 고르게", 0, 14);

    /**
     * @param booked 처음에 팔린 예매. 예매는 통째로 취소된다.
     * @param waiting 줄을 선 사람들의 인원
     * @param rows 한 줄에 {@code seatsPerRow}석씩이고, 줄이 바뀌면 붙은 좌석이 아니다.
     * @param atStart 처음부터 서 있는 팀의 수. {@code later}팀은 그 뒤에 온다.
     */
    private record Scene(String name, Cancelling cancelling, Crowd crowd, Mix booked, Mix waiting, int rows, int seatsPerRow,
            int atStart, int later) {

        private Scene(String name, Cancelling cancelling, Mix booked, Mix waiting) {
            this(name, cancelling, CROWD, booked, waiting, 20, 20, 300, 100);
        }

        /** 줄만 짧다. */
        private Scene(String name, int atStart, int later) {
            this(name, HALF_LATE, CROWD, USUAL, USUAL, 20, 20, atStart, later);
        }

        private House house(long show) {
            SplittableRandom random = new SplittableRandom(show * 7_919 + 17);
            List<SeatBlock> bookings = new ArrayList<>();
            for (int row = 1; row <= rows; row++) {
                int seat = 1;
                while (seat <= seatsPerRow) {
                    int count = Math.min(booked.draw(random), seatsPerRow - seat + 1);
                    bookings.add(new SeatBlock(row * 1000 + seat, count));
                    seat += count;
                }
            }
            List<Integer> parties = IntStream.range(0, atStart + later).mapToObj(i -> waiting.draw(random)).toList();
            return new House(bookings, cancelled(bookings, new Random(random.nextLong())), parties, atStart);
        }

        /** 취소될 예매를 골라 좌석이 꼭 40개 나오게 한다. 넘치면 처음부터 다시 고른다. */
        private static List<SeatBlock> cancelled(List<SeatBlock> bookings, Random random) {
            List<SeatBlock> shuffled = new ArrayList<>(bookings);
            while (true) {
                Collections.shuffle(shuffled, random);
                int seats = 0;
                for (int i = 0; seats < CANCELLED_SEATS; i++) {
                    seats += shuffled.get(i).count();
                    if (seats == CANCELLED_SEATS) {
                        return List.copyOf(shuffled.subList(0, i + 1));
                    }
                }
            }
        }
    }

    private static final Scene BASE = new Scene("보통 공연. 절반은 마감 직전에 취소된다", HALF_LATE, USUAL, USUAL);
    private static final List<Scene> SCENES = List.of(BASE,
            new Scene("보통 공연. 취소가 하루에 고르다", EVENLY, USUAL, USUAL),
            new Scene("보통 공연. 거의 다 마감 직전에 취소된다", LATE, USUAL, USUAL),
            new Scene("혼자 오는 사람이 많다", HALF_LATE, MOSTLY_ALONE, MOSTLY_ALONE),
            new Scene("둘이 오는 사람이 많다", HALF_LATE, COUPLES, COUPLES),
            new Scene("가족 공연", HALF_LATE, FAMILIES, FAMILIES),
            new Scene("둘이 산 표가 나오는데 줄에는 혼자가 많다", HALF_LATE, COUPLES, MOSTLY_ALONE),
            new Scene("한 장씩 산 표가 나오는데 줄에는 둘이 많다", HALF_LATE, ONE_BY_ONE, COUPLES),
            new Scene("작은 공연장에서 취소가 많다", HALF_LATE, CROWD, USUAL, USUAL, 10, 10, 300, 100),
            new Scene("줄이 짧다", 30, 10));

    /**
     * 앞에서부터 센 40명에 드는 팀.
     *
     * @param people 40명 안에 든 사람 수. 마지막 팀만 다 들지 않을 수 있다.
     * @param hours 줄을 선 때부터 첫 제안까지. 받지 못했으면 마감까지다.
     * @param overtakenBy 뒤에 섰는데 먼저 제안받은 팀의 수
     */
    private record Front(int size, int people, boolean offered, double hours, int overtakenBy) {
    }

    /** 공연 하나의 결과. */
    private record Result(int empty, List<Front> front) {

        private double emptyPercent() {
            return 100.0 * empty / CANCELLED_SEATS;
        }

        /** 끝내 제안을 받지 못했는데 뒷사람은 받은 사람. 뒷사람도 받지 못했으면 새치기당한 것이 아니다. */
        private double passedPercent() {
            return 100.0 * front.stream().filter(party -> !party.offered() && party.overtakenBy() > 0)
                    .mapToInt(Front::people).sum() / CANCELLED_SEATS;
        }

        private double loss() {
            return emptyPercent() + passedPercent() / PEOPLE_FOR_A_SEAT;
        }
    }

    private record Row(Scene scene, Policy policy, List<Result> results) {

        private double average(ToDoubleFunction<Result> what) {
            return results.stream().mapToDouble(what).average().orElseThrow();
        }

        /** @param size 인원. 0이면 모두 */
        private double averageOfFront(int size, ToDoubleFunction<Front> what) {
            return results.stream().flatMap(result -> result.front().stream())
                    .filter(party -> size == 0 || party.size() == size).mapToDouble(what).average().orElse(Double.NaN);
        }

        /** 같은 공연끼리 견준 손해의 차이. */
        private double[] lossOver(Row other) {
            return IntStream.range(0, results.size())
                    .mapToDouble(show -> results.get(show).loss() - other.results.get(show).loss()).toArray();
        }
    }

    @Test
    void whoGetsASeatThatThePartyInFrontCannotUse() throws IOException {
        compare("party.csv", SCENES, POLICIES);
    }

    /** 줄의 길이가 취소표의 수와 비슷할 때만 방식이 갈리는가. 취소표는 어디서나 40장이다. */
    @Test
    void howShortDoesTheLineHaveToBe() throws IOException {
        compare("party-line.csv", Stream.of(12, 24, 48, 96, 192, 300).map(parties -> new Scene("처음에 " + parties + "팀이 서 있고 "
                + parties / 3 + "팀이 더 온다", parties, parties / 3)).toList(), List.of(OURS, BESIDE_AN_OFFER, EXACT_FIT_IN_FRONT));
    }

    /**
     * 하루짜리 공연에서는 비워 둔 좌석이 곧 버린 좌석이다. 마감이 멀면 늦게 팔릴 뿐이라 비워 두는 쪽이 나을 수 있다. 대신 줄이 천천히 줄어서, 앞에
     * 선 사람들의 마음이 식은 뒤에 차례가 온다.
     */
    @Test
    void isHoldingBetterWhenTheCloseIsFarAway() throws IOException {
        List<Scene> scenes = new ArrayList<>();
        for (double days : new double[] {Double.POSITIVE_INFINITY, 28, 14, 7}) {
            Crowd crowd = new Crowd(CROWD.name(), 3, 1.2, 0.25, 0.7, 0.9, days);
            String patience = Double.isInfinite(days) ? "마음이 식지 않는다" : "평균 %.0f일 만에 마음이 식는다".formatted(days);
            scenes.add(new Scene("보통 공연. " + patience, TWO_WEEKS, crowd, USUAL, USUAL, 20, 20, 300, 100));
            scenes.add(new Scene("한 장씩 산 표가 나오는데 줄에는 둘이 많다. " + patience, TWO_WEEKS, crowd, ONE_BY_ONE, COUPLES, 20, 20,
                    300, 100));
        }
        compare("party-weeks.csv", scenes,
                List.of(OURS, STRICT, STRICT_UNTIL_THE_LAST_DAY, BESIDE_AN_OFFER, EXACT_FIT_IN_FRONT));
    }

    private static void compare(String file, List<Scene> scenes, List<Policy> policies) throws IOException {
        List<Supplier<Row>> cases = scenes.stream().flatMap(scene ->
                policies.stream().map(policy -> (Supplier<Row>) () -> play(scene, policy))).toList();
        List<Row> rows = cases.parallelStream().map(Supplier::get).toList();
        Map<Scene, Row> ours = rows.stream().filter(row -> row.policy() == OURS)
                .collect(Collectors.toMap(Row::scene, Function.identity()));

        List<String> sizes = List.of("모두", "혼자", "둘", "셋", "넷");
        StringBuilder csv = new StringBuilder("상황,방식,끝내 빈 취소표(%),새치기당한 사람(%),손해(점),앉을 수 있는 맨 앞사람에게 줄 때와의 차이(점),"
                + "차이의 표준오차(점),");
        sizes.forEach(size -> csv.append("제안받지 못한 비율(%) ").append(size).append(','));
        sizes.forEach(size -> csv.append("첫 제안까지(시간) ").append(size).append(','));
        csv.append("먼저 제안받은 뒷팀\n");
        for (Row row : rows) {
            double[] over = row.lossOver(ours.get(row.scene()));
            csv.append("%s,%s,%.2f,%.2f,%.2f,%.2f,%.2f,".formatted(row.scene().name(), row.policy().name(),
                    row.average(Result::emptyPercent), row.average(Result::passedPercent), row.average(Result::loss),
                    mean(over), standardError(over)));
            for (int size = 0; size < sizes.size(); size++) {
                csv.append("%.1f,".formatted(row.averageOfFront(size, party -> party.offered() ? 0 : 100)));
            }
            for (int size = 0; size < sizes.size(); size++) {
                csv.append("%.1f,".formatted(row.averageOfFront(size, Front::hours)));
            }
            csv.append("%.1f%n".formatted(row.averageOfFront(0, Front::overtakenBy)));
        }
        System.out.println(csv);
        Files.writeString(Path.of("docs/results", file), csv);
    }

    /** 이 실험의 틀이 결과에 무엇을 보태지 않는지 본다. */
    @Test
    void theStrictOrderLetsNobodyPassAndOurRuleIsTheSameFromOutside() {
        assertThat(play(BASE, STRICT).results())
                .allSatisfy(result -> assertThat(result.front()).extracting(Front::overtakenBy).containsOnly(0));
        assertThat(play(BASE, new Policy("같은 규칙을 저장소 밖에서", PartyLab::firstWhoFits)).results())
                .isEqualTo(play(BASE, OURS).results());
    }

    private static Row play(Scene scene, Policy policy) {
        Rules rules = new Rules(WINDOW, MAX_OFFERS, policy.allocation());
        Instant start = scene.cancelling().start();
        return new Row(scene, policy, LongStream.range(0, SHOWS).mapToObj(show ->
                result(start, Simulation.run(show, scene.cancelling(), scene.crowd(), Notices.AT_ONCE, 0, scene.house(show),
                        rules))).toList());
    }

    private static Result result(Instant start, Outcome outcome) {
        Map<Long, Instant> firstOffer = new HashMap<>();
        outcome.after().assignments().stream().filter(assignment -> assignment.waitingId() != null).forEach(offer ->
                firstOffer.merge(offer.waitingId(), offer.offeredAt(), (one, other) -> one.isBefore(other) ? one : other));
        List<Front> front = new ArrayList<>();
        int people = 0;
        for (Waiting waiting : outcome.after().waitings()) {
            if (people == CANCELLED_SEATS || waiting.joinedAt().isAfter(start)) {
                break;
            }
            int counted = Math.min(waiting.partySize(), CANCELLED_SEATS - people);
            people += counted;
            Instant offered = firstOffer.getOrDefault(waiting.id(), CLOSE);
            int overtakenBy = (int) firstOffer.entrySet().stream()
                    .filter(other -> other.getKey() > waiting.id() && other.getValue().isBefore(offered)).count();
            front.add(new Front(waiting.partySize(), counted, firstOffer.containsKey(waiting.id()),
                    Duration.between(start, offered).toMillis() / 3_600_000.0, overtakenBy));
        }
        int empty = (int) outcome.after().seats().stream().filter(seat -> seat.emptySince() != null).count();
        return new Result(empty, front);
    }

    private static double mean(double[] values) {
        return IntStream.range(0, values.length).mapToDouble(i -> values[i]).average().orElseThrow();
    }

    private static double standardError(double[] values) {
        double mean = mean(values);
        double squares = IntStream.range(0, values.length).mapToDouble(i -> (values[i] - mean) * (values[i] - mean)).sum();
        return Math.sqrt(squares / (values.length - 1) / values.length);
    }

    // ---- 방식

    private static Optional<Match> firstWhoFits(Floor floor) {
        if (floor.empty().isEmpty()) {
            return Optional.empty();
        }
        for (Waiting waiting : floor.line()) {
            Optional<SeatBlock> seats = floor.seatsFor(waiting, floor.empty());
            if (seats.isPresent()) {
                return Optional.of(new Match(seats.get(), waiting));
            }
        }
        return Optional.empty();
    }

    /**
     * 이어진 빈 좌석을 되도록 쪼개지 않는다. 길이가 꼭 맞는 일행이 앞의 {@code lookahead}팀 안에 있으면 그 앞에 누가 있든 그 일행에게 주고, 없을 때만
     * 앉을 수 있는 맨 앞사람에게 준다.
     */
    private static Optional<Match> exactFitFirst(Floor floor, int lookahead) {
        List<SeatBlock> runs = new ArrayList<>();
        for (int position : floor.empty().keySet()) {
            if (!runs.isEmpty() && runs.getLast().last() == position - 1) {
                runs.add(new SeatBlock(runs.getLast().first(), runs.removeLast().count() + 1));
            } else {
                runs.add(new SeatBlock(position, 1));
            }
        }
        if (runs.isEmpty()) {
            return Optional.empty();
        }
        int looked = 0;
        for (Waiting waiting : floor.line()) {
            if (looked++ == lookahead) {
                break;
            }
            for (SeatBlock run : runs) {
                if (run.count() == waiting.partySize() && floor.blocksAround(waiting, run.first()).contains(run)) {
                    return Optional.of(new Match(run, waiting));
                }
            }
        }
        return firstWhoFits(floor);
    }

    /** 앞에 선 일행을 위해 비워 둘 좌석을 고르는 법. 줄을 앞에서부터 보다가 앉을 수 없는 일행을 만날 때마다 묻는다. */
    private interface Keeping {
        Collection<Integer> keep(Floor floor, Waiting waiting, NavigableMap<Integer, Instant> free);
    }

    /**
     * 줄의 앞에서부터, 앉을 수 있으면 주고, 앉을 수 없으면 {@code keeping}이 고른 좌석을 뒷사람에게 주지 않는다.
     *
     * @param until 좌석이 빈 때를 받아, 언제까지 비워 둘지 정한다.
     */
    private static Policy keeping(String name, Keeping keeping, UnaryOperator<Instant> until) {
        return new Policy(name, new Allocation() {
            @Override
            public Optional<Match> next(Floor floor) {
                NavigableMap<Integer, Instant> free = new TreeMap<>(floor.empty());
                for (Waiting waiting : floor.line()) {
                    if (free.isEmpty()) {
                        break;
                    }
                    Optional<SeatBlock> seats = floor.seatsFor(waiting, free);
                    if (seats.isPresent()) {
                        return Optional.of(new Match(seats.get(), waiting));
                    }
                    List.copyOf(keeping.keep(floor, waiting, free)).stream()
                            .filter(position -> floor.now().isBefore(until.apply(free.get(position)))).forEach(free::remove);
                }
                return Optional.empty();
            }

            @Override
            public Optional<Instant> letsGoOf(Instant emptySince) {
                return Optional.of(until.apply(emptySince)).filter(at -> at.isBefore(CLOSE));
            }
        });
    }

    /** 옆자리가 비기만 하면 쓸 수 있는 빈 좌석을 모두 남긴다. 맨 앞 일행이 앉을 때까지 뒷사람은 아무것도 받지 못한다. */
    private static Collection<Integer> everySeat(Floor floor, Waiting waiting, NavigableMap<Integer, Instant> free) {
        return free.keySet().stream().filter(position -> !floor.blocksAround(waiting, position).isEmpty()).toList();
    }

    /** 일행마다 앉을 묶음 하나만 남긴다. 빈 좌석이 가장 많이 든 묶음이다. 나머지 좌석은 뒷사람이 받는다. */
    private static Collection<Integer> oneBlock(Floor floor, Waiting waiting, NavigableMap<Integer, Instant> free) {
        return oneBlock(floor, waiting, free, block -> true);
    }

    /** 묶음 하나만 남기되, 아직 비지 않은 옆자리가 모두 누군가의 답을 기다리는 중일 때만이다. 그 답이 나오면 비워 두기도 끝난다. */
    private static Collection<Integer> besideAnOpenOffer(Floor floor, Waiting waiting,
            NavigableMap<Integer, Instant> free) {
        return oneBlock(floor, waiting, free, block -> positions(block).allMatch(position ->
                free.containsKey(position) || floor.isOffered(position)));
    }

    private static Collection<Integer> oneBlock(Floor floor, Waiting waiting, NavigableMap<Integer, Instant> free,
            Predicate<SeatBlock> hopeful) {
        return free.keySet().stream().flatMap(position -> floor.blocksAround(waiting, position).stream()).filter(hopeful)
                .max(Comparator.<SeatBlock>comparingLong(block -> positions(block).filter(free::containsKey).count())
                        .thenComparing(SeatBlock::first, Comparator.reverseOrder()))
                .map(block -> positions(block).filter(free::containsKey).boxed().toList()).orElse(List.of());
    }

    private static IntStream positions(SeatBlock block) {
        return IntStream.rangeClosed(block.first(), block.last());
    }
}
