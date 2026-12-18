package com.example.billing.adapter.gateway;

import static com.example.billing.testsupport.GatewayStub.CHARGE;
import static com.example.billing.testsupport.GatewayStub.CHARGE_STATUS;
import static com.example.billing.testsupport.GatewayStub.REFUND;
import static com.example.billing.testsupport.GatewayStub.REFUND_STATUS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.application.ChargeReply;
import com.example.billing.application.ChargeRequest;
import com.example.billing.application.GatewayLookup;
import com.example.billing.application.GatewayResult;
import com.example.billing.application.RefundReply;
import com.example.billing.application.RefundRequest;
import com.example.billing.domain.Money;
import com.example.billing.testsupport.GatewayStub;
import com.example.billing.testsupport.GatewayStub.Reply;
import java.time.Duration;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

@Tag("risk-infra-errors")
class RestClientPaymentGatewayTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final GatewayStub STUB = GatewayStub.start();
    private static final ChargeRequest CHARGE_REQUEST = new ChargeRequest("pay-id-1", "inv-1", Money.parse("120.50"));

    private final RestClientPaymentGateway gateway = client(STUB.baseUrl(), "USD");

    @BeforeEach
    void reset() {
        STUB.reset();
    }

    @AfterAll
    static void stop() {
        STUB.close();
    }

    @Test
    @DisplayName("AC-2: валюта списания — из billing.gateway.currency; заголовки и тело списания по ТЗ")
    void chargeCarriesConfiguredCurrency() {
        GatewayResult<ChargeReply> result = client(STUB.baseUrl(), "EUR").charge(CHARGE_REQUEST);

        assertEquals(new GatewayResult.Completed<>(new ChargeReply("ch_1", ChargeReply.Status.SUCCEEDED, null)), result);
        GatewayStub.Request sent = STUB.requests(CHARGE).get(0);
        assertTrue(sent.header("Content-Type").startsWith("application/json"));
        assertEquals("pay-id-1", sent.header("Idempotency-Key"));
        assertEquals(JSON.readTree("{\"merchantReference\":\"pay-id-1\",\"amount\":\"120.50\",\"currency\":\"EUR\","
                + "\"description\":\"Invoice inv-1\"}"), JSON.readTree(sent.body()));
    }

    static Stream<Arguments> decidedCharges() {
        return Stream.of(
                Arguments.of("{\"chargeId\":\"ch_1\",\"status\":\"SUCCEEDED\",\"declineCode\":null}",
                        new ChargeReply("ch_1", ChargeReply.Status.SUCCEEDED, null)),
                Arguments.of("{\"chargeId\":\"ch_2\",\"status\":\"PENDING\"}",
                        new ChargeReply("ch_2", ChargeReply.Status.PENDING, null)),
                Arguments.of("{\"chargeId\":\"ch_3\",\"status\":\"DECLINED\",\"declineCode\":\"insufficient_funds\",\"x\":1}",
                        new ChargeReply("ch_3", ChargeReply.Status.DECLINED, "insufficient_funds"))
        );
    }

    @ParameterizedTest(name = "AC-38: 201 {0} → итог")
    @MethodSource("decidedCharges")
    @DisplayName("AC-38: 201 с известным статусом — итог списания")
    void readsDecidedCharge(String body, ChargeReply expected) {
        STUB.script(CHARGE, Reply.of(201, body));
        assertEquals(new GatewayResult.Completed<>(expected), gateway.charge(CHARGE_REQUEST));
    }

    @ParameterizedTest(name = "AC-38: POST → {0} — отказ без повторов")
    @ValueSource(ints = {400, 409, 422})
    @DisplayName("AC-38: 400, 409, 422 — отказ")
    void classifiesRejection(int status) {
        STUB.script(CHARGE, Reply.of(status, "{\"error\":\"bad\"}"));
        assertEquals(new GatewayResult.Rejected<ChargeReply>(status), gateway.charge(CHARGE_REQUEST));
        STUB.script(REFUND, Reply.of(status, ""));
        assertEquals(new GatewayResult.Rejected<RefundReply>(status),
                gateway.refund(new RefundRequest("ref-id", "ch_1", Money.parse("30.00"))));
    }

    @ParameterizedTest(name = "AC-38: POST → {0} — временная ошибка")
    @ValueSource(ints = {429, 500, 502, 503, 504, 200, 202, 301, 401, 403, 404})
    @Tag("risk-storage")
    @DisplayName("AC-38: 429, 5xx и прочие коды на POST — временная ошибка")
    void classifiesTransientStatus(int status) {
        STUB.script(CHARGE, Reply.of(status, GatewayStub.CHARGE_SUCCEEDED));
        assertInstanceOf(GatewayResult.Transient.class, gateway.charge(CHARGE_REQUEST));
        assertEquals(1, STUB.requests(CHARGE).size());
    }

    @ParameterizedTest(name = "AC-38: 201 с телом {0} — временная ошибка")
    @ValueSource(strings = {"not json", "[]", "", "{\"chargeId\":\"ch_1\",\"status\":\"REFUNDED\"}",
            "{\"chargeId\":\"\",\"status\":\"SUCCEEDED\"}", "{\"status\":\"SUCCEEDED\"}",
            "{\"chargeId\":7,\"status\":\"SUCCEEDED\"}", "{\"chargeId\":\"ch_1\",\"status\":\"succeeded\"}"})
    @Tag("risk-storage")
    @DisplayName("AC-38: 201 с нечитаемым телом — временная ошибка")
    void unreadableCreatedBodyIsTransient(String body) {
        STUB.script(CHARGE, Reply.of(201, body));
        assertInstanceOf(GatewayResult.Transient.class, gateway.charge(CHARGE_REQUEST));
    }

    @Test
    @Tag("risk-storage")
    @DisplayName("AC-38: chargeId из 201 символа и declineCode длиннее 200 — временная ошибка, 200 символов — итог")
    void oversizedReferencesAreTransient() {
        STUB.script(CHARGE, Reply.of(201, "{\"chargeId\":\"" + "c".repeat(201) + "\",\"status\":\"SUCCEEDED\"}"));
        assertInstanceOf(GatewayResult.Transient.class, gateway.charge(CHARGE_REQUEST));
        STUB.script(CHARGE, Reply.of(201, "{\"chargeId\":\"ch\",\"status\":\"DECLINED\",\"declineCode\":\""
                + "d".repeat(201) + "\"}"));
        assertInstanceOf(GatewayResult.Transient.class, gateway.charge(CHARGE_REQUEST));
        STUB.script(CHARGE, Reply.of(201, "{\"chargeId\":\"" + "c".repeat(200) + "\",\"status\":\"SUCCEEDED\"}"));
        assertInstanceOf(GatewayResult.Completed.class, gateway.charge(CHARGE_REQUEST));
        STUB.script(REFUND, Reply.of(201, "{\"refundId\":\"\",\"status\":\"SUCCEEDED\"}"));
        assertInstanceOf(GatewayResult.Transient.class,
                gateway.refund(new RefundRequest("ref-id", "ch_1", Money.parse("30.00"))));
    }

    @Test
    @DisplayName("AC-38: таймаут ответа и отказ соединения — временная ошибка")
    void timeoutAndRefusedConnectionAreTransient() {
        STUB.script(CHARGE, Reply.of(201, GatewayStub.CHARGE_SUCCEEDED).delayed(Duration.ofSeconds(1)));
        long started = System.nanoTime();
        assertInstanceOf(GatewayResult.Transient.class, gateway.charge(CHARGE_REQUEST));
        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
        assertTrue(elapsed.compareTo(Duration.ofMillis(900)) < 0, "read timeout PT0.3S, took " + elapsed);

        RestClientPaymentGateway closed = client(GatewayStub.closedPortUrl(), "USD");
        assertInstanceOf(GatewayResult.Transient.class, closed.charge(CHARGE_REQUEST));
        assertInstanceOf(GatewayLookup.Unavailable.class, closed.findCharge("pay-id-1"));
    }

    @Test
    @DisplayName("AC-38: возврат — заголовки, тело, итоги SUCCEEDED и FAILED")
    void refundRequestAndReplies() {
        RefundRequest request = new RefundRequest("ref-id-1", "ch_1", Money.parse("30.00"));
        assertEquals(new GatewayResult.Completed<>(new RefundReply("re_1", RefundReply.Status.SUCCEEDED)),
                gateway.refund(request));
        GatewayStub.Request sent = STUB.requests(REFUND).get(0);
        assertEquals("ref-id-1", sent.header("Idempotency-Key"));
        assertEquals(JSON.readTree("{\"chargeId\":\"ch_1\",\"merchantReference\":\"ref-id-1\",\"amount\":\"30.00\"}"),
                JSON.readTree(sent.body()));

        STUB.script(REFUND, Reply.of(201, "{\"refundId\":\"re_2\",\"status\":\"FAILED\"}"));
        assertEquals(new GatewayResult.Completed<>(new RefundReply("re_2", RefundReply.Status.FAILED)),
                gateway.refund(request));
    }

    @Test
    @DisplayName("AC-38: запрос статуса — 200 итог, 404 не создавалось, прочее без изменений и без повтора")
    void classifiesStatusQueries() {
        STUB.script(CHARGE_STATUS, Reply.of(200, "{\"chargeId\":\"ch_7\",\"status\":\"SUCCEEDED\",\"declineCode\":null}"));
        assertEquals(new GatewayLookup.Found<>(new ChargeReply("ch_7", ChargeReply.Status.SUCCEEDED, null)),
                gateway.findCharge("pay-id-1"));
        assertEquals("merchantReference=pay-id-1", STUB.requests(CHARGE_STATUS).get(0).query());

        assertEquals(new GatewayLookup.NotFound<ChargeReply>(), gateway.findCharge("pay-id-1"));
        for (Reply other : new Reply[] {Reply.status(503), Reply.status(500), Reply.status(400), Reply.status(201),
                Reply.of(200, "not json"), Reply.of(200, "{\"chargeId\":\"ch_7\",\"status\":\"UNKNOWN\"}"),
                Reply.of(200, GatewayStub.CHARGE_SUCCEEDED).delayed(Duration.ofSeconds(1))}) {
            STUB.script(CHARGE_STATUS, other);
            assertInstanceOf(GatewayLookup.Unavailable.class, gateway.findCharge("pay-id-1"));
        }
        assertEquals(9, STUB.requests(CHARGE_STATUS).size());

        STUB.script(REFUND_STATUS, Reply.of(200, "{\"refundId\":\"re_7\",\"status\":\"FAILED\"}"));
        assertEquals(new GatewayLookup.Found<>(new RefundReply("re_7", RefundReply.Status.FAILED)),
                gateway.findRefund("ref-id-1"));
        assertEquals(new GatewayLookup.NotFound<RefundReply>(), gateway.findRefund("ref-id-1"));
        STUB.script(REFUND_STATUS, Reply.status(503));
        assertInstanceOf(GatewayLookup.Unavailable.class, gateway.findRefund("ref-id-1"));
        assertEquals(3, STUB.requests(REFUND_STATUS).size());
    }

    private static RestClientPaymentGateway client(String baseUrl, String currency) {
        return new RestClientPaymentGateway(
                new GatewayClientSettings(baseUrl, Duration.ofSeconds(1), Duration.ofMillis(300), currency),
                JsonMapper.builder().build());
    }
}
