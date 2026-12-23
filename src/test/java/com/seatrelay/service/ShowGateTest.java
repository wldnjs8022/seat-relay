package com.seatrelay.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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
        assertThat(insideTogether(ShowGate.WIDTH - 1, () -> gate.together(SHOW, () -> "last one in"))).isEqualTo("last one in");
        assertBusy(() -> insideTogether(ShowGate.WIDTH, () -> gate.together(SHOW, () -> "one too many")));
        assertBusy(() -> insideTogether(1, () -> gate.alone(SHOW, () -> "alone")));
    }

    /** 새치기를 두면, 등록이 끊이지 않는 동안 취소는 문이 통째로 비는 때를 만나지 못한다. */
    @Test
    void whoeverComesLaterDoesNotSlipInAheadOfSomeoneWaiting() throws Exception {
        ShowGate patient = new ShowGate(Duration.ofSeconds(10));
        FutureTask<String> cancelling = new FutureTask<>(() -> patient.alone(SHOW, () -> "cancelled"));
        FutureTask<String> joining = new FutureTask<>(() -> patient.together(SHOW, () -> "joined"));

        patient.together(SHOW, () -> {
            Thread first = Thread.ofPlatform().start(cancelling);
            await().pollInterval(Duration.ofMillis(5)).until(() -> first.getState() == Thread.State.TIMED_WAITING);
            Thread.ofPlatform().start(joining);
            // 자리가 넷이나 비었어도, 먼저 온 취소가 기다리고 있으면 들어가지 못한다.
            assertThatExceptionOfType(TimeoutException.class).isThrownBy(() -> joining.get(200, TimeUnit.MILLISECONDS));
            return "done";
        });

        assertThat(cancelling.get()).isEqualTo("cancelled");
        assertThat(joining.get()).isEqualTo("joined");
    }

    @Test
    void theGateOpensAgainWhenTheWorkFails() {
        assertThatIllegalStateException().isThrownBy(() -> gate.alone(SHOW, () -> {
            throw new IllegalStateException();
        }));

        assertThat(gate.alone(SHOW, () -> "in")).isEqualTo("in");
    }

    /** {@code people}명이 함께 들어가 있는 동안 {@code work}를 한다. */
    private String insideTogether(int people, Supplier<String> work) {
        return people == 0 ? work.get() : gate.together(SHOW, () -> insideTogether(people - 1, work));
    }

    private static void assertBusy(Supplier<String> entering) {
        assertThatExceptionOfType(PessimisticLockingFailureException.class).isThrownBy(entering::get);
    }
}
