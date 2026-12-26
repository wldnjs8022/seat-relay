package com.seatrelay.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/**
 * 요청은 저마다 가상 스레드에서 돈다. 가상 스레드는 CPU 수만큼 있는 진짜 스레드를 하나 타야 움직인다.
 *
 * <p>JDK 21에서는 가상 스레드가 {@code synchronized}를 기다리거나 그 안에서 기다리는 동안 진짜 스레드에서 내리지 않는다. 그래서 막 뜬 서버에
 * 요청이 몰리면 아주 드물게 서로를 기다리다 영원히 굳었다(docs/design.md 6절). JDK를 21로 낮추면 이 테스트가 실패한다.
 */
class VirtualThreadsTest {

    /** Hibernate Validator가 요청 값을 검사할 객체를 처음 만들 때 거는 것. */
    private final Object validator = new Object();
    /** 스프링이 처음 보는 애너테이션을 읽어 둘 때 거는 것. */
    private final ReentrantLock annotations = new ReentrantLock();

    /** 굳은 서버의 스레드 덤프에 찍힌 모습 그대로다. */
    @Test
    void requestsWaitingForEachOtherInsideSynchronizedAreNotStuckForever() throws Exception {
        annotations.lock();
        Thread first = Thread.startVirtualThread(this::readAnnotations);
        waitUntil(() -> annotations.hasQueuedThread(first));
        Thread second = Thread.startVirtualThread(this::makeValidator);
        waitUntil(() -> annotations.hasQueuedThread(second));
        List<Thread> behind = new ArrayList<>();
        for (int taken = 1; taken < Runtime.getRuntime().availableProcessors(); taken++) {
            behind.add(Thread.startVirtualThread(this::makeValidator));
        }
        waitUntil(() -> behind.stream().allMatch(request -> request.getState() == Thread.State.BLOCKED));

        // 이제 first의 차례다. 21에서는 second와 behind가 진짜 스레드를 다 쥐고 있어서 first가 탈 것이 없다.
        annotations.unlock();

        try {
            assertThat(first.join(Duration.ofSeconds(5))).as("first가 움직였다").isTrue();
        } finally {
            // 실패해도 풀어 준다. 진짜 스레드를 쥔 채로 두면 뒤에 도는 테스트까지 굳는다.
            second.interrupt();
        }
        for (Thread request : behind) {
            request.join();
        }
    }

    private void makeValidator() {
        synchronized (validator) {
            readAnnotations();
        }
    }

    private void readAnnotations() {
        try {
            annotations.lockInterruptibly();
            annotations.unlock();
        } catch (InterruptedException e) {
            // 위에서 풀어 준 것이다. 테스트가 통과했어도 올 수 있다.
        }
    }

    private static void waitUntil(BooleanSupplier condition) {
        await().pollInterval(Duration.ofMillis(5)).until(condition::getAsBoolean);
    }
}
