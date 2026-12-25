package com.seatrelay.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.seatrelay.carrier.FakeCarrier;
import com.seatrelay.carrier.FakeCarrier.Mode;
import com.seatrelay.relay.OfferWindow;
import com.seatrelay.relay.Windows;
import com.seatrelay.store.Notice;
import com.seatrelay.store.NoticeStore;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

/** 알림을 보내는 스레드가 통신사와 DB에 무슨 일이 있어도 제 일을 이어 가는지 본다. 집고 적는 SQL은 {@code NoticeStoreTest}가 본다. */
class NoticeSenderTest {

    private static final Duration PATIENCE = Duration.ofSeconds(10);
    private static final Duration INTERVAL = Duration.ofMillis(20);
    /** 한 서버가 한꺼번에 보내는 것보다 많다. */
    private static final int MANY = 100;

    private final FakeCarrier carrier;
    private final Offers offers = new Offers();
    private NoticeSender sender;

    NoticeSenderTest() throws Exception {
        carrier = new FakeCarrier("127.0.0.1", 0);
        sender = senderThrough(new Carrier("http://127.0.0.1:" + carrier.port()));
    }

    private NoticeSender senderThrough(Carrier carrier) {
        return senderThrough(carrier, INTERVAL);
    }

    private NoticeSender senderThrough(Carrier carrier, Duration interval) {
        return new NoticeSender(offers, carrier, new RelayProperties(Windows.fixed(Duration.ofMinutes(10)), 2, Duration.ZERO),
                interval);
    }

    @AfterEach
    void close() {
        carrier.close();
        if (sender.isRunning()) {
            sender.stop();
        }
    }

    @Test
    void everyOfferIsToldAndWrittenDown() {
        offers.make(MANY);
        sender.start();

        await().atMost(PATIENCE).until(() -> offers.untold().isEmpty());
        assertThat(carrier.received()).hasSize(MANY).allSatisfy(notice -> assertThat(notice.repeats()).isZero());
        // 답이 한꺼번에 와도 DB 연결은 하나만 쓴다.
        assertThat(offers.usedBy).hasSize(1);
    }

    /** 요청이 몰려 연결을 빌리기가 어려우면 한 번 적는 데도 오래 걸린다. 그동안 온 답은 다음에 한꺼번에 적는다. */
    @Test
    void answersThatCameTogetherAreWrittenDownTogether() {
        offers.markingTakes = Duration.ofMillis(50);
        offers.make(MANY);
        sender.start();

        await().atMost(PATIENCE).until(() -> offers.untold().isEmpty());
        assertThat(offers.marks).hasValueLessThan(MANY / 2);
    }

    /** 다른 트랜잭션이 쥔 행에는 적지 못한다. 그것을 버리면 통신사가 이미 받은 알림이 5초 뒤에 한 번 더 간다. */
    @Test
    void whatCouldNotBeWrittenDownIsWrittenDownALittleLater() {
        offers.heldMarks.set(3);
        offers.make(MANY);
        sender.start();

        await().atMost(PATIENCE).until(() -> offers.untold().isEmpty());
        assertThat(offers.heldMarks).hasValue(0);
        assertThat(carrier.received()).hasSize(MANY).allSatisfy(notice -> assertThat(notice.repeats()).isZero());
    }

    /** 실패한 것마다 자리를 돌려받지 못하면, 통신사가 살아난 뒤에 아무것도 보내지 못한다. */
    @Test
    void aCarrierThatWasDownHearsEverythingWhenItIsBack() {
        carrier.become(Mode.DOWN);
        offers.make(MANY);
        sender.start();
        await().atMost(PATIENCE).until(() -> offers.taken() == MANY);

        carrier.become(Mode.OK);
        offers.theLeaseRunsOut();

        await().atMost(PATIENCE).until(() -> offers.untold().isEmpty());
        assertThat(carrier.received()).hasSize(MANY);
    }

    /** 닿지 못하는 서버가 집은 것을 쥐고 있으면, 닿는 서버가 보낼 것이 남지 않는다. */
    @Test
    void aServerThatCannotReachTheCarrierLeavesTheNoticesToTheOther() throws Exception {
        int closed;
        try (ServerSocket socket = new ServerSocket(0)) {
            closed = socket.getLocalPort();
        }
        // 연결을 거절당하는 데 드는 시간이 쉰 시간으로 보이지 않게 넉넉히 잡는다.
        Duration interval = INTERVAL.multipliedBy(5);
        NoticeSender cutOff = senderThrough(new Carrier("http://127.0.0.1:" + closed), interval);
        offers.make(MANY);
        Instant start = Instant.now();
        cutOff.start();
        try {
            await().pollInterval(Duration.ofMillis(1)).until(() -> offers.taken() > MANY);
            // 네 번 집는 동안 세 번 쉬었다.
            assertThat(Duration.between(start, Instant.now())).isGreaterThan(interval.multipliedBy(6));

            sender.start();

            await().atMost(PATIENCE).until(() -> offers.untold().isEmpty());
            assertThat(carrier.received()).hasSize(MANY).allSatisfy(notice -> assertThat(notice.repeats()).isZero());
        } finally {
            cutOff.stop();
        }
    }

    /** 답은 하나씩 흩어져 온다. 빈자리만큼만 더 집는다. */
    @Test
    void neverMoreThanThirtyTwoAreUnderWay() {
        AtomicInteger underWay = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        sender = senderThrough(new Carrier("http://127.0.0.1:" + carrier.port()) {
            @Override
            public void take(Notice notice) {
                most.accumulateAndGet(underWay.incrementAndGet(), Math::max);
                Offers.sleep(Duration.ofMillis(notice.offerId() % 20));
                underWay.decrementAndGet();
            }
        });
        offers.make(MANY);
        sender.start();

        await().atMost(PATIENCE).until(() -> offers.untold().isEmpty());
        assertThat(most.get()).isBetween(2, 32);
    }

    @Test
    void aSenderWithNothingToSendAsksOnlyOnceInAWhile() {
        Instant start = Instant.now();
        sender.start();
        Offers.sleep(INTERVAL.multipliedBy(10));
        int asked = offers.claims.get();

        assertThat(asked).isBetween(1, 2 + (int) Duration.between(start, Instant.now()).dividedBy(INTERVAL));
    }

    /** 받아 놓고 답하지 않는 통신사에는 한꺼번에 서른둘까지만 매달린다. 답을 듣지 못한 것은 알렸다고 적지 않고 다시 보낸다. */
    @Test
    @Execution(ExecutionMode.CONCURRENT)
    void aSilentCarrierGetsNoMoreThanAFewAtOnceAndTheSameOnesAgain() {
        carrier.become(Mode.SILENT);
        offers.make(MANY);
        sender.start();

        await().atMost(Carrier.PATIENCE.dividedBy(2)).until(() -> carrier.received().size() == 32);
        assertThat(offers.taken()).isEqualTo(32);
        await().atMost(PATIENCE).until(() -> offers.taken() > 32);
        assertThat(offers.untold()).hasSize(MANY);

        carrier.become(Mode.OK);
        await().atMost(PATIENCE).until(() -> {
            offers.theLeaseRunsOut();
            return offers.untold().isEmpty();
        });
        assertThat(carrier.received()).hasSize(MANY).anySatisfy(notice -> assertThat(notice.repeats()).isPositive());
    }

    @Test
    void aDatabaseThatFailsDoesNotEndTheSender() {
        offers.failingClaims.set(3);
        offers.failingMarks.set(1);
        offers.make(1);
        sender.start();
        await().atMost(PATIENCE).until(() -> offers.failingMarks.get() == 0);

        offers.theLeaseRunsOut();

        await().atMost(PATIENCE).until(() -> offers.untold().isEmpty());
        // 보내고도 적지 못했으므로 한 번 더 갔다.
        assertThat(carrier.received()).singleElement().satisfies(notice -> assertThat(notice.repeats()).isEqualTo(1));
    }

    /** 통신사를 부르다 생각지 못한 일이 나도 자리를 잃지 않는다. 하나씩 잃다 보면 아무것도 보내지 못하게 된다. */
    @Test
    void aFailureNobodyThoughtOfDoesNotLoseASlot() {
        AtomicInteger surprises = new AtomicInteger(MANY);
        sender = senderThrough(new Carrier("http://127.0.0.1:" + carrier.port()) {
            @Override
            public void take(Notice notice) {
                if (surprises.getAndDecrement() > 0) {
                    throw new IllegalStateException("not what a carrier usually throws");
                }
                super.take(notice);
            }
        });
        offers.make(MANY);
        sender.start();

        await().atMost(PATIENCE).until(() -> {
            offers.theLeaseRunsOut();
            return offers.untold().isEmpty();
        });
    }

    @Test
    @Execution(ExecutionMode.CONCURRENT)
    void stoppingWaitsForTheAnswersUnderWay() {
        carrier.become(Mode.SLOW);
        // 답을 다 듣고도 적지 못한 것이 남는다.
        offers.heldMarks.set(10);
        offers.make(10);
        sender.start();
        await().atMost(PATIENCE).until(() -> carrier.received().size() == 10);

        sender.stop();

        assertThat(offers.untold()).isEmpty();
    }

    @Test
    @Execution(ExecutionMode.CONCURRENT)
    void stoppingDoesNotWaitLongForASilentCarrier() {
        carrier.become(Mode.SILENT);
        offers.make(MANY);
        sender.start();
        await().atMost(PATIENCE).until(() -> carrier.received().size() == 32);

        assertStopsInTime();

        // 기다리던 답이 끝나도 더 집지 않는다. 남은 것은 다른 서버가 집는다.
        offers.theLeaseRunsOut();
        await().during(Duration.ofMillis(200)).until(() -> offers.taken() == 32);
    }

    /** DB가 답하지 않아 집는 데서 멈춰 있다. */
    @Test
    @Execution(ExecutionMode.CONCURRENT)
    void stoppingDoesNotWaitLongForAFrozenDatabase() {
        offers.make(1);
        offers.sleepsOnceFor = NoticeSender.FAREWELL.multipliedBy(2);
        sender.start();
        await().atMost(PATIENCE).until(() -> offers.taken() == 1);

        assertStopsInTime();
    }

    private void assertStopsInTime() {
        // 스프링은 돌고 있다고 답하는 것만 멈춘다.
        assertThat(sender.isRunning()).isTrue();
        Instant asked = Instant.now();
        sender.stop();
        assertThat(Duration.between(asked, Instant.now())).isLessThan(NoticeSender.FAREWELL.plusMillis(500));
    }

    /** 메모리에 든 제안. 집은 것은 {@link #theLeaseRunsOut()}을 부를 때까지 다시 나오지 않는다. */
    private static final class Offers extends NoticeStore {

        private final List<Notice> made = new ArrayList<>();
        private final Set<Notice> due = new LinkedHashSet<>();
        private final Set<Notice> told = new LinkedHashSet<>();
        private final AtomicInteger failingClaims = new AtomicInteger();
        private final AtomicInteger failingMarks = new AtomicInteger();
        private final AtomicInteger heldMarks = new AtomicInteger();
        private final AtomicInteger claims = new AtomicInteger();
        private final AtomicInteger marks = new AtomicInteger();
        private final Set<Thread> usedBy = ConcurrentHashMap.newKeySet();
        private int taken;
        private volatile Duration sleepsOnceFor = Duration.ZERO;
        private volatile Duration markingTakes = Duration.ZERO;

        private Offers() {
            super(null);
        }

        private synchronized void make(int count) {
            IntFunction<Notice> toSomeone = i ->
                    new Notice(made.size() + 1 + i, 1, "person-" + i, List.of("A1"), Instant.parse("2100-01-01T00:00:00Z"));
            List<Notice> more = IntStream.range(0, count).mapToObj(toSomeone).toList();
            made.addAll(more);
            due.addAll(more);
        }

        @Override
        public List<Notice> claim(int limit, OfferWindow window) {
            usedBy.add(Thread.currentThread());
            claims.incrementAndGet();
            failIfAsked(failingClaims);
            List<Notice> claimed;
            synchronized (this) {
                claimed = due.stream().limit(limit).toList();
                claimed.forEach(due::remove);
                taken += claimed.size();
            }
            if (!claimed.isEmpty() && sleepsOnceFor.isPositive()) {
                sleep(sleepsOnceFor);
                sleepsOnceFor = Duration.ZERO;
            }
            return claimed;
        }

        @Override
        public List<Notice> markTold(List<Notice> notices) {
            if (notices.isEmpty()) {
                return List.of();
            }
            usedBy.add(Thread.currentThread());
            failIfAsked(failingMarks);
            sleep(markingTakes);
            marks.incrementAndGet();
            // 하나는 다른 트랜잭션이 쥐고 있다.
            int held = heldMarks.getAndUpdate(left -> Math.max(0, left - 1)) > 0 ? 1 : 0;
            synchronized (this) {
                told.addAll(notices.subList(held, notices.size()));
            }
            return notices.subList(0, held);
        }

        @Override
        public synchronized void putBack(List<Notice> notices) {
            due.addAll(notices);
        }

        private static void failIfAsked(AtomicInteger failures) {
            if (failures.getAndUpdate(left -> Math.max(0, left - 1)) > 0) {
                throw new IllegalStateException("the database is gone");
            }
        }

        private synchronized void theLeaseRunsOut() {
            due.addAll(untold());
        }

        private synchronized List<Notice> untold() {
            return made.stream().filter(notice -> !told.contains(notice)).toList();
        }

        private synchronized int taken() {
            return taken;
        }

        private static void sleep(Duration time) {
            try {
                Thread.sleep(time);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
