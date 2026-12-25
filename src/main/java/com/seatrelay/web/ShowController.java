package com.seatrelay.web;

import com.seatrelay.relay.RelayException;
import com.seatrelay.relay.RelayException.Code;
import com.seatrelay.relay.Show;
import com.seatrelay.store.BoardReader;
import com.seatrelay.store.BoardReader.Board;
import com.seatrelay.store.BoardReader.Holder;
import com.seatrelay.store.ShowStore;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** 공연과 현황. 시연용이라 누구나 만들고 모든 사람의 이름을 볼 수 있다. */
@RestController
@RequestMapping("/api/shows")
class ShowController {

    /** @param bookings 예매 하나가 산 좌석의 수. 줄마다 이 차례로 되풀이한다. 없으면 모두 한 장씩 샀다. */
    record NewShow(@NotBlank @Size(max = 60) @Pattern(regexp = "\\P{Cntrl}*") String title,
            @NotNull @Min(1) @Max(26) Integer rows, @NotNull @Min(1) @Max(40) Integer seatsPerRow,
            @NotNull @Min(1) @Max(7 * 24 * 60) Integer closesInMinutes,
            @Size(min = 1, max = 40) List<@NotNull @Min(1) @Max(4) Integer> bookings) {
    }

    private final ShowStore shows;
    private final BoardReader boards;

    ShowController(ShowStore shows, BoardReader boards) {
        this.shows = shows;
        this.boards = boards;
    }

    @GetMapping
    List<Show> list() {
        return boards.shows();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Show create(@Valid @RequestBody NewShow request) {
        Instant closeAt = Instant.now().plus(Duration.ofMinutes(request.closesInMinutes()));
        List<Integer> bookings = request.bookings() == null ? List.of(1) : request.bookings();
        long showId = shows.createSoldOut(request.title(), closeAt, request.rows(), request.seatsPerRow(), bookings);
        return shows.findWithDbTime(showId).orElseThrow().show();
    }

    @GetMapping("/{showId}")
    Board board(@PathVariable long showId) {
        return boards.board(showId)
                .orElseThrow(() -> new RelayException(Code.NOT_FOUND, "공연을 찾을 수 없습니다."));
    }

    @GetMapping("/{showId}/seats/{seatId}/holders")
    List<Holder> holders(@PathVariable long showId, @PathVariable long seatId) {
        return boards.holders(showId, seatId);
    }
}
