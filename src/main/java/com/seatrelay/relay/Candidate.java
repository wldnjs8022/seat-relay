package com.seatrelay.relay;

import java.util.List;

/**
 * 줄에 서 있어서 빈 좌석을 제안받을 수도 있는 사람.
 *
 * @param offered 이번에 줄을 선 뒤로 제안받은 묶음. 이 가운데 한 좌석이라도 든 묶음은 다시 제안하지 않는다.
 */
public record Candidate(Waiting waiting, List<SeatBlock> offered) {
}
