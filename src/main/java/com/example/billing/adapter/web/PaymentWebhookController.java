package com.example.billing.adapter.web;

import com.example.billing.adapter.web.PaymentApiViews.WebhookAckView;
import com.example.billing.application.WebhookResult;
import com.example.billing.application.WebhookService;
import com.example.billing.application.WebhookSignatureVerifier;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * HTTP endpoint for charge notifications of the payment gateway. The body is taken as raw bytes with any content type,
 * so the signature is verified before anything is parsed.
 */
@RestController
public class PaymentWebhookController {

    private final WebhookService webhooks;

    public PaymentWebhookController(WebhookService webhooks) {
        this.webhooks = webhooks;
    }

    @PostMapping("/api/payment-gateway/webhooks")
    public WebhookAckView receive(
            @RequestHeader(name = WebhookSignatureVerifier.HEADER, required = false) String signature,
            @RequestBody(required = false) byte[] body
    ) {
        WebhookResult result = webhooks.handle(signature, body == null ? new byte[0] : body);
        return new WebhookAckView(result.eventId(), result.outcome().name());
    }
}
