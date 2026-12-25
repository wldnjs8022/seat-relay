package com.seatrelay.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.seatrelay.IntegrationTest;
import com.seatrelay.carrier.FakeCarrier;
import com.seatrelay.carrier.FakeCarrier.Mode;
import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.AssignmentStatus;
import com.seatrelay.relay.RelayPromises;
import com.seatrelay.relay.RelayPromises.Delivered;
import com.seatrelay.relay.RelaySnapshot;
import com.seatrelay.relay.Waiting;
import com.seatrelay.store.JdbcRelayStore;
import com.seatrelay.store.JdbcSnapshots;
import com.seatrelay.store.ShowStore;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 서버를 통째로 띄우고 본다. 제안은 알림이 되어 통신사에 닿고, 통신사가 멎어도 나머지는 그대로다. */
@IntegrationTest
class NoticesTest {

    private static final Duration PATIENCE = Duration.ofSeconds(10);

    @Autowired
    FakeCarrier carrier;
    @Autowired
    RelayService relay;
    @Autowired
    ShowStore shows;
    @Autowired
    JdbcRelayStore store;
    @Autowired
    JdbcClient jdbc;

    @AfterEach
    void theCarrierIsFineAgain() {
        carrier.become(Mode.OK);
    }

    @Test
    void whoeverGetsAnOfferIsToldWhichSeatsAndUntilWhen() {
        long showId = soldOut(1, List.of(2));
        Waiting couple = relay.join(showId, "couple", 2, "1");
        cancel(showId, 0);

        Assignment offer = store.findOpenOffer(couple.id()).orElseThrow();
        await().atMost(PATIENCE).until(() -> !delivered(showId).isEmpty());

        assertThat(delivered(showId)).containsExactly(new Delivered(offer.id(), "couple", Set.of(1001, 1002), offer.expiresAt()));
        await().atMost(PATIENCE).until(() -> store.findAssignment(offer.id()).orElseThrow().notifiedAt() != null);
    }

    /**
     * 통신사가 받아 놓고 답하지 않는다. 알림마다 2초를 기다리지만 잠금도 연결도 쥐고 기다리지 않으므로 등록과 취소와 수락은 그것을 모른다. 만료를 맡은
     * 스위퍼도 제때 돈다(약속 P6).
     */
    @Test
    void aCarrierThatHangsSlowsNothingElse() {
        carrier.become(Mode.SILENT);
        long crowded = soldOut(10, List.of(1));
        for (int person = 0; person < 40; person++) {
            relay.join(crowded, "person-" + person, 1, "1");
        }
        for (int ticket = 0; ticket < 40; ticket++) {
            cancel(crowded, ticket);
        }
        await().atMost(PATIENCE).until(() -> delivered(crowded).size() >= 32);

        long calm = soldOut(1, List.of(1));
        Waiting kim = quickly(() -> relay.join(calm, "kim", 1, "1"));
        quickly(() -> cancel(calm, 0));
        Assignment ticket = quickly(() -> relay.accept(store.findOpenOffer(kim.id()).orElseThrow().id(), "kim"));
        assertThat(ticket.status()).isEqualTo(AssignmentStatus.CONFIRMED);

        // 알리지 못한 제안도 마감이 지나면 다음 사람에게 간다. 두 번째 제안까지 모두 끝난다. 스위퍼가 통신사를 기다렸다면 2초는 늦었다.
        await().atMost(PATIENCE).until(() -> snapshot(crowded).assignments().stream()
                .noneMatch(offer -> offer.status() == AssignmentStatus.OFFERED));
        RelaySnapshot after = snapshot(crowded);
        assertThat(RelayPromises.late(after, Instant.now(), Carrier.PATIENCE.minusMillis(100))).isEmpty();
        assertThat(RelayPromises.broken(after, Duration.ofSeconds(1), 2)).isEmpty();
        assertThat(RelayPromises.misdelivered(after, delivered(crowded))).isEmpty();
    }

    /** 통신사를 기다렸다면 2초는 걸렸다. */
    private static <T> T quickly(Supplier<T> request) {
        Instant start = Instant.now();
        T answer = request.get();
        assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofSeconds(1));
        return answer;
    }

    private long soldOut(int rows, List<Integer> bookings) {
        return shows.createSoldOut("겨울 공연", Instant.now().plus(Duration.ofHours(1)), rows, 4, bookings);
    }

    /** 처음에 팔린 표 가운데 하나를 취소한다. */
    private Assignment cancel(long showId, int index) {
        Assignment ticket = snapshot(showId).assignments().get(index);
        return relay.cancel(ticket.id(), ticket.userId());
    }

    private RelaySnapshot snapshot(long showId) {
        return JdbcSnapshots.read(jdbc, showId);
    }

    private List<Delivered> delivered(long showId) {
        return JdbcSnapshots.delivered(jdbc, showId, carrier);
    }
}
