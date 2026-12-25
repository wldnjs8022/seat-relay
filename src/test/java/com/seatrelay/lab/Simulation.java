package com.seatrelay.lab;

import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.AssignmentStatus;
import com.seatrelay.relay.InMemoryRelayStore;
import com.seatrelay.relay.OfferWindow;
import com.seatrelay.relay.RelayEngine;
import com.seatrelay.relay.RelaySnapshot;
import com.seatrelay.relay.SeatBlock;
import com.seatrelay.relay.Show;
import com.seatrelay.relay.Waiting;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.stream.IntStream;

/**
 * 공연 하나의 마감 전 며칠을 가상 시간으로 돌린다. 공연 마감은 저녁 6시다. 실험 3, 5, 6이 함께 쓴다.
 *
 * <p>규칙은 서버와 같은 {@link RelayEngine}이고 저장소만 메모리다. 사람들이 언제 취소하고({@link Cancelling}) 알림을 얼마 만에 보는지는
 * ({@link Crowd}) 실제 데이터가 아니라 가정이다. 정책마다 똑같은 공연을 준다. 취소가 나오는 때도, 같은 사람이 n번째 제안에 보이는 반응도
 * 정책과 상관없이 같다. 그래서 차이는 정책에서만 온다.
 *
 * <p>사람들은 알림으로만 제안을 안다. 실험 3과 5에서는 제안하자마자 알린다({@link Notices#AT_ONCE}). 받고 싶었는데 늦은 사람은 그때 맨 뒤에 다시
 * 선다. 다시 서지 않는다고 하면 짧은 시간은 줄이 바닥나서 좌석을 비우는데, 그것은 답할 시간이 아니라 줄의 길이를 잰 것이다.
 */
final class Simulation {

    static final int CANCELLED_SEATS = 40;

    static final Instant CLOSE = Instant.parse("2100-01-15T18:00:00Z");

    enum Answer { ACCEPT, DECLINE, LEAVE, NOTHING }

    /** 알림을 받은 사람이 {@code at}에 하려는 일. 그때 마감이 지났으면 하지 못한다. */
    record Reaction(Answer answer, Instant at) {

        boolean takesItBy(Instant deadline) {
            return answer == Answer.ACCEPT && at.isBefore(deadline);
        }
    }

    /** 제안을 받은 사람들. */
    interface People {

        /**
         * @param nth 이 사람이 전에 받은 알림의 수
         * @param waited 처음 줄을 선 때부터 지난 시간
         */
        Reaction react(long show, int person, int nth, Duration waited, Instant toldAt);
    }

    /**
     * 실험 3과 5의 사람들.
     *
     * @param medianMinutes 알림을 보고 답하기까지 걸리는 시간의 중앙값. 로그 정규 분포다.
     * @param spread 그 분포의 폭. 1.2면 열에 한 명은 중앙값의 4.7배가 넘게 걸린다.
     * @param neverSees 끝내 보지 못하는 사람의 비율
     * @param accepts 본 사람 가운데 받겠다는 사람의 비율
     * @param sleeps 자정부터 8시까지 자는 사람의 비율. 그때 온 알림은 8시부터 본다.
     * @param patienceDays 줄을 선 뒤 마음이 식기까지 걸리는 날의 평균. 지수 분포다. 식은 사람은 줄에 남아 있어도 제안을 보지 않는다.
     */
    record Crowd(String name, double medianMinutes, double spread, double neverSees, double accepts, double sleeps,
            double patienceDays) implements People {

        /** 아무리 오래 기다려도 마음이 식지 않는다. */
        Crowd(String name, double medianMinutes, double spread, double neverSees, double accepts, double sleeps) {
            this(name, medianMinutes, spread, neverSees, accepts, sleeps, Double.POSITIVE_INFINITY);
        }

        @Override
        public Reaction react(long show, int person, int nth, Duration waited, Instant toldAt) {
            SplittableRandom random = new SplittableRandom(show * 1_000_003 + person * 31L + nth);
            boolean sees = random.nextDouble() >= neverSees && stillCares(show, person, waited);
            boolean willing = random.nextDouble() < accepts;
            double minutes = medianMinutes * Math.exp(spread * gaussian(random));
            Instant morning = toldAt.truncatedTo(ChronoUnit.DAYS).plus(Duration.ofHours(8));
            boolean asleep = random.nextDouble() < sleeps && toldAt.isBefore(morning);
            Instant noticedFrom = asleep ? morning : toldAt;
            return new Reaction(!sees ? Answer.NOTHING : willing ? Answer.ACCEPT : Answer.DECLINE,
                    noticedFrom.plusMillis((long) (minutes * 60_000)));
        }

        /** 마음이 식는 때는 사람마다 한 번 정해진다. 몇 번째 제안인지, 어떤 정책인지와 상관없다. */
        private boolean stillCares(long show, long person, Duration waited) {
            double days = -patienceDays * Math.log(1 - new SplittableRandom(~(show * 1_000_003 + person)).nextDouble());
            return waited.toMillis() < days * Duration.ofDays(1).toMillis();
        }
    }

    /** 알림이 언제 나가는가. 제안이 그 전에 끝나면 나가지 않는다. */
    interface Notices {

        Notices AT_ONCE = (show, person, nth, offeredAt) -> Optional.of(offeredAt);

        /**
         * @param nth 이 사람이 전에 받은 제안의 수
         * @return 빈 값이면 끝내 나가지 않는다.
         */
        Optional<Instant> goesOut(long show, int person, int nth, Instant offeredAt);
    }

    /** 답할 시간을 세는 방식. 실험 6은 이것만 바꿔 가며 견준다. */
    interface Counting {

        /** 제안한 때부터 센다. 제안하자마자 알릴 때는 서버도 이렇게 센다. */
        Counting FROM_THE_OFFER = new Counting() { };

        /**
         * 알리기 전의 마감.
         *
         * @param expiresAt 제안한 때부터 센 마감
         */
        default Instant untold(Instant offeredAt, Instant expiresAt) {
            return expiresAt;
        }

        /** {@code toldAt}에 알린 뒤의 마감. */
        default Instant told(Assignment offer, Instant toldAt) {
            return offer.expiresAt();
        }

        /** 알리지 못한 채 시간이 지난 사람이 제 순번을 지키는가. */
        default boolean untoldKeepTheirPlace() {
            return true;
        }
    }

    /**
     * 취소가 나오는 때.
     *
     * @param late 마감 직전에 몰리는 비율. 마감까지 남은 시간이 평균 한 시간인 지수 분포다. 나머지는 {@code days}에 고르다.
     * @param days 돌려 볼 기간. 마감 며칠 전부터인가.
     */
    record Cancelling(String name, double late, int days) {

        /** 마감 하루 전부터 돌린다. */
        Cancelling(String name, double late) {
            this(name, late, 1);
        }

        Duration length() {
            return Duration.ofDays(days);
        }

        Instant start() {
            return CLOSE.minus(length());
        }

        private Duration beforeClose(SplittableRandom random) {
            double minutes = random.nextDouble() < late ? -60 * Math.log(1 - random.nextDouble())
                    : random.nextDouble() * length().toMinutes();
            return Duration.ofMillis((long) (Math.min(minutes, length().toMinutes() - 1) * 60_000) + 1);
        }
    }

    /** 지금의 빈 좌석과 줄. */
    interface Floor {

        Instant now();

        /** 빈 좌석의 위치와 빈 때. */
        NavigableMap<Integer, Instant> empty();

        /** 줄에 서 있는 사람. 앞사람부터다. */
        Iterable<Waiting> line();

        /** 이 일행이 지금 {@code free}에 있는 좌석만으로 앉을 수 있는 묶음 가운데 서버가 고를 것. */
        Optional<SeatBlock> seatsFor(Waiting waiting, NavigableMap<Integer, Instant> free);

        /** 이 일행이 언젠가 앉을 수 있는 묶음. 다 비어 있지 않아도 되지만, 전에 제안받은 좌석이 들어 있으면 안 된다. */
        List<SeatBlock> blocksAround(Waiting waiting, int position);

        /** 다른 사람에게 제안해 두고 답을 기다리는 좌석인가. */
        boolean isOffered(int position);
    }

    /** 이 묶음을 이 사람에게 준다. */
    record Match(SeatBlock seats, Waiting waiting) {
    }

    /** 빈 좌석을 누구에게 줄지 정하는 방식. 실험 5는 이것만 바꿔 가며 견준다. */
    interface Allocation {

        /** 서버의 규칙을 그대로 쓴다. */
        Allocation OF_THE_SERVER = floor -> {
            throw new UnsupportedOperationException("the engine decides");
        };

        /** 다음에 지을 짝. 하나씩 짓고 나서 다시 묻는다. */
        Optional<Match> next(Floor floor);

        /** 이때 빈 좌석을 다른 사람에게도 주기 시작하는 때. 그때 다시 짝을 지어 본다. */
        default Optional<Instant> letsGoOf(Instant emptySince) {
            return Optional.empty();
        }
    }

    /**
     * 공연장과 줄.
     *
     * @param bookings 처음에 팔린 예매. 하나하나가 한 사람이 함께 산 붙은 좌석이다.
     * @param cancelled 그 기간에 통째로 취소될 예매
     * @param partySizes 줄을 서는 순서대로 적은 인원
     * @param waitingAtStart 그 가운데 처음부터 서 있는 팀의 수. 나머지는 그 기간에 온다.
     */
    record House(List<SeatBlock> bookings, List<SeatBlock> cancelled, List<Integer> partySizes, int waitingAtStart) {

        /** 모두 한 장씩 사고 한 장씩 기다린다. */
        static House ofSingles() {
            List<SeatBlock> seats = IntStream.rangeClosed(1, CANCELLED_SEATS)
                    .mapToObj(position -> new SeatBlock(position, 1)).toList();
            return new House(seats, seats, Collections.nCopies(400, 1), 300);
        }
    }

    record Rules(OfferWindow window, int maxOffers, Allocation allocation, Counting counting) {

        Rules(OfferWindow window, int maxOffers, Allocation allocation) {
            this(window, maxOffers, allocation, Counting.FROM_THE_OFFER);
        }
    }

    /**
     * @param willing 시간이 넉넉했다면 공연 마감 전에 받겠다는 답이 왔을 제안의 수. 늦어서 다시 줄을 선 사람은 여러 번 센다
     * @param tooLate 그 가운데 답이 오기 전에 끝난 것
     * @param told 알림이 나간 제안의 번호
     */
    record Outcome(RelaySnapshot after, int willing, int tooLate, Set<Long> told) {
    }

    private record Event(Instant at, int order, Runnable happen) {
    }

    private final Show show = new Show(1, "simulated", CLOSE, 4);
    private final PriorityQueue<Event> events =
            new PriorityQueue<>(Comparator.comparing(Event::at).thenComparing(Event::order));
    private final long showNumber;
    private final People people;
    private final Notices notices;
    private final Rules rules;
    private final int stallers;
    private final Store store;
    private final RelayEngine engine;
    /** 사람마다 받은 제안의 수와 알림의 수. */
    private final int[] offers;
    private final int[] heard;
    private final Instant[] firstJoined;
    private final Set<Long> told = new HashSet<>();
    private final Set<Long> willing = new HashSet<>();
    private Instant now;
    private int scheduled;

    private Simulation(long showNumber, Instant start, People people, Notices notices, int stallers, House house, Rules rules) {
        this.showNumber = showNumber;
        now = start;
        this.people = people;
        this.notices = notices;
        this.rules = rules;
        this.stallers = stallers;
        store = new Store(house.bookings());
        engine = asTheServerDoes() ? new RelayEngine(store, rules.window(), rules.maxOffers())
                : new RelayEngine(store, rules.window(), rules.maxOffers()) {
                    @Override
                    protected void offerEmptySeats(Show show, Instant now) {
                        allocate();
                    }
                };
        offers = new int[house.partySizes().size() + 1];
        heard = new int[offers.length];
        firstJoined = new Instant[offers.length];
    }

    /** @param stallers 맨 앞에서 제안을 받을 때마다 마감 직전까지 끌다가 거절하는 사람의 수 */
    static Outcome run(long showNumber, Cancelling cancelling, People people, Notices notices, int stallers, House house,
            Rules rules) {
        return new Simulation(showNumber, cancelling.start(), people, notices, stallers, house, rules).run(cancelling, house);
    }

    static int person(String userId) {
        return Integer.parseInt(userId.substring("person-".length()));
    }

    private Outcome run(Cancelling cancelling, House house) {
        SplittableRandom random = new SplittableRandom(showNumber);
        for (int person = 1; person <= house.partySizes().size(); person++) {
            String userId = "person-" + person;
            int partySize = house.partySizes().get(person - 1);
            Instant at = person <= house.waitingAtStart() ? cancelling.start()
                    : cancelling.start().plusMillis(random.nextLong(cancelling.length().toMillis() * 9 / 10));
            firstJoined[person] = at;
            schedule(at, () -> engine.join(show, userId, partySize, "1", now));
        }
        for (int i = 0; i < house.cancelled().size(); i++) {
            // 처음 표의 배정 번호는 예매를 적은 차례다.
            long ticket = house.bookings().indexOf(house.cancelled().get(i)) + 1;
            String buyer = "buyer-" + house.cancelled().get(i).first();
            schedule(CLOSE.minus(cancelling.beforeClose(random)), () -> engine.cancel(show, ticket, buyer, now));
        }
        while (true) {
            Instant deadline = store.nextDeadline().orElse(CLOSE);
            Event next = events.peek();
            // 만료가 새 제안을 만들고, 그 제안의 답이 지금 맨 앞의 일보다 먼저일 수 있다. 그래서 하나씩만 하고 다시 본다.
            if (next != null && next.at().isBefore(deadline)) {
                now = events.poll().at();
                next.happen().run();
                allocateAgain();
            } else if (store.nextDeadline().isPresent()) {
                now = deadline;
                engine.expireOverdue(show, now, 50);
                allocateAgain();
            } else {
                break;
            }
        }
        RelaySnapshot after = store.snapshot();
        int inTime = (int) after.assignments().stream().filter(assignment -> willing.contains(assignment.id())
                && assignment.status() == AssignmentStatus.CONFIRMED).count();
        return new Outcome(after, willing.size(), willing.size() - inTime, told);
    }

    /** 같은 때의 일은 정해 둔 차례대로 일어난다. */
    private void schedule(Instant at, Runnable happen) {
        events.add(new Event(at, scheduled++, happen));
    }

    private boolean asTheServerDoes() {
        return rules.allocation() == Allocation.OF_THE_SERVER;
    }

    /**
     * 서버의 규칙으로는 좌석이 비거나 사람이 줄에 설 때만 새 짝이 생긴다. 좌석을 비워 두는 방식에서는 시간이 지나거나 옆자리의 제안이 수락돼도
     * 생기므로, 무슨 일이든 있을 때마다 다시 짝을 지어 본다.
     */
    private void allocateAgain() {
        if (!asTheServerDoes()) {
            allocate();
        }
    }

    private void allocate() {
        rules.window().expiresAt(now, CLOSE).ifPresent(expiresAt -> {
            Optional<Match> match = rules.allocation().next(store);
            while (match.isPresent()) {
                store.offer(match.get().waiting(), match.get().seats(), now, expiresAt);
                match = rules.allocation().next(store);
            }
        });
    }

    /** 알림이 나갈 때가 됐다. 이미 끝난 제안이거나 답할 시간이 얼마 남지 않았으면 보내지 않는다. */
    private void tell(long offerId) {
        Assignment untold = store.findAssignment(offerId).orElseThrow();
        if (untold.status() != AssignmentStatus.OFFERED) {
            return;
        }
        Instant expiresAt = rules.counting().told(untold, now);
        if (now.plus(rules.window().leastToAnswer()).isAfter(expiresAt)) {
            return;
        }
        Assignment offer = store.markTold(expiresAt.equals(untold.expiresAt()) ? untold : store.extend(untold, expiresAt), now);
        told.add(offerId);
        int person = person(offer.userId());
        Reaction reaction = person <= stallers ? new Reaction(Answer.DECLINE, expiresAt.minusMillis(1))
                : people.react(showNumber, person, heard[person]++, Duration.between(firstJoined[person], now), now);
        if (reaction.takesItBy(CLOSE)) {
            willing.add(offerId);
        }
        if (reaction.at().isBefore(expiresAt)) {
            answer(offer, reaction);
        } else if (reaction.takesItBy(CLOSE) && rules.window().expiresAt(reaction.at(), CLOSE).isPresent()) {
            schedule(reaction.at(), () -> engine.join(show, offer.userId(), offer.seats().count(), "after-" + offerId, now));
        }
    }

    private void answer(Assignment offer, Reaction reaction) {
        switch (reaction.answer()) {
            case ACCEPT -> schedule(reaction.at(), () -> engine.accept(show, offer.id(), offer.userId(), now));
            case DECLINE -> schedule(reaction.at(), () -> engine.decline(show, offer.id(), offer.userId(), now));
            case LEAVE -> schedule(reaction.at(), () -> engine.leave(show, offer.waitingId(), offer.userId(), now));
            case NOTHING -> { }
        }
    }

    /** 제안하면 알림이 나갈 때를 정해 두는 메모리 저장소. */
    private final class Store extends InMemoryRelayStore implements Floor {

        private Store(List<SeatBlock> bookings) {
            super(show, bookings, now.minusSeconds(1));
        }

        @Override
        public void offer(Waiting waiting, SeatBlock seats, Instant now, Instant expiresAt) {
            super.offer(waiting, seats, now, rules.counting().untold(now, expiresAt));
            Assignment offer = findOpenOffer(waiting.id()).orElseThrow();
            if (!rules.counting().untoldKeepTheirPlace()) {
                // 서버의 규칙은 알렸다고 적힌 사람만 줄에서 뺀다. 모두 빼는 방식은 제안하자마자 그렇게 적어 흉내 낸다.
                markTold(offer, now);
            }
            int person = person(offer.userId());
            notices.goesOut(showNumber, person, offers[person]++, now).ifPresent(at -> schedule(at, () -> tell(offer.id())));
        }

        @Override
        public Assignment release(Assignment assignment, AssignmentStatus endedAs, Instant now) {
            rules.allocation().letsGoOf(now).filter(at -> at.isAfter(now)).ifPresent(at -> schedule(at, () -> { }));
            return super.release(assignment, endedAs, now);
        }

        @Override
        public Instant now() {
            return now;
        }

        @Override
        public NavigableMap<Integer, Instant> empty() {
            return findEmptySeats(show.id());
        }

        @Override
        public Iterable<Waiting> line() {
            return super.line();
        }

        @Override
        public Optional<SeatBlock> seatsFor(Waiting waiting, NavigableMap<Integer, Instant> free) {
            return blockFor(waiting, free);
        }

        @Override
        public List<SeatBlock> blocksAround(Waiting waiting, int position) {
            return IntStream.range(0, waiting.partySize())
                    .mapToObj(before -> new SeatBlock(position - before, waiting.partySize()))
                    .filter(block -> exists(block) && !wasOffered(waiting, block)).toList();
        }

        @Override
        public boolean isOffered(int position) {
            return openOffers().stream().anyMatch(offer -> offer.seats().overlaps(new SeatBlock(position, 1)));
        }
    }

    static double gaussian(SplittableRandom random) {
        return Math.sqrt(-2 * Math.log(1 - random.nextDouble())) * Math.cos(2 * Math.PI * random.nextDouble());
    }
}
