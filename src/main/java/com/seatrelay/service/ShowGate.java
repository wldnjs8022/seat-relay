package com.seatrelay.service;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.springframework.dao.CannotAcquireLockException;

/**
 * 공연 잠금 앞에서 서버마다 먼저 세우는 줄. DB 잠금과 같은 규칙이다. 배타는 혼자, 공유는 {@value #WIDTH}까지 함께 들어간다.
 *
 * <p>약속을 지키는 것은 DB 잠금이고, 문은 DB에서 잠금을 기다리는 연결의 수를 줄일 뿐이다. 문이 없으면 한 공연에 몰린 요청이 저마다
 * 연결을 쥐고 기다려서 둘이 나빠진다. 연결 풀이 바닥나 다른 공연까지 느려진다. 그리고 그 서버가 멈추면 남은 서버가 더 오래 기다린다.
 * DB가 잠금을 쥔 연결을 끊어도, 줄 서 있던 연결 하나가 그 잠금을 받아 끊길 때까지 또 쥔다.
 */
final class ShowGate {

    /** 한 공연의 등록이 함께 쓰는 연결의 수. 연결 풀의 4분의 1이다. */
    static final int WIDTH = 5;

    /** 번호가 이만큼 떨어진 공연끼리는 문을 함께 쓴다. 공연마다 만들면 없는 공연 번호를 보내는 것만으로 메모리가 찬다. */
    private static final int GATES = 1024;

    private final Semaphore[] gates =
            Stream.generate(() -> new Semaphore(WIDTH, true)).limit(GATES).toArray(Semaphore[]::new);
    private final Duration patience;

    ShowGate(Duration patience) {
        this.patience = patience;
    }

    <T> T alone(long showId, Supplier<T> work) {
        return alone(showId, patience, work);
    }

    /** 차례를 {@code patience}까지만 기다린다. 0이면 지금 문이 비어 있을 때만 들어간다. */
    <T> T alone(long showId, Duration patience, Supplier<T> work) {
        return enter(showId, WIDTH, patience, work);
    }

    <T> T together(long showId, Supplier<T> work) {
        return enter(showId, 1, patience, work);
    }

    private <T> T enter(long showId, int width, Duration patience, Supplier<T> work) {
        Semaphore gate = gates[(int) Math.floorMod(showId, (long) GATES)];
        if (!acquire(gate, width, patience)) {
            throw new CannotAcquireLockException("Show " + showId + " is busy; waited " + patience + " at the gate");
        }
        try {
            return work.get();
        } finally {
            gate.release(width);
        }
    }

    private static boolean acquire(Semaphore gate, int width, Duration patience) {
        try {
            return gate.tryAcquire(width, patience.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
