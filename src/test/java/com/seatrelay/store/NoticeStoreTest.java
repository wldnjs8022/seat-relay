package com.seatrelay.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.seatrelay.FreshDatabase;
import com.seatrelay.IntegrationTest;
import com.seatrelay.carrier.FakeCarrier;
import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.AssignmentStatus;
import com.seatrelay.relay.Night;
import com.seatrelay.relay.OfferWindow;
import com.seatrelay.relay.RelayEngine;
import com.seatrelay.relay.RelayPromises;
import com.seatrelay.relay.Show;
import com.seatrelay.service.Carrier;
import com.seatrelay.service.CuttingDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** 보낼 알림을 집고 적는 SQL. 스위퍼도 알림을 보내는 서버도 없는 DB에서 혼자 돌린다. */
@IntegrationTest
class NoticeStoreTest {

    /** 답할 시간은 10분이고, 알림이 늦으면 5분까지 미뤄 준다. */
    private static final OfferWindow WINDOW =
            new OfferWindow(Duration.ofMinutes(10), Duration.ofMinutes(10), 1, Night.NONE, Duration.ofMinutes(5));

    static DriverManagerDataSource database;

    JdbcClient jdbc;
    ShowStore shows;
    JdbcRelayStore store;
    NoticeStore notices;
    NoticeStore anotherServer;
    RelayEngine engine;
    Show show;

    @BeforeAll
    static void aDatabaseWithoutServers(@Autowired PostgreSQLContainer postgres) {
        database = FreshDatabase.create(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword(), "notices");
    }

    /** 좌석은 A1부터 A4까지다. 처음의 표는 둘이 두 자리씩 샀다. */
    @BeforeEach
    void aSoldOutShow() {
        jdbc = JdbcClient.create(database);
        store = new JdbcRelayStore(jdbc);
        notices = new NoticeStore(jdbc);
        anotherServer = new NoticeStore(jdbc);
        engine = new RelayEngine(store, WINDOW, 2);
        jdbc.sql("UPDATE assignments SET notified_at = now()").update();
        shows = new ShowStore(jdbc);
        show = shows.findWithDbTime(shows.createSoldOut("겨울 공연", Instant.now().plus(Duration.ofHours(1)), 1, 4, List.of(2)))
                .orElseThrow().show();
    }

    @Test
    void anOfferIsTakenOnceAndAgainOnlyWhenItsServerSeemsDead() {
        Assignment offer = offerTo("kim", 2);

        Notice first = onlyOne(claim());
        assertThat(first).isEqualTo(new Notice(offer.id(), show.id(), "kim", List.of("A1", "A2"), offer.expiresAt()));
        assertThat(claimByAnother()).isEmpty();

        // 집은 서버가 알렸다고 적지 않은 채 시간이 지났다. 다시 보내는 것은 번호까지 같은 알림이다.
        theLeaseRunsOut();
        assertThat(onlyOne(claimByAnother()).key()).isEqualTo(first.key());
        assertThat(claim()).isEmpty();
    }

    /**
     * 통신사가 한 서버에게만 답하지 않을 때가 있다. 그 서버가 같은 알림을 자꾸 다시 집으면 멀쩡한 서버에게 차례가 오지 않는다. 다른 서버가 없으면 조금
     * 뒤에 스스로 다시 집는다.
     */
    @Test
    void whoeverTriedLastLetsTheOthersGoFirst() {
        offerTo("kim", 1);
        List<Notice> first = claim();

        theLeaseRunsOut();
        assertThat(claim()).isEmpty();
        jdbc.sql("UPDATE assignments SET notice_due_at = now() - :ms * interval '1 ms'")
                .param("ms", NoticeStore.YIELDS.toMillis()).update();
        assertThat(claim()).isEqualTo(first);
    }

    @Test
    void anOfferThatWasToldIsLeftAlone() {
        offerTo("kim", 1);
        notices.markTold(claim());

        theLeaseRunsOut();
        assertThat(claimByAnother()).isEmpty();
    }

    /** 알리고 얼마나 답할 수 있었는지를 이 시각으로 따진다. 같은 알림의 답을 다른 서버가 뒤늦게 또 적어도 처음 것이 남는다. */
    @Test
    void whatIsWrittenDownIsWhenTheFirstAnswerCame() {
        offerTo("kim", 1);
        List<Notice> told = claim();
        Instant before = dbTime();
        notices.markTold(told);
        Instant after = dbTime();
        Instant written = store.findOpenOffer(waiting("kim")).orElseThrow().notifiedAt();
        assertThat(written).isBetween(before, after);

        notices.markTold(told);

        assertThat(store.findOpenOffer(waiting("kim")).orElseThrow().notifiedAt()).isEqualTo(written);
    }

    /** 알렸다고 적으면 화면의 좌석에서 "알림 확인 전"이 사라진다. */
    @Test
    void theScreenKnowsWhoWasTold() {
        offerTo("kim", 1);
        assertThat(seatOnTheScreen().notifiedAt()).isNull();

        notices.markTold(claim());

        assertThat(seatOnTheScreen().state()).isEqualTo(BoardReader.SeatState.OFFERED);
        assertThat(seatOnTheScreen().notifiedAt()).isNotNull();
    }

    private BoardReader.BoardSeat seatOnTheScreen() {
        return new BoardReader(jdbc, shows, 2).board(show.id()).orElseThrow().seats().getFirst();
    }

    @Test
    void anOfferThatIsOverIsNotTold() {
        engine.accept(show, offerTo("kim", 1).id(), "kim", Instant.now());
        engine.decline(show, offerTo("lee", 1).id(), "lee", Instant.now());

        assertThat(claim()).isEmpty();
    }

    /** 몇 초 남기고 알리지 않는다. 마감이 지났는데 아직 만료하지 않은 제안도 여기에 든다. */
    @Test
    void anOfferThatIsAboutToEndIsNotTold() {
        Assignment offer = offerTo("kim", 1);
        jdbc.sql("UPDATE assignments SET expires_at = now() + :ms * interval '1 ms' WHERE id = :id")
                .param("ms", WINDOW.leastToAnswer().minusSeconds(1).toMillis()).param("id", offer.id()).update();

        assertThat(claim()).isEmpty();
    }

    /** 통신사가 4분 동안 받지 않았다. */
    @Test
    void anOfferThatIsToldLateGetsTheLostTimeBack() {
        Assignment offer = offerTo("kim", 1);
        passes(Duration.ofMinutes(4));

        Notice late = onlyOne(claim());

        // 4분 전에 보냈어야 할 것이지만, 집은 서버가 쥐는 5초는 집은 때부터 센다.
        assertThat(claimByAnother()).isEmpty();
        assertThat(Duration.between(offer.expiresAt(), late.until())).isBetween(Duration.ZERO, Duration.ofSeconds(30));
        assertThat(store.findOpenOffer(waiting("kim")).orElseThrow().expiresAt()).isEqualTo(late.until());

        // 보내다 죽어 다른 서버가 곧바로 다시 보내는 알림은 번호까지 같다.
        theLeaseRunsOut();
        assertThat(onlyOne(claimByAnother()).key()).isEqualTo(late.key());
    }

    /** 집어 놓고 멈춘 서버가 깨어나 보니 다른 서버가 그 알림을 다시 집어 마감을 미뤘다. */
    @Test
    void aServerThatWakesUpAfterItsTurnTellsNobody() {
        offerTo("kim", 1);
        passes(Duration.ofMinutes(3));
        List<Notice> toldByTheOther = new ArrayList<>();
        NoticeStore stalled = stallingAfterClaiming(() -> {
            theLeaseRunsOut();
            toldByTheOther.addAll(claim());
        });

        assertThat(stalled.claim(100, WINDOW)).isEmpty();
        assertThat(toldByTheOther).hasSize(1);
    }

    /** 화면을 보고 있던 사람은 알림이 오기 전에도 답할 수 있다. 끝난 제안의 마감은 미루지 않고, 알리지도 않는다. */
    @Test
    void whoeverAnswersBeforeTheLateNoticeLeavesIsNotTold() {
        Assignment offer = offerTo("kim", 1);
        passes(Duration.ofMinutes(3));
        List<Assignment> accepted = new ArrayList<>();
        NoticeStore stalled = stallingAfterClaiming(() -> accepted.add(engine.accept(show, offer.id(), "kim", dbTime())));

        assertThat(stalled.claim(100, WINDOW)).isEmpty();
        assertThat(store.findAssignment(offer.id())).contains(accepted.getFirst());
    }

    /** 집고 나서 마감을 미루기 전에 멈춘 서버다. 그사이에 일어난 일을 넣는다. */
    private static NoticeStore stallingAfterClaiming(Runnable meanwhile) {
        return new NoticeStore(JdbcClient.create(new DelegatingDataSource(database) {
            private int connections;

            @Override
            public Connection getConnection() throws SQLException {
                if (++connections == 2) {
                    meanwhile.run();
                }
                return super.getConnection();
            }
        }));
    }

    /**
     * 집고, 늦은 만큼 마감을 미루고, 보내고, 적는다. 그 사이의 틈마다 서버를 죽여 본다. 통신사가 가진 알림은 언제나 맞고, 다른 서버가 이어받으면 빠진
     * 것이 없다. 보낸 뒤 적기 전에 죽었을 때만 같은 알림이 한 번 더 간다.
     */
    @Test
    void everyGapIsSafeToDieIn() throws Exception {
        try (FakeCarrier fake = new FakeCarrier("127.0.0.1", 0); FakeCarrier unreachable = new FakeCarrier("127.0.0.1", 0)) {
            Carrier carrier = new Carrier("http://127.0.0.1:" + fake.port());
            unreachable.close();
            record Death(String when, int sqlSent, int carrierPort, int repeats) {
            }
            for (Death death : List.of(new Death("before claiming", 0, fake.port(), 0),
                    new Death("before postponing", 1, fake.port(), 0), new Death("before sending", 2, unreachable.port(), 0),
                    new Death("before writing it down", 2, fake.port(), 1))) {
                aSoldOutShow();
                Assignment offer = offerTo("kim", 2);
                passes(Duration.ofMinutes(3));
                CuttingDataSource connection = new CuttingDataSource(database);
                connection.dieAfter(death.sqlSent());

                Throwable thrown = catchThrowable(() -> tell(new NoticeStore(JdbcClient.create(connection)),
                        new Carrier("http://127.0.0.1:" + death.carrierPort())));

                assertThat(thrown).as(death.when()).isNotNull();
                assertThat(misdelivered(fake)).as(death.when()).isEmpty();
                theLeaseRunsOut();
                tell(notices, carrier);
                assertThat(misdelivered(fake)).as(death.when() + ", then taken over").isEmpty();
                assertThat(store.findAssignment(offer.id()).orElseThrow().notifiedAt()).as(death.when()).isNotNull();
                assertThat(fake.received().stream().filter(notice -> notice.show().equals(String.valueOf(show.id()))))
                        .as(death.when()).singleElement().extracting(FakeCarrier.Notice::repeats).isEqualTo(death.repeats());
            }
        }
    }

    private void tell(NoticeStore from, Carrier carrier) {
        for (Notice notice : from.claim(100, WINDOW)) {
            carrier.take(notice);
            from.markTold(List.of(notice));
        }
    }

    private List<String> misdelivered(FakeCarrier carrier) {
        return RelayPromises.misdelivered(JdbcSnapshots.read(jdbc, show.id()), JdbcSnapshots.delivered(jdbc, show.id(), carrier));
    }

    /** 서버가 모두 멈췄다 깨어나면 마감을 새로 준다. 전에 알린 마감은 이제 틀렸다. */
    @Test
    void anOfferThatGotNewTimeIsToldAgain() {
        Assignment offer = offerTo("kim", 1);
        Notice before = onlyOne(claim());
        notices.markTold(List.of(before));

        Assignment extended = store.extend(offer, offer.expiresAt().plusSeconds(60));
        offerTo("lee", 1);

        // 나중에 나온 제안보다 먼저 간다.
        Notice after = onlyOne(anotherServer.claim(1, WINDOW));
        assertThat(after.until()).isEqualTo(extended.expiresAt());
        assertThat(after.key()).isNotEqualTo(before.key());
    }

    /** 옛 마감을 알리던 서버가 늦게 적으려 한다. 적게 두면 새 마감을 아무도 알리지 않는다. */
    @Test
    void whoeverToldTheOldDeadlineDoesNotCountAsHavingToldTheNewOne() {
        Assignment offer = offerTo("kim", 1);
        Notice before = onlyOne(claim());
        store.extend(offer, offer.expiresAt().plusSeconds(60));

        // 다시 적어 볼 것도 없다.
        assertThat(notices.markTold(List.of(before))).isEmpty();

        assertThat(claimByAnother()).hasSize(1);
    }

    @Test
    void tellingAnOfferThatEndedMeanwhileChangesNothing() {
        Assignment offer = offerTo("kim", 1);
        Notice notice = onlyOne(claim());
        Assignment declined = engine.decline(show, offer.id(), "kim", Instant.now());

        assertThat(notices.markTold(List.of(notice))).isEmpty();

        assertThat(store.findAssignment(offer.id())).contains(declined);
    }

    /** 한꺼번에 적거나 돌려놓을 때 남이 쥔 행을 기다리면 만료와 교착이 될 수 있다. 적지 못한 것은 조금 뒤에 다시 적는다. */
    @Test
    void anOfferSomeoneIsAnsweringIsLeftOutWhenTheRestIsWrittenDown() {
        Assignment toKim = offerTo("kim", 1);
        offerTo("lee", 1);
        List<Notice> both = claim();

        TransactionTemplate answering = new TransactionTemplate(new JdbcTransactionManager(database));
        List<Notice> left = answering.execute(transaction -> {
            store.release(toKim, AssignmentStatus.DECLINED, Instant.now());
            CompletableFuture.runAsync(() -> notices.putBack(both)).orTimeout(5, TimeUnit.SECONDS).join();
            transaction.setRollbackOnly();
            return CompletableFuture.supplyAsync(() -> notices.markTold(both)).orTimeout(5, TimeUnit.SECONDS).join();
        });
        assertThat(onlyOne(left).to()).isEqualTo("kim");
        assertThat(store.findOpenOffer(waiting("kim")).orElseThrow().notifiedAt()).isNull();
        assertThat(store.findOpenOffer(waiting("lee")).orElseThrow().notifiedAt()).isNotNull();

        assertThat(notices.markTold(left)).isEmpty();
        assertThat(store.findOpenOffer(waiting("kim")).orElseThrow().notifiedAt()).isNotNull();
    }

    /** 다른 서버가 집는 중이거나 수락하는 중인 제안은 기다리지 않는다. 기다리면 한 공연이 막혔을 때 모든 공연의 알림이 선다. */
    @Test
    void anOfferSomeoneIsWorkingOnIsSkippedWithoutWaiting() {
        Assignment toKim = offerTo("kim", 1);
        offerTo("lee", 1);

        new TransactionTemplate(new JdbcTransactionManager(database)).executeWithoutResult(transaction -> {
            store.release(toKim, AssignmentStatus.DECLINED, Instant.now());

            // 바깥 트랜잭션의 연결이 아니라 새 연결로 집는다.
            List<Notice> claimed = CompletableFuture.supplyAsync(this::claim).orTimeout(5, TimeUnit.SECONDS).join();
            assertThat(onlyOne(claimed).to()).isEqualTo("lee");
        });
    }

    @Test
    void theLongestWaitingNoticesGoFirst() {
        offerTo("kim", 1);
        Assignment older = offerTo("lee", 1);
        jdbc.sql("""
                        UPDATE assignments
                        SET offered_at = offered_at - interval '1 min', notice_due_at = notice_due_at - interval '1 min'
                        WHERE id = :id""")
                .param("id", older.id()).update();

        assertThat(onlyOne(notices.claim(1, WINDOW)).to()).isEqualTo("lee");
        assertThat(onlyOne(notices.claim(1, WINDOW)).to()).isEqualTo("kim");
    }

    /** 떠나지 못해 돌려놓은 알림은 5초를 기다리지 않는다. */
    @Test
    void aNoticeThatNeverLeftIsFreeForTheOthersAtOnce() {
        offerTo("kim", 1);
        List<Notice> neverLeft = claim();

        notices.putBack(neverLeft);

        assertThat(claim()).isEmpty();
        assertThat(claimByAnother()).isEqualTo(neverLeft);
    }

    /** 어느 서버도 통신사에 닿지 못할 때 앞의 것만 되풀이해 집으면, 그 뒤의 제안은 마감이 미뤄지지 않는다. */
    @Test
    void theOnesThatNeverLeaveTakeTurns() {
        offerTo("kim", 1);
        offerTo("lee", 1);
        List<String> turns = new ArrayList<>();
        for (int turn = 0; turn < 4; turn++) {
            NoticeStore server = new NoticeStore(jdbc);
            List<Notice> neverLeft = server.claim(1, WINDOW);
            turns.add(onlyOne(neverLeft).to());
            server.putBack(neverLeft);
        }

        assertThat(turns).containsExactly("kim", "lee", "kim", "lee");
    }

    /** 통신사가 답하지 않을 때 오래된 것부터 집으면, 다시 보내는 것들이 자리를 다 차지해 새 제안이 뒤에서 기다린다. */
    @Test
    void aNewOfferGoesBeforeTheOnesThatAreTriedAgain() {
        offerTo("kim", 1);
        claim();
        theLeaseRunsOut();
        offerTo("lee", 1);

        assertThat(onlyOne(anotherServer.claim(1, WINDOW)).to()).isEqualTo("lee");
        assertThat(onlyOne(anotherServer.claim(1, WINDOW)).to()).isEqualTo("kim");
    }

    /**
     * 이 사람을 줄에 세우고 받은 제안을 돌려준다. 받을 좌석이 비어 있지 않으면 처음에 팔린 표 하나를 취소한다. 서버처럼 한 트랜잭션에서 DB의
     * 시각으로 한다.
     */
    private Assignment offerTo(String user, int partySize) {
        return new TransactionTemplate(new JdbcTransactionManager(database)).execute(transaction -> {
            Instant now = dbTime();
            long waiting = engine.join(show, user, partySize, "1", now).id();
            if (store.findOpenOffer(waiting).isEmpty()) {
                Assignment ticket = JdbcSnapshots.read(jdbc, show.id()).assignments().stream()
                        .filter(sold -> sold.waitingId() == null && sold.status() == AssignmentStatus.CONFIRMED)
                        .findFirst().orElseThrow();
                engine.cancel(show, ticket.id(), ticket.userId(), now);
            }
            return store.findOpenOffer(waiting).orElseThrow();
        });
    }

    private List<Notice> claim() {
        return notices.claim(100, WINDOW);
    }

    private List<Notice> claimByAnother() {
        return anotherServer.claim(100, WINDOW);
    }

    private long waiting(String user) {
        return store.findLive(show.id(), user).orElseThrow().id();
    }

    private Instant dbTime() {
        return shows.findWithDbTime(show.id()).orElseThrow().now();
    }

    private void theLeaseRunsOut() {
        jdbc.sql("UPDATE assignments SET notice_due_at = now()").update();
    }

    /** 시계를 돌리는 대신 모든 제안을 그만큼 옛것으로 만든다. */
    private void passes(Duration time) {
        jdbc.sql("""
                        UPDATE assignments SET offered_at = offered_at - :ms * interval '1 ms',
                            expires_at = expires_at - :ms * interval '1 ms',
                            notice_due_at = notice_due_at - :ms * interval '1 ms'
                        WHERE status = 'OFFERED'
                        """)
                .param("ms", time.toMillis()).update();
    }

    private static Notice onlyOne(List<Notice> claimed) {
        assertThat(claimed).hasSize(1);
        return claimed.getFirst();
    }
}
