package com.seatrelay.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLTransientConnectionException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 규칙이 아니라 DB 때문에 못 한 요청에 어떻게 답하나. */
class ApiErrorsTest {

    static List<RuntimeException> worthTryingAgain() {
        return List.of(
                new CannotAcquireLockException("the show lock is taken"),
                new CannotCreateTransactionException("no connection", new SQLTransientConnectionException("pool is empty")),
                new DataAccessResourceFailureException("the connection broke"),
                new TransactionSystemException("could not roll back on a broken connection"));
    }

    @ParameterizedTest
    @MethodSource("worthTryingAgain")
    void failuresThatMayPassAskTheCallerToTryAgain(RuntimeException failure) {
        assertThat(answerTo(failure).get().uri("/")).hasStatus(503).hasHeader("Retry-After", "1")
                .bodyJson().extractingPath("$.code").isEqualTo("BUSY");
    }

    @Test
    void aBrokenPromiseCaughtByTheDatabaseIsNotSomethingToTryAgain() {
        assertThat(answerTo(new DataIntegrityViolationException("two live assignments for one seat")).get().uri("/"))
                .hasFailed();
    }

    private static MockMvcTester answerTo(RuntimeException failure) {
        // 메서드 안의 클래스라서 이 패키지를 스캔하는 실험용 서버에는 올라가지 않는다.
        @RestController
        class Failing {

            @GetMapping("/")
            String fail() {
                throw failure;
            }
        }
        return MockMvcTester.of(List.of(new Failing()), builder -> builder.setControllerAdvice(new ApiErrors()).build());
    }
}
