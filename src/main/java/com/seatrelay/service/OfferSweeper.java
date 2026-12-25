package com.seatrelay.service;

import com.seatrelay.store.ShowStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 마감이 지난 제안을 찾아 다음 사람에게 넘긴다.
 *
 * <p>할 일은 모두 DB에 있다. 서버가 꺼져 있던 동안 지난 마감도 다시 켜면 첫 차례에 찾는다. 서버가 여러 대면 저마다 돌고, 같은
 * 공연을 함께 집으면 늦은 쪽은 앞의 서버가 남긴 것만 넘긴다.
 */
@Component
public class OfferSweeper {

    private static final Logger log = LoggerFactory.getLogger(OfferSweeper.class);

    /** 한 트랜잭션에서 만료하는 최대 수. 밀린 것이 많아도 공연 잠금을 오래 쥐지 않으려고 나눈다. */
    private static final int BATCH = 50;

    private final ShowStore shows;
    private final RelayService relay;

    public OfferSweeper(ShowStore shows, RelayService relay) {
        this.shows = shows;
        this.relay = relay;
    }

    @Scheduled(fixedDelayString = "${relay.sweep-interval}")
    public void sweep() {
        try {
            sweepAllShows();
        } catch (DataAccessResourceFailureException e) {
            // DB에 닿지 못하는 동안에는 1초에 한 번쯤 여기로 온다. 까닭 한 줄만 남긴다.
            log.warn("Could not look for overdue offers; trying again soon: {}", e.getMostSpecificCause().toString());
        }
    }

    private void sweepAllShows() {
        boolean more;
        do {
            more = false;
            // 공연마다 한 번씩만 하고 다음 공연으로 간다. 수천 개가 밀린 공연 하나를 다 끝낼 때까지 다른 공연이 기다리면 안 된다.
            for (long showId : shows.findIdsWithOverdueOffers()) {
                more |= expireSome(showId) == BATCH;
            }
        } while (more);
    }

    private int expireSome(long showId) {
        try {
            return relay.expireOverdue(showId, BATCH);
        } catch (PessimisticLockingFailureException e) {
            log.info("Show {} is locked for too long; trying again on the next sweep", showId);
        } catch (RuntimeException e) {
            // 한 공연의 실패가 다른 공연을 막지 않게 하고, 이 공연은 다음 차례에 다시 한다.
            log.warn("Could not expire offers of show {}; trying again on the next sweep", showId, e);
        }
        return 0;
    }
}
