package com.seatrelay.web;

import com.seatrelay.relay.RelayException;
import com.seatrelay.relay.RelayException.Code;
import com.seatrelay.service.RelayService;
import com.seatrelay.store.BoardReader;
import com.seatrelay.store.BoardReader.Answer;
import com.seatrelay.store.BoardReader.Place;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 줄 서기와 제안에 답하기. 응답을 받지 못했으면 그대로 다시 보내도 된다.
 *
 * <p>답하기, 취소, 나가기는 번호로 가리킨 것 하나를 끝내는 일이라 두 번 해도 한 번 한 것과 같다. 줄 서기는 새 대기를 만들므로 요청마다
 * 부르는 쪽이 지은 {@value #KEY}가 있어야 한다. 다시 보낼 때는 같은 값을 쓴다.
 *
 * <p>누구인지는 {@value #USER} 헤더를 그대로 믿는다. 로그인은 앞단이 끝냈다고 본다. 인터넷에 그대로 내놓으면 안 된다.
 */
@RestController
@RequestMapping("/api")
class RelayController {

    private static final String USER = "X-User-Id";
    /** 헤더에는 영문과 숫자만 안전하게 실린다. 한글을 그대로 보내면 깨진 글자로 읽혀서, 받지 않으면 깨진 이름이 줄에 선다. */
    private static final String NAME = "[A-Za-z0-9_-]{1,40}";
    private static final String KEY = "Idempotency-Key";

    /** @param partySize 인원. 이만큼 붙은 좌석을 한꺼번에 제안받는다. 몇 명까지 함께 설 수 있는지는 공연마다 다르다. */
    record Party(@NotNull @Min(1) Integer partySize) {
    }

    private final RelayService relay;
    private final BoardReader boards;

    RelayController(RelayService relay, BoardReader boards) {
        this.relay = relay;
        this.boards = boards;
    }

    /** @param party 없으면 혼자다. */
    @PostMapping("/shows/{showId}/waitings")
    Place join(@PathVariable long showId, @RequestHeader(USER) @Pattern(regexp = NAME) String userId,
            @RequestHeader(KEY) @NotBlank @Size(max = 64) String requestId,
            @Valid @RequestBody(required = false) Party party) {
        int partySize = party == null ? 1 : party.partySize();
        return place(relay.join(showId, userId, partySize, requestId).id(), userId);
    }

    @GetMapping("/waitings/{waitingId}")
    Place place(@PathVariable long waitingId, @RequestHeader(USER) @Pattern(regexp = NAME) String userId) {
        return boards.place(waitingId, userId)
                .orElseThrow(() -> new RelayException(Code.NOT_FOUND, "대기를 찾을 수 없습니다."));
    }

    @DeleteMapping("/waitings/{waitingId}")
    Place leave(@PathVariable long waitingId, @RequestHeader(USER) @Pattern(regexp = NAME) String userId) {
        relay.leave(waitingId, userId);
        return place(waitingId, userId);
    }

    @PostMapping("/assignments/{assignmentId}/accept")
    Answer accept(@PathVariable long assignmentId, @RequestHeader(USER) @Pattern(regexp = NAME) String userId) {
        return boards.answer(relay.accept(assignmentId, userId));
    }

    @PostMapping("/assignments/{assignmentId}/decline")
    Answer decline(@PathVariable long assignmentId, @RequestHeader(USER) @Pattern(regexp = NAME) String userId) {
        return boards.answer(relay.decline(assignmentId, userId));
    }

    @PostMapping("/assignments/{assignmentId}/cancel")
    Answer cancel(@PathVariable long assignmentId, @RequestHeader(USER) @Pattern(regexp = NAME) String userId) {
        return boards.answer(relay.cancel(assignmentId, userId));
    }
}
