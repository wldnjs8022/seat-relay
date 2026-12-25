package com.seatrelay.lab;

import static com.seatrelay.lab.Simulation.CANCELLED_SEATS;
import static com.seatrelay.lab.Simulation.CLOSE;
import static org.assertj.core.api.Assertions.assertThat;

import com.seatrelay.lab.OfferWindowLab.Policy;
import com.seatrelay.lab.Simulation.Allocation;
import com.seatrelay.lab.Simulation.Answer;
import com.seatrelay.lab.Simulation.Cancelling;
import com.seatrelay.lab.Simulation.Counting;
import com.seatrelay.lab.Simulation.House;
import com.seatrelay.lab.Simulation.Notices;
import com.seatrelay.lab.Simulation.Outcome;
import com.seatrelay.lab.Simulation.People;
import com.seatrelay.lab.Simulation.Reaction;
import com.seatrelay.lab.Simulation.Rules;
import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.AssignmentStatus;
import com.seatrelay.relay.Night;
import com.seatrelay.relay.OfferWindow;
import com.seatrelay.relay.RelayPromises;
import com.seatrelay.relay.SeatBlock;
import com.seatrelay.relay.WaitingStatus;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToDoubleFunction;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.DoubleStream;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 실험 6. 답할 시간을 언제부터 셀까. 제안한 때부터 세는 것과, 알린 때부터 세되 기다려 주는 데 상한을 두는 것을 견준다. 그 전에 밤에는 시간을 세지
 * 않는 것이 나은지 본다.
 *
 * <p>상황과 방식과 채점 기준과 고르는 법은 한 번도 돌려 보기 전에 정했다(docs/adr/0004-count-from-notice.md). 규칙은 서버와 같은 코드다. 알림이 언제 나가는지,
 * 끝내 알릴 수 없는 사람이 누구인지는 방식과 상관없이 같다.
 */
@Tag("lab")
@Tag("counting")
class CountingLab {

    /** 앞의 번호는 실험 3과 5가 썼다. */
    private static final int FIRST_SHOW = 1000;
    private static final int SHOWS = 1000;
    private static final int MAX_OFFERS = 2;
    private static final Duration MIN = Duration.ofMinutes(2);
    /** 자정부터 8시까지. 공연 마감이 세계시 18시라서 밤도 세계시로 센다. */
    private static final Night NIGHT = nightFrom(LocalTime.MIDNIGHT);
    /** application.yml과 같은 값. 밤 실험에서 골랐고, 언제부터 셀지 견줄 때 모든 방식이 함께 쓴다. */
    private static final OfferWindow WINDOW = new OfferWindow(MIN, Duration.ofHours(1), 2, NIGHT, Duration.ZERO);
    private static final House HOUSE = House.ofSingles();

    private static final List<Cancelling> CANCELLINGS = List.of(
            new Cancelling("하루에 고르게", 0), new Cancelling("절반은 마감 직전", 0.5), new Cancelling("거의 다 마감 직전", 0.9));
    private static final Folk QUICK = new Folk("바로 보는 사람들 (중앙값 1분)", 1, 0.15, 0.9, 0);
    private static final Folk USUAL = new Folk("보통 (중앙값 3분)", 3, 0.25, 0.9, 0);
    private static final Folk SLOW = new Folk("늦게 보는 사람들 (중앙값 10분)", 10, 0.35, 0.9, 0);
    private static final Folk AWAKE = new Folk("보통인데 밤에도 보는 사람들 (중앙값 3분)", 3, 0.25, 0, 0);
    private static final Folk ALL_HOURS = new Folk("보통인데 밤 10시에서 새벽 2시 사이에 자는 사람들 (중앙값 3분)", 3, 0.25, 0.9, 2);

    // ---- 사람

    /** 난수는 쓰임마다 따로 뽑는다. 방식이 달라도 같은 사람은 같은 일을 겪는다. */
    private enum Dice {
        REACTION, DELAY, REACHABLE, SLEEP, OUTAGE;

        private SplittableRandom of(long show, int person, int nth) {
            return new SplittableRandom(((show * 1000 + person) * 100 + nth) * values().length + ordinal());
        }
    }

    /**
     * 실험 3의 사람들에서 둘을 고쳤다. 밤에 자는 사람인지는 알림마다가 아니라 사람마다 한 번 정한다. 그리고 자는 동안에는 반응 시간도 흐르지 않는다.
     * 밤 11시 50분에 받고 30분이 걸릴 사람은 0시 20분이 아니라 8시 20분에 답한다.
     *
     * @param sleeps 밤에 여덟 시간 자는 사람의 비율
     * @param bedtimes 0이면 모두 자정에 잔다. 2면 사람마다 밤 10시에서 새벽 2시 사이에 잔다.
     */
    private record Folk(String name, double medianMinutes, double neverSees, double sleeps, double bedtimes) implements People {

        @Override
        public Reaction react(long show, int person, int nth, Duration waited, Instant toldAt) {
            SplittableRandom random = Dice.REACTION.of(show, person, nth);
            boolean sees = random.nextDouble() >= neverSees;
            boolean willing = random.nextDouble() < 0.7;
            Duration busy = logNormal(medianMinutes, random);
            return new Reaction(!sees ? Answer.NOTHING : willing ? Answer.ACCEPT : Answer.DECLINE,
                    asleep(show, person).after(toldAt, busy));
        }

        /** 이 사람이 자는 시간. */
        private Night asleep(long show, int person) {
            SplittableRandom random = Dice.SLEEP.of(show, person, 0);
            boolean sleeper = random.nextDouble() < sleeps;
            Duration afterMidnight = Duration.ofMillis((long) ((2 * random.nextDouble() - 1) * bedtimes * 3_600_000));
            return sleeper ? nightFrom(LocalTime.MIDNIGHT.plus(afterMidnight)) : Night.NONE;
        }
    }

    private static Night nightFrom(LocalTime bedtime) {
        return new Night(bedtime, bedtime.plusHours(8), ZoneOffset.UTC);
    }

    /** 폭 1.2. 열에 한 번은 중앙값의 4.7배가 넘는다. */
    private static Duration logNormal(double medianMinutes, SplittableRandom random) {
        return Duration.ofMillis((long) (medianMinutes * Math.exp(1.2 * Simulation.gaussian(random)) * 60_000));
    }

    // ---- 알림이 나가는 모습

    /** 통신사가 멎어 있는 동안. */
    private record Outage(Instant from, Instant until) {
    }

    /** 멎었다가 살아나면 그사이의 알림은 30초 안에 나간다. 공연 마감까지 살아나지 않으면 나가지 않는다. */
    private record Weather(String name, Notices notices, LongFunction<Outage> outage) {

        private static final Notices WITHIN_A_SECOND = (show, person, nth, offeredAt) ->
                Optional.of(offeredAt.plusMillis(Dice.DELAY.of(show, person, nth).nextInt(1000)));
        private static final LongFunction<Outage> NONE = show -> new Outage(CLOSE, CLOSE);

        private static Weather stopping(String name, LongFunction<Outage> outage) {
            return new Weather(name, WITHIN_A_SECOND, outage);
        }

        /** 마감 앞의 한 시간 가운데 공연마다 고르게 뽑은 때에 살아난다. 그때까지 {@code length} 동안 멎어 있었다. */
        private static Weather recoversInTheLastHour(String name, Duration length) {
            return stopping(name, show -> {
                Instant recovers = CLOSE.minusMillis((long) (Dice.OUTAGE.of(show, 0, 0).nextDouble() * 3_600_000));
                return new Outage(recovers.minus(length), recovers);
            });
        }

        private Optional<Instant> goesOut(long show, int person, int nth, Instant offeredAt) {
            Instant at = notices.goesOut(show, person, nth, offeredAt).orElseThrow();
            Outage outage = outage().apply(show);
            boolean stopped = !at.isBefore(outage.from()) && at.isBefore(outage.until());
            Instant sent = stopped ? outage.until().plusMillis(Dice.DELAY.of(show, person, nth).nextInt(30_000)) : at;
            return Optional.of(sent).filter(CLOSE::isAfter);
        }
    }

    private static final Weather AT_ONCE = new Weather("바로 나간다", Weather.WITHIN_A_SECOND, Weather.NONE);
    private static final Weather DELAYED = new Weather("많이 밀린다 (중앙값 10분)", (show, person, nth, offeredAt) ->
            Optional.of(offeredAt.plus(logNormal(10, Dice.DELAY.of(show, person, nth)))), Weather.NONE);
    private static final Weather STOPS_LATE = Weather.recoversInTheLastHour("마감 전에 1시간 멎는다", Duration.ofHours(1));
    private static final Weather STOPS_AT_NIGHT = Weather.stopping("밤 10시부터 아침 9시까지 멎는다", show ->
            new Outage(CLOSE.minus(Duration.ofHours(20)), CLOSE.minus(Duration.ofHours(9))));
    private static final List<Weather> WEATHERS = List.of(AT_ONCE, DELAYED, STOPS_LATE, STOPS_AT_NIGHT);
    /** 채점하지 않는다. 언제부터 세든 결과가 같아야 한다. */
    private static final Weather NEVER_RECOVERS = Weather.stopping("마감 1시간 전에 멎어 살아나지 않는다", show ->
            new Outage(CLOSE.minus(Duration.ofHours(1)), CLOSE));

    /** @param unreachable 번호가 틀렸거나 받기를 막아 두어 끝내 알릴 수 없는 사람의 비율 */
    private record Situation(Weather weather, double unreachable, Cancelling cancelling, Folk people) {

        private boolean canTell(long show, int person) {
            return Dice.REACHABLE.of(show, person, 0).nextDouble() >= unreachable;
        }

        private Outcome run(long show, Way way) {
            return Simulation.run(show, cancelling, people, (number, person, nth, offeredAt) -> canTell(number, person)
                    ? weather.goesOut(number, person, nth, offeredAt) : Optional.empty(), 0, HOUSE,
                    rules(WINDOW, way.counting().apply(weather.outage().apply(show))));
        }

        /**
         * 차례였던 사람. 알림이 모두 곧바로 닿고 모두 곧바로 답했다면 표를 얻었을 사람이다. 끝내 보지 않을 사람과 알릴 수 없는 사람은 제안받자마자 줄에서
         * 나간다.
         */
        private Set<String> whoseTurn(long show) {
            People atOnce = (number, person, nth, waited, toldAt) -> {
                Answer answer = people.react(number, person, nth, waited, toldAt).answer();
                return new Reaction(answer == Answer.NOTHING || !canTell(number, person) ? Answer.LEAVE : answer, toldAt);
            };
            return resold(Simulation.run(show, cancelling, atOnce, Notices.AT_ONCE, 0, HOUSE,
                    rules(WINDOW, Counting.FROM_THE_OFFER))).map(Assignment::userId).collect(Collectors.toSet());
        }
    }

    private static Rules rules(OfferWindow window, Counting counting) {
        return new Rules(window, MAX_OFFERS, Allocation.OF_THE_SERVER, counting);
    }

    /** 줄에 선 사람이 받은 표. */
    private static Stream<Assignment> resold(Outcome outcome) {
        return outcome.after().assignments().stream().filter(assignment -> assignment.waitingId() != null
                && assignment.status() == AssignmentStatus.CONFIRMED);
    }

    private static List<Situation> situations(List<Weather> weathers, double... unreachable) {
        return weathers.stream().flatMap(weather -> DoubleStream.of(unreachable).boxed().flatMap(share ->
                CANCELLINGS.stream().flatMap(cancelling -> Stream.of(QUICK, USUAL, SLOW).map(people ->
                        new Situation(weather, share, cancelling, people))))).toList();
    }

    // ---- 세는 방식

    /** @param counting 그 공연에서 통신사가 멎는 때를 받는다. 그것을 쓰는 방식은 {@link #KNOWS_THE_OUTAGE}뿐이다. */
    private record Way(String family, String name, Function<Outage, Counting> counting) {

        private Way(String family, String name, Counting counting) {
            this(family, name, outage -> counting);
        }
    }

    /** {@code start}부터 세었을 때의 마감. 답할 시간을 정하는 규칙은 서버의 것이다. */
    private static Instant from(Instant start) {
        return WINDOW.expiresAt(start, CLOSE).orElse(CLOSE);
    }

    /** 알린 때부터 센다. {@code wait}까지 알리지 못하면 다음 사람에게 넘긴다. */
    private static Counting passOnAfter(UnaryOperator<Duration> wait) {
        return new Counting() {
            @Override
            public Instant untold(Instant offeredAt, Instant expiresAt) {
                Instant until = offeredAt.plus(wait.apply(Duration.between(offeredAt, expiresAt)));
                return Duration.between(until, CLOSE).compareTo(MIN) < 0 ? CLOSE : until;
            }

            @Override
            public Instant told(Assignment offer, Instant toldAt) {
                return from(toldAt);
            }
        };
    }

    /** 알린 때부터 센다. {@code wait}까지 알리지 못하면 알리지 못한 채로 세기 시작한다. */
    private static Counting startAnywayAfter(UnaryOperator<Duration> wait) {
        return new Counting() {
            @Override
            public Instant untold(Instant offeredAt, Instant expiresAt) {
                return from(offeredAt.plus(wait.apply(Duration.between(offeredAt, expiresAt))));
            }

            @Override
            public Instant told(Assignment offer, Instant toldAt) {
                Instant fresh = from(toldAt);
                return fresh.isBefore(offer.expiresAt()) ? fresh : offer.expiresAt();
            }
        };
    }

    /** 세는 것은 같고, 알리지 못한 사람도 줄에서 뺀다. */
    private static Counting butUntoldLeave(Counting counting) {
        return new Counting() {
            @Override
            public Instant untold(Instant offeredAt, Instant expiresAt) {
                return counting.untold(offeredAt, expiresAt);
            }

            @Override
            public Instant told(Assignment offer, Instant toldAt) {
                return counting.told(offer, toldAt);
            }

            @Override
            public boolean untoldKeepTheirPlace() {
                return false;
            }
        };
    }

    private static final Counting WAIT_FOR_EVER = new Counting() {
        @Override
        public Instant untold(Instant offeredAt, Instant expiresAt) {
            return CLOSE;
        }

        @Override
        public Instant told(Assignment offer, Instant toldAt) {
            return from(toldAt);
        }
    };

    /** 만들 수 없는 방식. 통신사가 멎고 살아나는 때를 서버가 정확히 안다고 치고, 멎은 동안 낸 제안은 살아난 때 제안한 것으로 센다. */
    private static final Way KNOWS_THE_OUTAGE = new Way("-", "제안한 때부터, 통신사가 멎은 동안은 빼고 센다", outage ->
            new Counting() {
                @Override
                public Instant untold(Instant offeredAt, Instant expiresAt) {
                    boolean stopped = !offeredAt.isBefore(outage.from()) && offeredAt.isBefore(outage.until());
                    return stopped ? from(outage.until()) : expiresAt;
                }
            });

    /** application.yml과 같은 값. */
    private static final OfferWindow OF_THE_SERVER = new OfferWindow(MIN, WINDOW.max(), 2, NIGHT, Duration.ofMinutes(5));

    /**
     * 고른 방식을 서버가 실제로 하는 대로. 제안한 때부터 센 마감을 적어 두고, 알릴 때까지 5.5초마다 보내 보면서 그때마다 마감을 미룰지 정한다. 결과를
     * 본 뒤에 더했다.
     */
    private static final Way AS_THE_SERVER_DOES = new Way("-", "서버가 하는 대로", new Counting() {
        @Override
        public Instant untold(Instant offeredAt, Instant expiresAt) {
            return triedUntil(CLOSE, offeredAt);
        }

        @Override
        public Instant told(Assignment offer, Instant toldAt) {
            return OF_THE_SERVER.whenTold(offer.offeredAt(), triedUntil(toldAt, offer.offeredAt()), toldAt, CLOSE);
        }

        /** {@code until}이 되기 전까지 보내 보다가 알리지 못했을 때의 마감. */
        private Instant triedUntil(Instant until, Instant offeredAt) {
            Instant expiresAt = from(offeredAt);
            for (Instant now = offeredAt; now.isBefore(until) && !now.plus(WINDOW.leastToAnswer()).isAfter(expiresAt);
                    now = now.plusMillis(5500)) {
                expiresAt = OF_THE_SERVER.whenTold(offeredAt, expiresAt, now, CLOSE);
                if (now.isAfter(offeredAt.plus(OF_THE_SERVER.noticeGrace()))) {
                    break;
                }
            }
            return expiresAt;
        }
    });

    private static final Way LEAVE =
            new Way("가", "제안한 때부터, 알리지 못한 사람도 줄에서 뺀다", butUntoldLeave(Counting.FROM_THE_OFFER));
    private static final Way KEEP = new Way("가", "제안한 때부터, 알리지 못한 사람은 순번을 지킨다", Counting.FROM_THE_OFFER);

    /** 견주는 방식 열일곱. */
    private static final List<Way> WAYS = ways();
    /** 겨루지 않는 방식 셋까지 더한 것. */
    private static final List<Way> ALL = Stream.concat(WAYS.stream(), Stream.of(KNOWS_THE_OUTAGE,
            new Way("-", "알린 때부터, 5분이 지나면 못 알렸어도 센다. 알리지 못한 사람도 줄에서 뺀다",
                    butUntoldLeave(startAnywayAfter(window -> Duration.ofMinutes(5)))), AS_THE_SERVER_DOES)).toList();

    private static List<Way> ways() {
        Map<String, UnaryOperator<Duration>> waits = new LinkedHashMap<>();
        for (int minutes : new int[] {1, 5, 10, 30}) {
            waits.put(minutes + "분", window -> Duration.ofMinutes(minutes));
        }
        waits.put("2시간", window -> Duration.ofHours(2));
        waits.put("답할 시간의 절반", window -> window.dividedBy(2));
        waits.put("답할 시간만큼", window -> window);
        List<Way> ways = new ArrayList<>(List.of(LEAVE, KEEP));
        waits.forEach((name, wait) ->
                ways.add(new Way("나", "알린 때부터, " + name + " 안에 못 알리면 다음 사람에게", passOnAfter(wait))));
        waits.forEach((name, wait) ->
                ways.add(new Way("다", "알린 때부터, " + name + "이 지나면 못 알렸어도 센다", startAnywayAfter(wait))));
        ways.add(new Way("라", "알린 때부터, 끝까지 기다린다", WAIT_FOR_EVER));
        return List.copyOf(ways);
    }

    // ---- 채점

    /** 놓친 사람 하나의 무게(점). 빈 취소표 한 장은 2.5점이다. 40장 가운데 빈 표 1%p와 놓친 사람 5%p가 저마다 1점이고, ADR 0003과 같다. */
    private static final double PASSED = 0.5;

    /**
     * 공연 하나의 결과.
     *
     * @param empty 공연 마감에 주인이 없는 취소표
     * @param passed 차례였던 사람이 아닌 사람에게 간 취소표
     * @param untold 알리지 못하고 끝난 제안
     * @param dropped 알리지 못한 제안 때문에 줄에서 빠진 사람
     */
    private record Score(int empty, int passed, int untold, int dropped) {

        private double loss(double weightOfPassed) {
            return 2.5 * empty + weightOfPassed * passed;
        }
    }

    private static Score score(Set<String> whoseTurn, Outcome outcome) {
        Map<Long, Long> lastOffer = new HashMap<>();
        int untold = 0;
        for (Assignment offer : outcome.after().assignments()) {
            if (offer.waitingId() != null) {
                lastOffer.merge(offer.waitingId(), offer.id(), Math::max);
                untold += outcome.told().contains(offer.id()) ? 0 : 1;
            }
        }
        int dropped = (int) outcome.after().waitings().stream().filter(waiting -> waiting.status() == WaitingStatus.LAPSED
                && !outcome.told().contains(lastOffer.get(waiting.id()))).count();
        return new Score(CANCELLED_SEATS - (int) resold(outcome).count(),
                (int) resold(outcome).filter(ticket -> !whoseTurn.contains(ticket.userId())).count(), untold, dropped);
    }

    /** 상황 하나를 모든 방식으로 돌린 결과. 방식마다, 공연마다 하나씩이다. */
    private record Row(Situation situation, Map<Way, Score[]> scores) {

        private double mean(Way way, ToDoubleFunction<Score> value) {
            return Stream.of(scores.get(way)).mapToDouble(value).average().orElseThrow();
        }

        private double loss(Way way, double weightOfPassed) {
            return mean(way, score -> score.loss(weightOfPassed));
        }

        /** 같은 공연끼리 뺀 손해의 표준오차. */
        private double standardError(Way way, Way other) {
            return CountingLab.standardError(IntStream.range(0, SHOWS).mapToDouble(show ->
                    scores.get(way)[show].loss(PASSED) - scores.get(other)[show].loss(PASSED)).toArray());
        }
    }

    private static double standardError(double[] values) {
        double mean = DoubleStream.of(values).average().orElseThrow();
        return Math.sqrt(DoubleStream.of(values).map(value -> (value - mean) * (value - mean)).sum()
                / (values.length - 1) / values.length);
    }

    private static List<Row> play(List<Situation> situations, List<Way> ways) {
        List<Row> rows = situations.stream().map(situation ->
                new Row(situation, ways.stream().collect(Collectors.toMap(way -> way, way -> new Score[SHOWS])))).toList();
        IntStream.range(0, rows.size() * SHOWS).parallel().forEach(job -> {
            Row row = rows.get(job / SHOWS);
            long show = FIRST_SHOW + job % SHOWS;
            Set<String> whoseTurn = row.situation().whoseTurn(show);
            for (Way way : ways) {
                Outcome outcome = row.situation().run(show, way);
                keepsItsPromises(show, outcome);
                row.scores().get(way)[job % SHOWS] = score(whoseTurn, outcome);
            }
        });
        return rows;
    }

    /** 규칙을 바꿔 가며 돌리므로 바꾼 규칙도 약속을 지키는지 앞의 열 공연에서 본다. */
    private static void keepsItsPromises(long show, Outcome outcome) {
        if (show < FIRST_SHOW + 10) {
            assertThat(RelayPromises.broken(outcome.after(), MIN, MAX_OFFERS)).as("show %d", show).isEmpty();
        }
    }

    /** 방식마다, 상황마다 가장 좋은 방식보다 얼마나 더 잃었는지 보고 그 가운데 가장 큰 것. */
    private static Map<Way, Double> worstDifferences(List<Row> rows, List<Way> ways, double weightOfPassed) {
        Map<Way, Double> worst = new LinkedHashMap<>();
        for (Row row : rows) {
            double best = WAYS.stream().mapToDouble(way -> row.loss(way, weightOfPassed)).min().orElseThrow();
            ways.forEach(way -> worst.merge(way, row.loss(way, weightOfPassed) - best, Math::max));
        }
        return worst;
    }

    /**
     * 갈래마다 가장 나쁜 차이가 가장 작은 방식 하나씩. 단순한 갈래부터다. 가 갈래는 답할 수 없었던 사람을 빼지 않는 쪽이되, 그것이 1점 넘게 나쁘면
     * 빼는 쪽이다.
     */
    private static List<Way> best(Map<Way, Double> worst) {
        return Stream.of("가", "다", "나", "라").map(family -> !family.equals("가")
                ? WAYS.stream().filter(way -> way.family().equals(family)).min(Comparator.comparing(worst::get)).orElseThrow()
                : worst.get(KEEP) > worst.get(LEAVE) + 1 ? LEAVE : KEEP).toList();
    }

    /** 갈래마다 뽑힌 넷 가운데 가장 작은 값보다 1점 넘게 크지 않은 것들에서 가장 단순한 것. */
    private static Way choose(Map<Way, Double> worst) {
        List<Way> best = best(worst);
        double smallest = best.stream().mapToDouble(worst::get).min().orElseThrow();
        return best.stream().filter(way -> worst.get(way) <= smallest + 1).findFirst().orElseThrow();
    }

    /** 채점하는 상황 일흔둘. 두 테스트가 함께 쓰므로 한 번만 돌린다. */
    private static final class Scored {
        private static final List<Row> ROWS = play(situations(WEATHERS, 0, 0.05), ALL);
    }

    @Test
    void whenShouldTheClockStart() throws IOException {
        List<Row> rows = Scored.ROWS;
        // 언제부터 세든 같아야 하는 상황. 다르면 재는 법이나 코드가 틀린 것이다.
        List<Row> controls = Stream.concat(play(situations(List.of(NEVER_RECOVERS), 0), ALL).stream(),
                rows.stream().filter(row -> row.situation().weather() == AT_ONCE && row.situation().unreachable() == 0)).toList();
        for (Row row : controls) {
            double[] losses = WAYS.stream().mapToDouble(way -> row.loss(way, PASSED)).toArray();
            assertThat(DoubleStream.of(losses).max().orElseThrow() - DoubleStream.of(losses).min().orElseThrow())
                    .as(row.situation().toString()).isLessThan(0.2);
        }

        StringBuilder csv = new StringBuilder("알림,끝내 알릴 수 없는 사람(%),취소가 나오는 때,사람들,세는 방식,끝내 빈 취소표(%),놓친 사람(%),"
                + "손해(점),순번을 지키는 방식과의 차이(점),그 표준오차,알리지 못하고 끝난 제안(공연마다),알리지 못해 줄에서 빠진 사람(공연마다)\n");
        Stream.concat(rows.stream(), controls.stream().filter(row -> row.situation().weather() == NEVER_RECOVERS))
                .forEach(row -> ALL.forEach(way -> csv.append(line(row, way))));
        Files.writeString(Path.of("docs/results/counting.csv"), csv);

        Map<Way, Double> worst = worstDifferences(rows, ALL, PASSED);
        Map<Way, Double> lighter = worstDifferences(rows, ALL, PASSED / 2);
        Map<Way, Double> heavier = worstDifferences(rows, ALL, PASSED * 2.5);
        Way chosen = choose(worst);
        StringBuilder choice = new StringBuilder("갈래,세는 방식,가장 나쁜 차이(점),놓친 사람의 무게가 절반이면,2.5배면,손해의 평균(점),"
                + "순번을 지키는 방식과의 차이의 표준오차 가운데 가장 큰 것,고른 방식과의 차이의 표준오차 가운데 가장 큰 것\n");
        for (Way way : ALL) {
            choice.append("%s,\"%s\",%.2f,%.2f,%.2f,%.2f,%.3f,%.3f%n".formatted(way.family(), way.name(), worst.get(way),
                    lighter.get(way), heavier.get(way),
                    rows.stream().mapToDouble(row -> row.loss(way, PASSED)).average().orElseThrow(),
                    largestError(rows, way, KEEP), largestError(rows, way, chosen)));
        }
        Files.writeString(Path.of("docs/results/counting-choice.csv"), choice);
        System.out.println(choice);
        System.out.println("chosen: " + chosen.name() + " / lighter: " + choose(lighter).name() + " / heavier: "
                + choose(heavier).name());
        // application.yml의 notice-grace
        assertThat(chosen.name()).isEqualTo("알린 때부터, 5분이 지나면 못 알렸어도 센다");
        // 고를 때 견준 둘의 차이가 이보다 크게 흔들리면 공연 1,000개로는 모자란다.
        assertThat(best(worst)).allSatisfy(way -> assertThat(largestError(rows, way, chosen)).isLessThan(0.25));
    }

    private static double largestError(List<Row> rows, Way way, Way other) {
        return rows.stream().mapToDouble(row -> row.standardError(way, other)).max().orElseThrow();
    }

    /** 세상을 바꿔 다시 골라 본다. 답이 바뀌어도 고른 방식을 바꾸지 않기로 미리 정했다. 고른 방식이 어떤 가정에 기대는지 적어 두려는 것이다. */
    @Test
    void wouldTheAnswerChangeInAnotherWorld() throws IOException {
        Map<String, List<Row>> worlds = new LinkedHashMap<>();
        worlds.put("그대로", Scored.ROWS);
        WEATHERS.forEach(weather -> worlds.put("'" + weather.name() + "'가 없다면",
                scoredWhere(situation -> situation.weather() != weather)));
        for (double share : new double[] {0.02, 0.1, 0.2}) {
            worlds.put("끝내 알릴 수 없는 사람이 5%%가 아니라 %.0f%%라면".formatted(100 * share),
                    and(scoredWhere(situation -> situation.unreachable() == 0), play(situations(WEATHERS, share), WAYS)));
        }
        Map.of("30분", Duration.ofMinutes(30), "2시간", Duration.ofHours(2)).entrySet().stream().sorted(Map.Entry.comparingByValue())
                .forEach(length -> worlds.put("마감 전에 1시간이 아니라 " + length.getKey() + " 멎는다면",
                        and(scoredWhere(situation -> situation.weather() != STOPS_LATE), play(situations(List.of(
                                Weather.recoversInTheLastHour(length.getKey(), length.getValue())), 0, 0.05), WAYS))));

        Way chosen = choose(worstDifferences(Scored.ROWS, WAYS, PASSED));
        StringBuilder csv = new StringBuilder("바꾼 것,다시 고른 방식,그 차이(점),이미 고른 방식의 차이(점),"
                + "가 갈래에서 가장 나은 것,그 차이(점),다 갈래,그 차이(점),나 갈래,그 차이(점),라 갈래의 차이(점)\n");
        worlds.forEach((name, rows) -> {
            Map<Way, Double> worst = worstDifferences(rows, WAYS, PASSED);
            List<Way> best = best(worst);
            csv.append("%s,\"%s\",%.2f,%.2f,\"%s\",%.2f,\"%s\",%.2f,\"%s\",%.2f,%.2f%n".formatted(name, choose(worst).name(),
                    worst.get(choose(worst)), worst.get(chosen), best.get(0).name(), worst.get(best.get(0)), best.get(1).name(),
                    worst.get(best.get(1)), best.get(2).name(), worst.get(best.get(2)), worst.get(best.get(3))));
        });
        Files.writeString(Path.of("docs/results/counting-worlds.csv"), csv);
        System.out.println(csv);
    }

    private static List<Row> scoredWhere(Predicate<Situation> same) {
        return Scored.ROWS.stream().filter(row -> same.test(row.situation())).toList();
    }

    private static List<Row> and(List<Row> some, List<Row> others) {
        return Stream.concat(some.stream(), others.stream()).toList();
    }

    private static String line(Row row, Way way) {
        Situation situation = row.situation();
        return "%s,%.0f,%s,%s,\"%s\",%.2f,%.2f,%.2f,%.2f,%.3f,%.1f,%.1f%n".formatted(situation.weather().name(),
                100 * situation.unreachable(), situation.cancelling().name(), situation.people().name(), way.name(),
                row.mean(way, Score::empty) * 100 / CANCELLED_SEATS, row.mean(way, Score::passed) * 100 / CANCELLED_SEATS,
                row.loss(way, PASSED), row.loss(way, PASSED) - row.loss(KEEP, PASSED), row.standardError(way, KEEP),
                row.mean(way, Score::untold), row.mean(way, Score::dropped));
    }

    /** 세는 방식마다 마감이 언제가 되는지 손으로 센 예. 공연 마감은 18시, 제안은 17시, 기다려 주는 시간은 10분이다. */
    @Test
    void theDeadlinesAreTheOnesCountedByHand() {
        Counting passOn = passOnAfter(window -> Duration.ofMinutes(10));
        Counting startAnyway = startAnywayAfter(window -> Duration.ofMinutes(10));
        assertThat(deadlines(Counting.FROM_THE_OFFER)).containsExactly("17:30", "17:30", "17:30");
        assertThat(deadlines(passOn)).containsExactly("17:10", "17:32:30", "벌써 다음 사람에게 넘어갔다");
        assertThat(deadlines(startAnyway)).containsExactly("17:35", "17:32:30", "17:35");
        assertThat(deadlines(WAIT_FOR_EVER)).containsExactly("18:00", "17:32:30", "17:40");

        OfferWindow fourHours = new OfferWindow(MIN, Duration.ofHours(4), 2, NIGHT, Duration.ZERO);
        Map.of("22:30", List.of("23:30", "10:30"), "23:50", List.of("08:50", "11:50"), "03:00", List.of("09:00", "12:00"),
                "17:00", List.of("17:30", "17:30")).forEach((offered, expected) -> {
                    Instant offeredAt = at(offered);
                    assertThat(Stream.of(WINDOW, fourHours).map(window -> clock(window.expiresAt(offeredAt, CLOSE).orElseThrow())))
                            .as(offered).isEqualTo(expected);
                });
    }

    /** 17시에 한 제안의 마감. 알리기 전, 17시 5분에 알린 뒤, 17시 20분에 알린 뒤다. */
    private static List<String> deadlines(Counting counting) {
        Instant offeredAt = at("17:00");
        Instant untold = counting.untold(offeredAt, from(offeredAt));
        Assignment offer = new Assignment(1, 1, new SeatBlock(1, 1), 1L, "person-1", AssignmentStatus.OFFERED, offeredAt, untold,
                null, null, null);
        return Stream.concat(Stream.of(clock(untold)), Stream.of(at("17:05"), at("17:20")).map(toldAt ->
                toldAt.isBefore(untold) ? clock(counting.told(offer, toldAt)) : "벌써 다음 사람에게 넘어갔다")).toList();
    }

    /** 공연 마감 앞의 하루 가운데 이 시각. */
    private static Instant at(String clock) {
        Instant today = LocalTime.parse(clock).atDate(LocalDate.ofInstant(CLOSE, ZoneOffset.UTC)).toInstant(ZoneOffset.UTC);
        return today.isAfter(CLOSE) ? today.minus(Duration.ofDays(1)) : today;
    }

    private static String clock(Instant instant) {
        return LocalTime.ofInstant(instant, ZoneOffset.UTC).toString();
    }

    // ---- 밤에는 세지 않기

    /** ADR 0002에서 고른 정책. */
    private static final String HALF_UP_TO_EIGHT_HOURS = OfferWindowLab.shrinking(2, 480, 2).name();
    /** 좌석은 빨리 돌지만 늦는 사람이 늘어 ADR 0002에서 고르지 않은 정책. */
    private static final String HALF_UP_TO_TWO_HOURS = OfferWindowLab.shrinking(2, 120, 2).name();

    /** 견주는 방식 서른둘. 뒤로 갈수록 복잡하다. */
    private static final List<Policy> POLICIES = Stream.of(OfferWindowLab.policies().stream(),
            IntStream.of(600, 720).mapToObj(max -> OfferWindowLab.shrinking(2, max, 2)),
            IntStream.of(30, 60, 120, 240, 480).mapToObj(max -> new Policy("밤을 빼고 남은 시간의 1/2 (2분~" + max + "분)",
                    new OfferWindow(MIN, Duration.ofMinutes(max), 2, NIGHT, Duration.ZERO))))
            .flatMap(policies -> policies).toList();

    /**
     * 공연 백 개를 모은 것. 비율은 ADR 0002처럼 모두 더한 다음에 나눈다.
     *
     * @param minutes 취소표마다 새 주인을 만나기까지 걸린 시간. 끝내 비었으면 공연 마감까지다.
     */
    private record Batch(int sold, int willing, int tooLate, int[] minutes) {
    }

    private record Result(Cancelling cancelling, Folk people, Policy policy, List<Batch> batches) {

        /** ADR 0002의 점수. 끝내 빈 취소표 1%p가 1점, 받으려 했지만 늦은 제안 5%p가 1점이다. */
        private double loss(List<Batch> batches) {
            return unsoldPercent(batches) + latePercent(batches) / 5;
        }

        private static double unsoldPercent(List<Batch> batches) {
            int tickets = batches.stream().mapToInt(batch -> batch.minutes().length).sum();
            return 100.0 - 100.0 * batches.stream().mapToInt(Batch::sold).sum() / tickets;
        }

        private static double latePercent(List<Batch> batches) {
            return 100.0 * batches.stream().mapToInt(Batch::tooLate).sum() / batches.stream().mapToInt(Batch::willing).sum();
        }

        private double loss() {
            return loss(batches);
        }

        /** 공연 백 개씩 열 묶음의 손해에서 구한, 다른 방식과의 차이의 표준오차. */
        private double standardError(Result other) {
            return CountingLab.standardError(IntStream.range(0, batches.size()).mapToDouble(i ->
                    loss(batches.subList(i, i + 1)) - loss(other.batches.subList(i, i + 1))).toArray());
        }

        private static int minutesForNineOfTen(List<Batch> batches) {
            int[] sorted = batches.stream().flatMapToInt(batch -> IntStream.of(batch.minutes())).sorted().toArray();
            return sorted[sorted.length * 9 / 10];
        }

        private int minutesForNineOfTen() {
            return minutesForNineOfTen(batches);
        }
    }

    /** 공연 백 개씩 열 묶음마다, 새 주인을 만나기까지 걸린 시간이 상황을 평균해 얼마나 다른가. */
    private static double[] fasterBy(List<Result> rows, List<Result> others) {
        return IntStream.range(0, 10).mapToDouble(i -> IntStream.range(0, rows.size()).mapToDouble(row ->
                Result.minutesForNineOfTen(others.get(row).batches().subList(i, i + 1))
                        - Result.minutesForNineOfTen(rows.get(row).batches().subList(i, i + 1))).average().orElseThrow()).toArray();
    }

    private static Result play(Cancelling cancelling, Folk people, Policy policy) {
        List<Batch> batches = IntStream.range(0, 10).mapToObj(batch -> {
            int size = SHOWS / 10;
            List<Outcome> outcomes = LongStream.range(0, size).map(i -> FIRST_SHOW + batch * size + i).mapToObj(show -> {
                Outcome outcome = Simulation.run(show, cancelling, people, Notices.AT_ONCE, 0, HOUSE,
                        rules(policy.window(), Counting.FROM_THE_OFFER));
                if (show < FIRST_SHOW + 10) {
                    assertThat(RelayPromises.broken(outcome.after(), policy.window().min(), MAX_OFFERS)).isEmpty();
                }
                return outcome;
            }).toList();
            return new Batch(outcomes.stream().mapToInt(outcome -> (int) resold(outcome).count()).sum(),
                    outcomes.stream().mapToInt(Outcome::willing).sum(), outcomes.stream().mapToInt(Outcome::tooLate).sum(),
                    outcomes.stream().flatMapToInt(CountingLab::minutesUntilResold).toArray());
        }).toList();
        return new Result(cancelling, people, policy, batches);
    }

    private static IntStream minutesUntilResold(Outcome outcome) {
        Map<SeatBlock, Instant> resold = resold(outcome).collect(Collectors.toMap(Assignment::seats, Assignment::confirmedAt));
        return outcome.after().assignments().stream().filter(ticket -> ticket.waitingId() == null).mapToInt(cancelled ->
                (int) Duration.between(cancelled.endedAt(), resold.getOrDefault(cancelled.seats(), CLOSE)).toMinutes());
    }

    /** 밤에 시간을 세지 않으면 낮의 답할 시간을 줄이면서 밤도 넘길 수 있다. */
    @Test
    void whatIfTheNightDidNotCount() throws IOException {
        List<Result> results = CANCELLINGS.stream().flatMap(cancelling ->
                Stream.of(QUICK, USUAL, SLOW, AWAKE, ALL_HOURS).flatMap(people ->
                        POLICIES.stream().map(policy -> (Supplier<Result>) () -> play(cancelling, people, policy)))).toList()
                .parallelStream().map(Supplier::get).toList();

        Map<String, List<Result>> byPolicy = results.stream().collect(Collectors.groupingBy(result -> result.policy().name(),
                LinkedHashMap::new, Collectors.toList()));
        List<Result> today = byPolicy.get(HALF_UP_TO_EIGHT_HOURS);
        List<Result> quick = byPolicy.get(HALF_UP_TO_TWO_HOURS);
        StringBuilder csv = new StringBuilder("취소가 나오는 때,사람들,답할 시간,끝내 빈 취소표(%),받으려 했지만 늦은 제안(%),손해(점),"
                + "지금 정책과의 차이(점),그 표준오차,취소표 열에 아홉이 새 주인을 만나기까지(분)\n");
        StringBuilder choice = new StringBuilder("답할 시간,가장 나쁜 차이(점),취소표 열에 아홉이 새 주인을 만나기까지(분),"
                + "지금 정책과의 차이의 표준오차 가운데 가장 큰 것,'" + HALF_UP_TO_TWO_HOURS + "'보다 빨리 만나는 만큼(분),그 표준오차\n");
        double[] best = IntStream.range(0, today.size()).mapToDouble(i ->
                byPolicy.values().stream().mapToDouble(rows -> rows.get(i).loss()).min().orElseThrow()).toArray();
        Map<String, Double> worst = new LinkedHashMap<>();
        Map<String, Double> minutes = new LinkedHashMap<>();
        byPolicy.forEach((name, rows) -> {
            worst.put(name, IntStream.range(0, best.length).mapToDouble(i -> rows.get(i).loss() - best[i]).max().orElseThrow());
            minutes.put(name, rows.stream().mapToInt(Result::minutesForNineOfTen).average().orElseThrow());
            double error = IntStream.range(0, best.length).mapToDouble(i -> rows.get(i).standardError(today.get(i)))
                    .max().orElseThrow();
            double[] faster = fasterBy(rows, quick);
            choice.append("%s,%.2f,%.0f,%.3f,%.1f,%.1f%n".formatted(name, worst.get(name), minutes.get(name), error,
                    DoubleStream.of(faster).average().orElseThrow(), standardError(faster)));
            for (int i = 0; i < best.length; i++) {
                Result row = rows.get(i);
                csv.append("%s,%s,%s,%.2f,%.2f,%.2f,%.2f,%.3f,%d%n".formatted(row.cancelling().name(), row.people().name(), name,
                        Result.unsoldPercent(row.batches()), Result.latePercent(row.batches()), row.loss(),
                        row.loss() - today.get(i).loss(), row.standardError(today.get(i)), row.minutesForNineOfTen()));
            }
        });
        Files.writeString(Path.of("docs/results/night.csv"), csv);
        Files.writeString(Path.of("docs/results/night-choice.csv"), choice);
        System.out.println(choice);
        String chosen = chooseWindow(worst, minutes);
        System.out.println("chosen: " + chosen);
        assertThat(POLICIES).filteredOn(policy -> policy.name().equals(chosen)).extracting(Policy::window).containsExactly(WINDOW);
    }

    /**
     * 점수가 1점 넘게 나아지는 방식이 있으면 바꾼다. 없으면, 점수가 1점 넘게 나빠지지 않으면서 좌석이 {@link #HALF_UP_TO_TWO_HOURS}만큼 빨리 도는
     * 방식이 있을 때 바꾼다. 숫자만 바꾸는 것이 밤을 빼는 것보다 단순하다.
     */
    private static String chooseWindow(Map<String, Double> worst, Map<String, Double> minutes) {
        double today = worst.get(HALF_UP_TO_EIGHT_HOURS);
        double smallest = worst.values().stream().min(Comparator.naturalOrder()).orElseThrow();
        boolean clearlyBetter = smallest < today - 1;
        return worst.keySet().stream()
                .filter(name -> clearlyBetter ? worst.get(name) <= smallest + 1
                        : worst.get(name) <= today + 1 && minutes.get(name) <= minutes.get(HALF_UP_TO_TWO_HOURS))
                .min(Comparator.<String, Boolean>comparing(name -> name.startsWith("밤을 빼고"))
                        .thenComparing(clearlyBetter ? worst::get : minutes::get))
                .orElse(HALF_UP_TO_EIGHT_HOURS);
    }
}
