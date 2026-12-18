package com.example.billing.adapter.web;

import com.example.billing.adapter.web.PaymentApiViews.PaymentRequest;
import com.example.billing.adapter.web.PaymentApiViews.PaymentView;
import com.example.billing.application.CreatePaymentCommand;
import com.example.billing.application.PaymentService;
import com.example.billing.application.PaymentWriteResult;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * HTTP endpoints for paying invoices through the payment gateway and reading payments.
 */
@RestController
@RequestMapping("/api")
public class PaymentController {

    private final PaymentService payments;

    public PaymentController(PaymentService payments) {
        this.payments = payments;
    }

    @PostMapping("/invoices/{invoiceId}/payments")
    public ResponseEntity<PaymentView> pay(
            @PathVariable("invoiceId") String invoiceId,
            @RequestBody PaymentRequest req
    ) {
        PaymentWriteResult result = payments.pay(new CreatePaymentCommand(invoiceId, req.idempotencyKey()));
        return ResponseEntity.status(PaymentViewMapper.writeStatus(result.payment().status(), result.replayed()))
                .body(PaymentViewMapper.toPaymentView(result.payment(), result.replayed()));
    }

    @GetMapping("/invoices/{invoiceId}/payments")
    public List<PaymentView> listByInvoice(@PathVariable("invoiceId") String invoiceId) {
        return payments.listByInvoice(invoiceId).stream()
                .map(payment -> PaymentViewMapper.toPaymentView(payment, false))
                .toList();
    }

    @GetMapping("/payments/{paymentId}")
    public PaymentView get(@PathVariable("paymentId") String paymentId) {
        return PaymentViewMapper.toPaymentView(payments.getById(paymentId), false);
    }
}
