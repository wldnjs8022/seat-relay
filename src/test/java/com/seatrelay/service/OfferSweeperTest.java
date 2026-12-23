package com.seatrelay.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.seatrelay.store.ShowStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 스위퍼가 공연을 도는 차례만 본다. 만료하고 넘기는 일은 {@link RelayServiceTest}가 진짜 DB로 확인한다. */
class OfferSweeperTest {

    private static final int BATCH = 50;
    private static final long BROKEN = 9;

    /** 공연마다 마감이 지난 제안의 수. */
    private final Map<Long, Integer> overdue = new TreeMap<>();
    private final List<Long> turns = new ArrayList<>();
    private final ShowStore shows = mock();
    private final RelayService relay = mock();

    @BeforeEach
    void showsWithOverdueOffers() {
        when(shows.findIdsWithOverdueOffers()).thenAnswer(call ->
                overdue.keySet().stream().filter(showId -> overdue.get(showId) > 0).toList());
        when(relay.expireOverdue(anyLong(), anyInt())).thenAnswer(call -> {
            long showId = call.getArgument(0);
            turns.add(showId);
            if (showId == BROKEN) {
                throw new IllegalStateException("this show is broken");
            }
            int expired = Math.min(overdue.get(showId), call.<Integer>getArgument(1));
            overdue.merge(showId, -expired, Integer::sum);
            return expired;
        });
    }

    @Test
    void oneSweepClearsEverythingTakingTurnsBetweenShows() {
        overdue.putAll(Map.of(1L, 2 * BATCH + 1, 2L, 1, 3L, BATCH + 1));

        new OfferSweeper(shows, relay).sweep();

        assertThat(overdue.values()).containsOnly(0);
        assertThat(turns).containsExactly(1L, 2L, 3L, 1L, 3L, 1L);
    }

    @Test
    void aBrokenShowIsLeftForTheNextSweepAndDoesNotStopTheOthers() {
        overdue.putAll(Map.of(BROKEN, 1, BROKEN + 1, 1));

        new OfferSweeper(shows, relay).sweep();

        assertThat(turns).containsExactly(BROKEN, BROKEN + 1);
    }
}
