package com.seatrelay.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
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
    void whoeverComesLaterDoesNotSlipInAheadOfSomeoneWaiting() {
        ShowGate patient = new ShowGate(Duration.ofMillis(500));
        patient.together(SHOW, () -> {
            Thread cancelling = Thread.ofPlatform().start(() -> assertBusy(() -> patient.alone(SHOW, () -> "alone")));
            await().pollInterval(Duration.ofMillis(5)).until(() -> cancelling.getState() == Thread.State.TIMED_WAITING);

            long since = System.nanoTime();
            patient.together(SHOW, () -> "joined later");

            assertThat(Duration.ofNanos(System.nanoTime() - since)).as("until the one waiting gave up")
                    .isGreaterThan(Duration.ofMillis(100));
            return "done";
        });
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
