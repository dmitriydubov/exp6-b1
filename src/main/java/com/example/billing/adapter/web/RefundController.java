package com.example.billing.adapter.web;

import com.example.billing.adapter.web.PaymentApiViews.RefundRequest;
import com.example.billing.adapter.web.PaymentApiViews.RefundView;
import com.example.billing.application.CreateRefundCommand;
import com.example.billing.application.RefundService;
import com.example.billing.application.RefundWriteResult;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * HTTP endpoints for partial refunds of gateway payments.
 */
@RestController
@RequestMapping("/api/payments/{paymentId}/refunds")
public class RefundController {

    private final RefundService refunds;

    public RefundController(RefundService refunds) {
        this.refunds = refunds;
    }

    @PostMapping
    public ResponseEntity<RefundView> refund(
            @PathVariable("paymentId") String paymentId,
            @RequestBody RefundRequest req
    ) {
        RefundWriteResult result = refunds.refund(new CreateRefundCommand(paymentId, req.idempotencyKey(), req.amount()));
        return ResponseEntity.status(PaymentViewMapper.writeStatus(result.refund().status(), result.replayed()))
                .body(PaymentViewMapper.toRefundView(result.refund(), result.replayed()));
    }

    @GetMapping
    public List<RefundView> list(@PathVariable("paymentId") String paymentId) {
        return refunds.listByPayment(paymentId).stream()
                .map(refund -> PaymentViewMapper.toRefundView(refund, false))
                .toList();
    }
}
