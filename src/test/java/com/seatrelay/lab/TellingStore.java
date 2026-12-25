package com.seatrelay.lab;

import com.seatrelay.relay.Assignment;
import com.seatrelay.relay.SeatBlock;
import com.seatrelay.relay.Waiting;
import com.seatrelay.service.Carrier;
import com.seatrelay.store.JdbcRelayStore;
import com.seatrelay.store.Notice;
import com.seatrelay.store.NoticeStore;
import java.time.Instant;
import java.util.function.Consumer;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClientException;

/** 제안을 적는 자리에서 알림도 보내는 저장소. 실험 7과 8의 비교 대상이다. 보낼 알림을 DB에서 다시 찾지 않는다. */
class TellingStore extends JdbcRelayStore {

    private final JdbcClient jdbc;
    private final Consumer<Notice> tell;

    /** 스프링이 이 클래스를 물려받는 프록시를 만들므로 private이면 안 된다. */
    TellingStore(JdbcClient jdbc, Consumer<Notice> tell) {
        super(jdbc);
        this.jdbc = jdbc;
        this.tell = tell;
    }

    /** 커밋하기 전에 보낸다. 보내지 못하면 제안도 되돌리고 503으로 답한다. */
    static TellingStore insideTheTransaction(JdbcClient jdbc, Carrier carrier) {
        return new TellingStore(jdbc, notice -> {
            try {
                carrier.take(notice);
            } catch (RestClientException e) {
                throw new TransientDataAccessResourceException("Could not tell " + notice.to(), e);
            }
        });
    }

    /** 커밋하면 모아 두고, 보내는 일은 {@link TellingService}에 맡긴다. */
    static TellingStore inTheRequest(JdbcClient jdbc) {
        return new TellingStore(jdbc, notice -> afterCommit(() -> TellingService.COMMITTED.get().add(notice)));
    }

    /** 커밋한 뒤 다른 스레드에 맡긴다. 통신사가 받지 않으면 5초마다 다시 보낸다. 보낼 것이 남았다는 것은 이 서버의 메모리만 안다. */
    static TellingStore inAnotherThread(JdbcClient jdbc, Carrier carrier) {
        return new TellingStore(jdbc,
                notice -> afterCommit(() -> Thread.startVirtualThread(() -> tellUntilTaken(carrier, notice))));
    }

    private static void afterCommit(Runnable work) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                work.run();
            }
        });
    }

    private static void tellUntilTaken(Carrier carrier, Notice notice) {
        try {
            while (!tellOnce(carrier, notice) && Instant.now().isBefore(notice.until())) {
                Thread.sleep(NoticeStore.LEASE);
            }
        } catch (InterruptedException e) {
            // 아무도 이 스레드를 깨우지 않는다.
        }
    }

    /** @return 통신사가 받아 두었다고 답했으면 참 */
    static boolean tellOnce(Carrier carrier, Notice notice) {
        try {
            carrier.take(notice);
            return true;
        } catch (RestClientException e) {
            return false;
        }
    }

    @Override
    public void offer(Waiting waiting, SeatBlock seats, Instant now, Instant expiresAt) {
        super.offer(waiting, seats, now, expiresAt);
        Assignment offer = findOpenOffer(waiting.id()).orElseThrow();
        tell.accept(new Notice(offer.id(), offer.showId(), offer.userId(),
                jdbc.sql("SELECT label FROM seats WHERE show_id = :show AND position BETWEEN :first AND :last ORDER BY position")
                        .param("show", offer.showId()).param("first", seats.first()).param("last", seats.last())
                        .query(String.class).list(), offer.expiresAt()));
    }
}
