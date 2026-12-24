package com.seatrelay.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.dao.PessimisticLockingFailureException;

/** 문은 누가 들어갔는지 따지지 않는다. 그래서 스레드 하나가 겹쳐 들어가는 것으로 여럿이 함께 온 것을 흉내 낸다. */
class ShowGateTest {

    private static final long SHOW = 1;

    private final ShowGate gate = new ShowGate(Duration.ofMillis(20));

    @Test
    void whoeverIsAloneKeepsEveryoneElseOutOfThatShowOnly() {
        assertThat(gate.alone(SHOW, () -> {
            assertBusy(() -> gate.alone(SHOW, () -> "alone"));
            assertBusy(() -> gate.together(SHOW, () -> "together"));
            return gate.alone(SHOW + 1, () -> "another show");
        })).isEqualTo("another show");
    }

    @Test
    void joinsShareTheGateUpToItsWidth() {
        assertThat(inside(gate, ShowGate.WIDTH - 1, () -> gate.together(SHOW, () -> "last one in"))).isEqualTo("last one in");
        assertBusy(() -> inside(gate, ShowGate.WIDTH, () -> gate.together(SHOW, () -> "one too many")));
        assertBusy(() -> inside(gate, 1, () -> gate.alone(SHOW, () -> "alone")));
    }

    /** 새치기를 두면, 등록이 끊이지 않는 동안 취소는 문이 통째로 비는 때를 만나지 못한다. */
    @Test
    void whoeverComesLaterDoesNotSlipInAheadOfSomeoneWaiting() throws Exception {
        ShowGate patient = new ShowGate(Duration.ofSeconds(10));
        FutureTask<String> cancelling = new FutureTask<>(() -> patient.alone(SHOW, () -> "cancelled"));
        FutureTask<String> joining = new FutureTask<>(() -> patient.together(SHOW, () -> "joined"));

        patient.together(SHOW, () -> {
            startAndLetWait(cancelling);
            Thread.ofPlatform().start(joining);
            // 자리가 넷이나 비었어도, 먼저 온 취소가 기다리고 있으면 들어가지 못한다.
            assertThatExceptionOfType(TimeoutException.class).isThrownBy(() -> joining.get(200, TimeUnit.MILLISECONDS));
            return "done";
        });

        assertThat(cancelling.get()).isEqualTo("cancelled");
        assertThat(joining.get()).isEqualTo("joined");
    }

    /** 등록과 한 줄에 세우면, 만 명이 한꺼번에 등록했을 때 그 뒤에 온 수락이 2초 가까이 기다린다. */
    @Test
    void aRushOfJoinsDoesNotKeepAnAnswerWaiting() throws Exception {
        ShowGate patient = new ShowGate(Duration.ofSeconds(10));
        List<String> entered = Collections.synchronizedList(new ArrayList<>());
        List<Thread> waiting = new ArrayList<>();

        inside(patient, ShowGate.WIDTH, () -> {
            for (int i = 0; i < 4 * ShowGate.WIDTH; i++) {
                waiting.add(startAndLetWait(() -> patient.together(SHOW, () -> entered.add("join"))));
            }
            waiting.add(startAndLetWait(() -> patient.alone(SHOW, () -> entered.add("accept"))));
            return "done";
        });
        for (Thread thread : waiting) {
            thread.join();
        }

        assertThat(entered).hasSize(waiting.size()).startsWith("accept");
    }

    /** 새치기를 두면, 등록이 몰렸을 때 먼저 온 사람이 503을 받고 방금 온 사람이 들어간다. */
    @Test
    void joinsWaitOutsideInTheOrderTheyCame() throws Exception {
        ShowGate patient = new ShowGate(Duration.ofSeconds(10));
        List<Integer> entered = Collections.synchronizedList(new ArrayList<>());
        List<Thread> waiting = new ArrayList<>();

        inside(patient, ShowGate.WIDTH - 1, () -> {
            // 새치기는 때가 맞아야 일어난다. 그래서 여러 번 해 본다.
            for (int i = 0; i < 40; i += 2) {
                int number = i;
                patient.together(SHOW, () ->
                        waiting.add(startAndLetWait(() -> patient.together(SHOW, () -> entered.add(number)))));
                // 방금 난 자리는 기다리던 등록의 것이다.
                patient.together(SHOW, () -> entered.add(number + 1));
            }
            return "done";
        });
        for (Thread thread : waiting) {
            thread.join();
        }

        assertThat(entered).hasSize(40).isSorted();
    }

    /** 등록은 바깥과 문 앞, 두 군데서 기다린다. 두 번 다 끝까지 기다리면 nginx가 기다리는 6초를 넘긴다. */
    @Test
    void aJoinThatWaitsOutsideWaitsThatMuchLessAtTheGate() throws Exception {
        ShowGate slow = new ShowGate(Duration.ofSeconds(1));
        FutureTask<Duration> refused = new FutureTask<>(() -> {
            long sent = System.nanoTime();
            assertBusy(() -> slow.together(SHOW, () -> "joined"));
            return Duration.ofNanos(System.nanoTime() - sent);
        });

        inside(slow, ShowGate.WIDTH, () -> {
            startAndLetWait(refused);
            LockSupport.parkNanos(Duration.ofMillis(800).toNanos());
            // 등록이 문 앞에 서기 전에 온 취소가 먼저 들어가서 놓지 않는다.
            startAndLetWait(() -> slow.alone(SHOW, () -> {
                await().until(refused::isDone);
                return "cancelled";
            }));
            return "done";
        });

        // 문 앞에서 1초를 다시 다 기다렸으면 1.8초가 넘는다.
        assertThat(refused.get()).isLessThan(Duration.ofMillis(1_700));
    }

    @Test
    void theGateOpensAgainWhenTheWorkFails() {
        assertThatIllegalStateException().isThrownBy(() -> gate.alone(SHOW, () -> {
            throw new IllegalStateException();
        }));

        assertThat(gate.alone(SHOW, () -> "in")).isEqualTo("in");
    }

    /** 문 앞에서 거절당한 등록은 바깥 자리도 내놓는다. 쥔 채로 가면 다섯 번 만에 그 공연은 이 서버에서 다시는 등록을 받지 못한다. */
    @Test
    void aJoinRefusedAtTheGateGivesItsPlaceOutsideBack() {
        gate.alone(SHOW, () -> {
            for (int i = 0; i < ShowGate.WIDTH; i++) {
                assertBusy(() -> gate.together(SHOW, () -> "joined"));
            }
            return "cancelled";
        });

        assertThat(gate.together(SHOW, () -> "joined")).isEqualTo("joined");
    }

    /** 등록 {@code people}건이 함께 들어가 있는 동안 {@code work}를 한다. */
    private static String inside(ShowGate gate, int people, Supplier<String> work) {
        return people == 0 ? work.get() : gate.together(SHOW, () -> inside(gate, people - 1, work));
    }

    /** 들어가지 못하고 기다리기 시작할 때까지 본다. */
    private static Thread startAndLetWait(Runnable entering) {
        Thread thread = Thread.ofPlatform().start(entering);
        await().pollInterval(Duration.ofMillis(5)).until(() -> thread.getState() == Thread.State.TIMED_WAITING);
        return thread;
    }

    private static void assertBusy(Supplier<String> entering) {
        assertThatExceptionOfType(PessimisticLockingFailureException.class).isThrownBy(entering::get);
    }
}
