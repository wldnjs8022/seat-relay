package com.seatrelay.relay;

/**
 * 붙은 좌석 묶음. 위치가 {@code first}부터 {@code count}개 이어진다. 줄이 바뀌면 위치를 건너뛰므로, 위치가 이어지는 좌석에는 나란히 앉을
 * 수 있다.
 */
public record SeatBlock(int first, int count) {

    public SeatBlock {
        if (count < 1) {
            throw new IllegalArgumentException("a block needs at least one seat: " + count);
        }
    }

    public int last() {
        return first + count - 1;
    }

    /** 두 묶음에 함께 들어 있는 좌석이 있는가. */
    public boolean overlaps(SeatBlock other) {
        return first <= other.last() && other.first <= last();
    }
}
