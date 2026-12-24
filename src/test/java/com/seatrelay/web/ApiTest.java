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
        assertThat(this.<List<String>>place(kim, "kim", "$.offer.seats")).containsExactly("A1");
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

    /** 둘이 온 kim이 앞이고 혼자 온 lee가 뒤다. */
    @Test
    void aPartyOfTwoWaitsForTwoSeatsSideBySideAndTakesThemTogether() {
        int kim = read(postJoin(showId, "kim", "1", 2), 200, "$.waitingId");
        int lee = join("lee");
        assertThat(this.<List<Integer>>board("$.line[*].partySize")).containsExactly(2, 1);

        cancelSeat(0);
        assertThat(this.<String>place(kim, "kim", "$.status")).isEqualTo("WAITING");
        assertThat(this.<List<String>>place(lee, "lee", "$.offer.seats")).containsExactly("A1");
        answer(lee, "lee", "decline", "A1");
        cancelSeat(1);
        assertThat(this.<Integer>place(kim, "kim", "$.partySize")).isEqualTo(2);
        assertThat(this.<List<String>>place(kim, "kim", "$.offer.seats")).containsExactly("A1", "A2");
        assertThat(this.<List<Integer>>board("$.seats[*].assignmentId")).hasSize(2).containsOnly(offerOf(kim, "kim"));

        int ticket = answer(kim, "kim", "accept", "A1", "A2");
        assertThat(this.<List<String>>board("$.seats[*].state")).containsExactly("TAKEN", "TAKEN");
        assertThat(this.<List<String>>board("$.moves[0].seats")).containsExactly("A1", "A2");
        for (int seat = 0; seat < 2; seat++) {
            int seatId = board("$.seats[" + seat + "].id");
            assertThat(this.<String>read(mvc.get().uri("/api/shows/{show}/seats/{seat}/holders", showId, seatId).exchange(), 200,
                    "$[-1].userId")).isEqualTo("kim");
        }

        // 통째로 취소한다. A1은 lee가 한 번 거절했으므로 A2만 간다.
        assertThat(this.<List<String>>read(post("/api/assignments/" + ticket + "/cancel", "kim", null), 200, "$.seats"))
                .containsExactly("A1", "A2");
        assertThat(this.<List<String>>place(lee, "lee", "$.offer.seats")).containsExactly("A2");
        assertThat(this.<List<String>>board("$.seats[*].state")).containsExactly("EMPTY", "OFFERED");
    }

    @Test
    void aPartyThatCannotSitTogetherHereIsRefused() {
        assertThat(this.<Integer>board("$.show.maxParty")).isEqualTo(2);

        assertRefused(postJoin(showId, "kim", "1", 3), 409, "PARTY_TOO_LARGE");
        assertThat(this.<Integer>board("$.waitingCount")).isZero();
    }

    /** 인원을 바꾸려면 나갔다가 다시 서야 한다. 바꿔서 다시 등록하면 전에 선 자리를 알려 주고, 답에 적힌 인원으로 그것을 알 수 있다. */
    @Test
    void joiningAgainWithAnotherPartySizeReturnsThePlaceThatIsAlreadyThere() {
        int kim = join("kim");

        MvcTestResult again = postJoin(showId, "kim", "2", 2);

        assertThat(this.<Integer>read(again, 200, "$.waitingId")).isEqualTo(kim);
        assertThat(this.<Integer>read(again, 200, "$.partySize")).isEqualTo(1);
    }

    @Test
    void aShowCanBeSoldOutInPairs() {
        showId = read(post("/api/shows", null, """
                {"title": "겨울 공연", "rows": 2, "seatsPerRow": 5, "closesInMinutes": 60, "bookings": [2, 1]}"""), 201, "$.id");

        assertThat(this.<Integer>board("$.show.maxParty")).isEqualTo(4);
        assertThat(this.<List<String>>board("$.seats[*].userId")).containsExactly(
                "buyer-A1", "buyer-A1", "buyer-A3", "buyer-A4", "buyer-A4",
                "buyer-B1", "buyer-B1", "buyer-B3", "buyer-B4", "buyer-B4");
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
                        INSERT INTO waitings (show_id, user_id, party_size, status, joined_at)
                        SELECT :showId, 'person-' || n, 1, 'WAITING', now() FROM generate_series(1, 1200) n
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
        assertThat(post("/api/shows", null, """
                {"title": "겨울 공연", "rows": 1, "seatsPerRow": 2, "closesInMinutes": 60, "bookings": [5]}""")).hasStatus(400);
        assertThat(postJoin(showId, "kim", "1", 0)).hasStatus(400);
        // 이름을 잘못 적은 인원을 못 본 척하면 둘이 온 사람이 혼자 줄을 선다.
        assertThat(postJoin(showId, "kim", "1", "{\"people\": 2}")).hasStatus(400);
        assertThat(postJoin(showId, "kim", "1", "{}")).hasStatus(400);
    }

    @Test
    void aRefusedRequestSaysWhichValueIsWrong() {
        // 헤더의 글자는 한 바이트가 한 글자로 읽힌다. "김"을 그대로 보내면 이렇게 도착한다.
        String garbled = new String("김지원".getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);

        assertThat(this.<String>read(postJoin(showId, garbled, "1"), 400, "$.detail")).startsWith("X-User-Id: ");
        assertThat(this.<String>read(post("/api/shows", null, """
                {"title": "겨울 공연", "rows": 0, "seatsPerRow": 2, "closesInMinutes": 60}"""), 400, "$.detail"))
                .startsWith("rows: ");
        assertThat(this.<String>read(postJoin(showId, "kim", "1", 0), 400, "$.detail")).startsWith("partySize: ");
        assertThat(this.<String>read(postJoin(showId, "kim", "1", "{\"people\": 2}"), 400, "$.detail"))
                .startsWith("partySize: ");
        assertThat(this.<String>read(post("/api/shows", null, "{}"), 400, "$.detail"))
                .contains("title: ", "rows: ", "seatsPerRow: ", "closesInMinutes: ");
    }

    private int join(String userId) {
        return read(postJoin(showId, userId, UUID.randomUUID().toString()), 200, "$.waitingId");
    }

    private MvcTestResult postJoin(int showId, String userId, String key) {
        return postJoin(showId, userId, key, null);
    }

    private MvcTestResult postJoin(int showId, String userId, String key, int partySize) {
        return postJoin(showId, userId, key, "{\"partySize\": " + partySize + "}");
    }

    private MvcTestResult postJoin(int showId, String userId, String key, String json) {
        var request = mvc.post().uri("/api/shows/{id}/waitings", showId);
        if (userId != null) {
            request.header("X-User-Id", userId);
        }
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        if (json != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(json);
        }
        return request.exchange();
    }

    private int offerOf(int waitingId, String userId) {
        return place(waitingId, userId, "$.offer.assignmentId");
    }

    /** 받아 둔 제안에 답하고, 답에 적힌 좌석을 확인한다. */
    private int answer(int waitingId, String userId, String how, String... seats) {
        int offer = offerOf(waitingId, userId);
        assertThat(this.<List<String>>read(post("/api/assignments/" + offer + "/" + how, userId, null), 200, "$.seats"))
                .containsExactly(seats);
        return offer;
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
