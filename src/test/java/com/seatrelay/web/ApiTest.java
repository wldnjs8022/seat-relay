package com.seatrelay.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.jayway.jsonpath.JsonPath;
import com.seatrelay.IntegrationTest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

/** HTTP로 본 서버. 좌석이 A1, A2인 매진 공연이다. */
@IntegrationTest
class ApiTest {

    @Autowired
    MockMvcTester mvc;
    @Autowired
    JdbcClient jdbc;

    int showId;

    @BeforeEach
    void aSoldOutShow() {
        showId = read(post("/api/shows", null, """
                {"title": "겨울 공연", "rows": 1, "seatsPerRow": 2, "closesInMinutes": 60}"""), 201, "$.id");
    }

    @Test
    void aCancelledSeatGoesFromTheFirstBuyerToTheHeadOfTheLine() {
        int kim = join("kim");
        int lee = join("lee");
        assertThat(this.<Integer>place(lee, "lee", "$.ahead")).isEqualTo(1);

        int ticket = cancelSeat(0);
        assertThat(this.<String>place(kim, "kim", "$.status")).isEqualTo("OFFERED");
        assertThat(this.<String>place(kim, "kim", "$.offer.seat")).isEqualTo("A1");
        assertThat(this.<Integer>place(lee, "lee", "$.ahead")).isZero();
        assertThat(board("$.seats[0].state").toString()).isEqualTo("OFFERED");

        int offer = place(kim, "kim", "$.offer.assignmentId");
        assertThat(this.<String>read(post("/api/assignments/" + offer + "/accept", "kim", null), 200, "$.status"))
                .isEqualTo("CONFIRMED");
        // 응답을 못 받은 줄 알고 다시 보내도 같은 답이다.
        assertThat(this.<String>read(post("/api/assignments/" + offer + "/accept", "kim", null), 200, "$.status"))
                .isEqualTo("CONFIRMED");
        assertThat(this.<String>read(post("/api/assignments/" + ticket + "/cancel", "buyer-A1", null), 200, "$.status"))
                .isEqualTo("CANCELLED");

        assertThat(this.<String>place(kim, "kim", "$.status")).isEqualTo("SEATED");
        int seatId = board("$.seats[0].id");
        List<String> holders = read(mvc.get().uri("/api/shows/{show}/seats/{seat}/holders", showId, seatId).exchange(), 200,
                "$[*].userId");
        assertThat(holders).containsExactly("buyer-A1", "kim");
        List<String> moves = board("$.moves[*].kind");
        assertThat(moves).containsExactly("CONFIRMED", "OFFERED", "CANCELLED");
    }

    @Test
    void aLateAnswerIsGoneAndASecondDifferentAnswerIsAConflict() {
        int kim = join("kim");
        int lee = join("lee");
        cancelSeat(0);
        int toKim = place(kim, "kim", "$.offer.assignmentId");
        await().atMost(Duration.ofSeconds(10)).until(() -> "OFFERED".equals(place(lee, "lee", "$.status")));

        assertRefused(post("/api/assignments/" + toKim + "/accept", "kim", null), 410, "OFFER_EXPIRED");

        int toLee = place(lee, "lee", "$.offer.assignmentId");
        read(post("/api/assignments/" + toLee + "/decline", "lee", null), 200, "$.status");
        assertRefused(post("/api/assignments/" + toLee + "/accept", "lee", null), 409, "OFFER_ALREADY_ANSWERED");
        assertRefused(post("/api/assignments/" + toLee + "/cancel", "lee", null), 409, "NOT_CONFIRMED");
    }

    @Test
    void theSecondOfferIsTheLastAndDecliningItLeavesTheLine() {
        int kim = join("kim");
        cancelSeat(0);
        assertThat(this.<Boolean>place(kim, "kim", "$.offer.last")).isFalse();
        read(post("/api/assignments/" + place(kim, "kim", "$.offer.assignmentId") + "/decline", "kim", null), 200, "$.status");
        assertThat(this.<String>place(kim, "kim", "$.status")).isEqualTo("WAITING");

        cancelSeat(1);
        assertThat(this.<Boolean>place(kim, "kim", "$.offer.last")).isTrue();
        read(post("/api/assignments/" + place(kim, "kim", "$.offer.assignmentId") + "/decline", "kim", null), 200, "$.status");
        assertThat(this.<String>place(kim, "kim", "$.status")).isEqualTo("LEFT");
    }

    @Test
    void theSameJoinSentAgainReturnsTheSamePlace() {
        int kim = read(postJoin(showId, "kim", "1"), 200, "$.waitingId");

        assertThat(this.<Integer>read(postJoin(showId, "kim", "1"), 200, "$.waitingId")).isEqualTo(kim);
        mvc.delete().uri("/api/waitings/{id}", kim).header("X-User-Id", "kim").exchange();
        assertThat(this.<Integer>read(postJoin(showId, "kim", "1"), 200, "$.waitingId")).isEqualTo(kim);
        assertThat(this.<Integer>board("$.waitingCount")).isZero();
        assertThat(this.<Integer>read(postJoin(showId, "kim", "2"), 200, "$.waitingId")).isGreaterThan(kim);
    }

    @Test
    void peopleInALongLineAreCountedOnlyUpToAThousand() {
        jdbc.sql("""
                        INSERT INTO waitings (show_id, user_id, status, joined_at)
                        SELECT :showId, 'person-' || n, 'WAITING', now() FROM generate_series(1, 1200) n
                        """).param("showId", showId).update();

        assertThat(this.<Integer>place(join("kim"), "kim", "$.ahead")).isEqualTo(1000);
        assertThat(this.<Integer>board("$.waitingCount")).isEqualTo(1000);
    }

    @Test
    void leavingTheLine() {
        int kim = join("kim");

        assertThat(this.<String>read(mvc.delete().uri("/api/waitings/{id}", kim).header("X-User-Id", "kim").exchange(), 200,
                "$.status")).isEqualTo("LEFT");
        assertThat(this.<Integer>board("$.waitingCount")).isZero();
    }

    @Test
    void missingThingsAndOtherPeoplesThingsAreNotFound() {
        int kim = join("kim");
        cancelSeat(0);
        int toKim = place(kim, "kim", "$.offer.assignmentId");

        assertRefused(post("/api/assignments/" + toKim + "/accept", "lee", null), 404, "NOT_FOUND");
        assertRefused(post("/api/assignments/999999999/accept", "kim", null), 404, "NOT_FOUND");
        assertRefused(mvc.get().uri("/api/waitings/{id}", kim).header("X-User-Id", "lee").exchange(), 404, "NOT_FOUND");
        assertRefused(mvc.get().uri("/api/shows/999999999").exchange(), 404, "NOT_FOUND");
        assertRefused(postJoin(999999999, "kim", "1"), 404, "NOT_FOUND");
    }

    @Test
    void badRequestsAreRefusedBeforeTheyReachTheRules() {
        assertThat(postJoin(showId, null, "1")).hasStatus(400);
        assertThat(postJoin(showId, " ", "1")).hasStatus(400);
        assertThat(postJoin(showId, "k".repeat(41), "1")).hasStatus(400);
        assertThat(postJoin(showId, "kim", null)).hasStatus(400);
        assertThat(postJoin(showId, "kim", " ")).hasStatus(400);
        assertThat(postJoin(showId, "kim", "1".repeat(65))).hasStatus(400);
        assertThat(post("/api/shows", null, """
                {"title": "", "rows": 0, "seatsPerRow": 2, "closesInMinutes": 60}""")).hasStatus(400);
        assertThat(post("/api/shows", null, """
                {"title": "PostgreSQL은 \\u0000을 담지 못한다", "rows": 1, "seatsPerRow": 2, "closesInMinutes": 60}"""))
                .hasStatus(400);
        assertThat(post("/api/shows", null, "{")).hasStatus(400);
    }

    @Test
    void aRefusedRequestSaysWhichValueIsWrong() {
        // 헤더의 글자는 한 바이트가 한 글자로 읽힌다. "김"을 그대로 보내면 이렇게 도착한다.
        String garbled = new String("김지원".getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);

        assertThat(this.<String>read(postJoin(showId, garbled, "1"), 400, "$.detail")).startsWith("X-User-Id: ");
        assertThat(this.<String>read(post("/api/shows", null, """
                {"title": "겨울 공연", "rows": 0, "seatsPerRow": 2, "closesInMinutes": 60}"""), 400, "$.detail"))
                .startsWith("rows: ");
    }

    private int join(String userId) {
        return read(postJoin(showId, userId, UUID.randomUUID().toString()), 200, "$.waitingId");
    }

    private MvcTestResult postJoin(int showId, String userId, String key) {
        var request = mvc.post().uri("/api/shows/{id}/waitings", showId);
        if (userId != null) {
            request.header("X-User-Id", userId);
        }
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        return request.exchange();
    }

    /** 처음 예매한 사람이 취소한다. */
    private int cancelSeat(int seat) {
        int ticket = board("$.seats[" + seat + "].assignmentId");
        String owner = board("$.seats[" + seat + "].userId");
        read(post("/api/assignments/" + ticket + "/cancel", owner, null), 200, "$.status");
        return ticket;
    }

    private <T> T place(int waitingId, String userId, String path) {
        return read(mvc.get().uri("/api/waitings/{id}", waitingId).header("X-User-Id", userId).exchange(), 200, path);
    }

    private <T> T board(String path) {
        return read(mvc.get().uri("/api/shows/{id}", showId).exchange(), 200, path);
    }

    private MvcTestResult post(String path, String userId, String json) {
        var request = mvc.post().uri(path);
        if (userId != null) {
            request.header("X-User-Id", userId);
        }
        if (json != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(json);
        }
        return request.exchange();
    }

    private static void assertRefused(MvcTestResult result, int status, String code) {
        assertThat(ApiTest.<String>read(result, status, "$.code")).isEqualTo(code);
    }

    private static <T> T read(MvcTestResult result, int status, String path) {
        assertThat(result).hasStatus(status);
        try {
            return JsonPath.read(result.getResponse().getContentAsString(StandardCharsets.UTF_8), path);
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }
}
