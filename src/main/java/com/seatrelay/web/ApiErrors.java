package com.seatrelay.web;

import com.seatrelay.relay.RelayException;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.validation.Errors;
import org.springframework.validation.method.ParameterErrors;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * 규칙이 거절한 것, 잘못된 요청, 잠시 뒤 다시 보내야 하는 것은 RFC 9457 모양으로 답한다. 규칙이 거절한 것에는 화면이 가를 수 있게
 * {@code code}를 붙인다. 예상하지 못한 오류(500)는 스프링 부트의 기본 모양 그대로다.
 */
@RestControllerAdvice
class ApiErrors extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);

    /** 어느 헤더나 본문의 어느 값이 왜 잘못됐는지 적는다. 스프링의 기본 답은 "Validation failure"뿐이다. */
    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(HandlerMethodValidationException e,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        e.getBody().setDetail(e.getParameterValidationResults().stream().map(result -> {
            if (result instanceof ParameterErrors body) {
                return fields(body);
            }
            RequestHeader header = result.getMethodParameter().getParameterAnnotation(RequestHeader.class);
            String name = header != null ? header.value() : result.getMethodParameter().getParameterName();
            return name + ": " + result.getResolvableErrors().getFirst().getDefaultMessage();
        }).collect(Collectors.joining(", ")));
        return handleExceptionInternal(e, null, headers, status, request);
    }

    /** 본문의 어느 값이 왜 잘못됐는지 적는다. */
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException e, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {
        e.getBody().setDetail(fields(e));
        return handleExceptionInternal(e, null, headers, status, request);
    }

    private static String fields(Errors body) {
        return body.getFieldErrors().stream().map(error -> error.getField() + ": " + error.getDefaultMessage())
                .collect(Collectors.joining(", "));
    }

    @ExceptionHandler
    ProblemDetail refused(RelayException e) {
        HttpStatus status = switch (e.code()) {
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            case OFFER_EXPIRED -> HttpStatus.GONE;
            case SHOW_CLOSED, PARTY_TOO_LARGE, OFFER_ALREADY_ANSWERED, NOT_CONFIRMED -> HttpStatus.CONFLICT;
        };
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, e.getMessage());
        problem.setProperty("code", e.code());
        return problem;
    }

    /**
     * 공연 잠금이나 DB 연결을 제때 얻지 못했거나, 하던 중에 연결이 끊겼다. 끊긴 때에 따라 됐는지 안 됐는지 모를 수도 있지만, 시연용 공연
     * 만들기만 빼면 다시 보내도 결과가 같으므로 다시 보내라고 답한다.
     *
     * <p>이 서버가 잠깐 멈춘 사이 DB가 연결을 끊었으면 TransactionSystemException이 온다. 끊긴 연결에는 롤백도 할 수 없어서, 스프링이
     * 처음 난 예외를 롤백이 실패했다는 예외로 바꾼다.
     */
    @ExceptionHandler({TransientDataAccessException.class, DataAccessResourceFailureException.class,
            CannotCreateTransactionException.class, TransactionSystemException.class})
    ResponseEntity<ProblemDetail> tryAgain(RuntimeException e) {
        log.warn("Asked the caller to try again: {}", e.getMessage());
        ProblemDetail problem =
                ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "요청이 몰렸습니다. 잠시 뒤 다시 시도해 주세요.");
        problem.setProperty("code", "BUSY");
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "1").body(problem);
    }
}
