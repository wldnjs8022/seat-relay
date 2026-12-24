package com.seatrelay.lab;

import com.seatrelay.relay.OfferWindow;
import com.seatrelay.relay.RelayException;
import com.seatrelay.service.RelayProperties;
import com.seatrelay.service.RelayService;
import com.seatrelay.store.JdbcRelayStore;
import com.seatrelay.store.ShowLock;
import com.seatrelay.store.ShowStore;
import java.time.Duration;

/** 이 프로젝트의 서비스. */
final class ThisProject implements Contender {

    private static final Duration WINDOW = Duration.ofMinutes(10);

    private final RelayService service;

    ThisProject(LabDatabase db, ShowLock lock) {
        service = new RelayService(new JdbcRelayStore(db.serviceJdbc), new ShowStore(db.serviceJdbc), lock,
                new RelayProperties(new OfferWindow(WINDOW, WINDOW, 1), 2, Duration.ZERO), db.serviceTransactions);
    }

    @Override
    public boolean accept(long offerId, String userId) {
        try {
            service.accept(offerId, userId);
            return true;
        } catch (RelayException e) {
            return false;
        }
    }

    @Override
    public void decline(long offerId, String userId) {
        service.decline(offerId, userId);
    }

    @Override
    public void join(long showId, String userId, int partySize) {
        service.join(showId, userId, partySize, "1");
    }

    @Override
    public void cancel(long ticketId, String userId) {
        service.cancel(ticketId, userId);
    }

    @Override
    public void sweep(long showId) {
        service.expireOverdue(showId, 10);
    }
}
