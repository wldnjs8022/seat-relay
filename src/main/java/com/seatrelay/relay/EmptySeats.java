package com.seatrelay.relay;

import java.time.Instant;
import java.util.Collections;
import java.util.Comparator;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;

/** 공연 하나의 빈 좌석. 줄의 앞에서부터 나눠 주는 대로 줄어든다. */
public final class EmptySeats {

    /** 좌석의 위치와 그 좌석이 빈 때. */
    private final NavigableMap<Integer, Instant> emptySince;

    public EmptySeats(NavigableMap<Integer, Instant> emptySince) {
        this.emptySince = new TreeMap<>(emptySince);
    }

    /** 지금 나란히 앉을 수 있는 가장 큰 일행의 인원. 빈 좌석이 없으면 0이다. */
    public int longestRun() {
        int longest = 0;
        int run = 0;
        for (int position : emptySince.keySet()) {
            run = emptySince.containsKey(position - 1) ? run + 1 : 1;
            longest = Math.max(longest, run);
        }
        return longest;
    }

    /**
     * 이 사람이 받을 묶음. 인원만큼 붙어서 비어 있어야 하고, 전에 제안받은 좌석이 하나라도 들어 있으면 안 된다. 여럿이면 먼저 갖춰진 묶음, 곧
     * 마지막 좌석이 먼저 빈 묶음이고, 그것도 같으면 위치가 앞선 묶음이다.
     */
    public Optional<SeatBlock> blockFor(Candidate candidate) {
        return emptySince.keySet().stream()
                .map(first -> new SeatBlock(first, candidate.waiting().partySize()))
                .filter(block -> seatsOf(block).size() == block.count())
                .filter(block -> candidate.offered().stream().noneMatch(block::overlaps))
                .min(Comparator.comparing((SeatBlock block) -> Collections.max(seatsOf(block).values()))
                        .thenComparing(SeatBlock::first));
    }

    /** 이 묶음에 주인이 생겼다. */
    public void take(SeatBlock block) {
        seatsOf(block).clear();
    }

    private NavigableMap<Integer, Instant> seatsOf(SeatBlock block) {
        return emptySince.subMap(block.first(), true, block.last(), true);
    }
}
