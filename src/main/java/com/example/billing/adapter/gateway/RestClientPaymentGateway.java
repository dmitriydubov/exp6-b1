package com.example.billing.adapter.gateway;

import com.example.billing.application.ChargeReply;
import com.example.billing.application.ChargeRequest;
import com.example.billing.application.GatewayLookup;
import com.example.billing.application.GatewayResult;
import com.example.billing.application.PaymentGateway;
import com.example.billing.application.RefundReply;
import com.example.billing.application.RefundRequest;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * HTTP client of the payment gateway on {@link RestClient} over the JDK {@link HttpClient} with connect and read
 * timeouts. Responses are classified inside {@code exchange(...)}, so status handlers of {@code retrieve()} never run;
 * transport failures arrive as {@link RestClientException} and are transient. A payment or refund is never closed
 * without an explicit, readable answer of the gateway.
 */
public class RestClientPaymentGateway implements PaymentGateway {

    private static final int MAX_REFERENCE_LENGTH = 200;
    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    private final RestClient client;
    private final JsonMapper json;
    private final String currency;

    public RestClientPaymentGateway(GatewayClientSettings settings, JsonMapper json) {
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(settings.connectTimeout())
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(settings.readTimeout());
        this.client = RestClient.builder()
                .baseUrl(settings.baseUrl())
                .requestFactory(requestFactory)
                .build();
        this.json = json;
        this.currency = settings.currency();
    }

    @Override
    public GatewayResult<ChargeReply> charge(ChargeRequest request) {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("merchantReference", request.paymentId());
        body.put("amount", request.amount().toString());
        body.put("currency", currency);
        body.put("description", "Invoice " + request.invoiceId());
        return post("/v1/charges", request.paymentId(), body, this::readCharge);
    }

    @Override
    public GatewayResult<RefundReply> refund(RefundRequest request) {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("chargeId", request.chargeId());
        body.put("merchantReference", request.refundId());
        body.put("amount", request.amount().toString());
        return post("/v1/refunds", request.refundId(), body, this::readRefund);
    }

    @Override
    public GatewayLookup<ChargeReply> findCharge(String paymentId) {
        return lookup("/v1/charges", paymentId, this::readCharge);
    }

    @Override
    public GatewayLookup<RefundReply> findRefund(String refundId) {
        return lookup("/v1/refunds", refundId, this::readRefund);
    }

    private <T> GatewayResult<T> post(
            String path,
            String idempotencyKey,
            Map<String, String> body,
            Function<JsonNode, Optional<T>> reader
    ) {
        try {
            return client.post()
                    .uri(path)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(IDEMPOTENCY_KEY, idempotencyKey)
                    .body(json.writeValueAsBytes(body))
                    .exchange((req, resp) -> classifyPost(resp, reader));
        } catch (RestClientException ex) {
            return new GatewayResult.Transient<>("transport: " + ex.getClass().getSimpleName());
        }
    }

    private <T> GatewayLookup<T> lookup(String path, String merchantReference, Function<JsonNode, Optional<T>> reader) {
        try {
            return client.get()
                    .uri(uri -> uri.path(path).queryParam("merchantReference", merchantReference).build())
                    .exchange((req, resp) -> classifyLookup(resp, reader));
        } catch (RestClientException ex) {
            return new GatewayLookup.Unavailable<>("transport: " + ex.getClass().getSimpleName());
        }
    }

    private <T> GatewayResult<T> classifyPost(ClientHttpResponse response, Function<JsonNode, Optional<T>> reader)
            throws IOException {
        int status = response.getStatusCode().value();
        if (status == 201) {
            return readBody(response, reader)
                    .<GatewayResult<T>>map(GatewayResult.Completed::new)
                    .orElseGet(() -> new GatewayResult.Transient<>("unreadable 201 body"));
        }
        if (status == 400 || status == 409 || status == 422) {
            return new GatewayResult.Rejected<>(status);
        }
        return new GatewayResult.Transient<>("HTTP " + status);
    }

    private <T> GatewayLookup<T> classifyLookup(ClientHttpResponse response, Function<JsonNode, Optional<T>> reader)
            throws IOException {
        int status = response.getStatusCode().value();
        if (status == 200) {
            return readBody(response, reader)
                    .<GatewayLookup<T>>map(GatewayLookup.Found::new)
                    .orElseGet(() -> new GatewayLookup.Unavailable<>("unreadable 200 body"));
        }
        if (status == 404) {
            return new GatewayLookup.NotFound<>();
        }
        return new GatewayLookup.Unavailable<>("HTTP " + status);
    }

    private <T> Optional<T> readBody(ClientHttpResponse response, Function<JsonNode, Optional<T>> reader)
            throws IOException {
        try (InputStream body = response.getBody()) {
            JsonNode node = json.readTree(body.readAllBytes());
            return node != null && node.isObject() ? reader.apply(node) : Optional.empty();
        } catch (JacksonException ex) {
            return Optional.empty();
        }
    }

    private Optional<ChargeReply> readCharge(JsonNode node) {
        Optional<String> chargeId = reference(node, "chargeId");
        Optional<ChargeReply.Status> status = status(node, ChargeReply.Status.class);
        JsonNode declineCode = node.get("declineCode");
        boolean declineAbsent = declineCode == null || declineCode.isNull();
        boolean declineReadable = declineAbsent
                || declineCode.isString() && declineCode.stringValue().length() <= MAX_REFERENCE_LENGTH;
        if (chargeId.isEmpty() || status.isEmpty() || !declineReadable) {
            return Optional.empty();
        }
        return Optional.of(new ChargeReply(chargeId.get(), status.get(), declineAbsent ? null : declineCode.stringValue()));
    }

    private Optional<RefundReply> readRefund(JsonNode node) {
        Optional<String> refundId = reference(node, "refundId");
        Optional<RefundReply.Status> status = status(node, RefundReply.Status.class);
        if (refundId.isEmpty() || status.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new RefundReply(refundId.get(), status.get()));
    }

    private static Optional<String> reference(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isString()) {
            return Optional.empty();
        }
        String text = value.stringValue();
        return text.isBlank() || text.length() > MAX_REFERENCE_LENGTH ? Optional.empty() : Optional.of(text);
    }

    private static <E extends Enum<E>> Optional<E> status(JsonNode node, Class<E> type) {
        JsonNode value = node.get("status");
        if (value == null || !value.isString()) {
            return Optional.empty();
        }
        for (E constant : type.getEnumConstants()) {
            if (constant.name().equals(value.stringValue())) {
                return Optional.of(constant);
            }
        }
        return Optional.empty();
    }
}
