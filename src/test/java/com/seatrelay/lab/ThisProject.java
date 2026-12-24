package com.seatrelay.lab;

import com.seatrelay.relay.OfferWindow;
import com.seatrelay.relay.RelayException;
import com.seatrelay.service.RelayProperties;
import com.seatrelay.service.RelayService;
import com.seatrelay.store.JdbcRelayStore;
import com.seatrelay.store.ShowLock;
import com.seatrelay.store.ShowStore;
import java.time.Duration;

/**
 * 이 프로젝트의 서비스. 서버 두 대로 나누어, 겹치는 두 요청이 늘 다른 서버로 가게 한다. 한 서버로 보내면 서버 안의 문이 먼저 줄을
 * 세워서, DB 잠금이 없어도 틀리지 않는다.
 */
final class ThisProject implements Contender {

    private static final Duration WINDOW = Duration.ofMinutes(10);

    private final RelayService one;
    private final RelayService two;

    ThisProject(LabDatabase db, ShowLock lock) {
        one = server(db, lock);
        two = server(db, lock);
    }

    private static RelayService server(LabDatabase db, ShowLock lock) {
        return new RelayService(new JdbcRelayStore(db.serviceJdbc), new ShowStore(db.serviceJdbc), lock,
                new RelayProperties(new OfferWindow(WINDOW, WINDOW, 1), 2, Duration.ZERO), db.serviceTransactions);
    }

    @Override
    public boolean accept(long offerId, String userId) {
        try {
            one.accept(offerId, userId);
            return true;
        } catch (RelayException e) {
            return false;
        }
    }

    @Override
    public void decline(long offerId, String userId) {
        one.decline(offerId, userId);
    }

    @Override
    public void join(long showId, String userId) {
        one.join(showId, userId, "1");
    }

    @Override
    public void cancel(long ticketId, String userId) {
        two.cancel(ticketId, userId);
    }

    @Override
    public void sweep(long showId) {
        two.expireOverdue(showId, 10);
    }
}
