package com.example.billing;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.testsupport.SourceFiles;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DocumentationTest {

    @Test
    @DisplayName("AC-43: README и docs/operations.md описывают эндпоинты, коды, инварианты, свойства, Flyway, таблицы и события")
    void documentsPaymentsFeature() {
        String readme = SourceFiles.text(Path.of("README.md"));
        String operations = SourceFiles.text(Path.of("docs/operations.md"));

        assertMentions("README.md", readme, List.of(
                "| `POST /api/invoices/{invoiceId}/payments` |",
                "| `GET /api/invoices/{invoiceId}/payments` |",
                "| `GET /api/payments/{paymentId}` |",
                "| `POST /api/payments/{paymentId}/refunds` |",
                "| `GET /api/payments/{paymentId}/refunds` |",
                "| `POST /api/payments/reconcile` |",
                "| `POST /api/payment-gateway/webhooks` |",
                "`422 INVOICE_NOT_OPEN`; `409 PAYMENT_IN_PROGRESS` при платеже `PENDING` |",
                "`401 INVALID_SIGNATURE`", "`401 STALE_SIGNATURE`", "`409 PAYMENT_IN_PROGRESS`",
                "`422 PAYMENT_NOT_REFUNDABLE`", "`422 REFUND_EXCEEDS_PAYMENT`", "CONCURRENT_MODIFICATION",
                "Платёж всегда на полный `total`", "Вебхук", "outbox", "Частичный возврат", "Сверка"));
        for (String row : List.of("| `POST /api/invoices/{invoiceId}/pay` |", "| `POST /api/invoices/{invoiceId}/void` |")) {
            String line = readme.lines().filter(l -> l.startsWith(row)).findFirst().orElseThrow();
            assertTrue(line.contains("`409 PAYMENT_IN_PROGRESS`"), line);
        }

        assertMentions("docs/operations.md", operations, List.of(
                "`billing.gateway.base-url`", "`billing.gateway.connect-timeout`", "`billing.gateway.read-timeout`",
                "`billing.gateway.max-attempts`", "`billing.gateway.initial-backoff`", "`billing.gateway.currency`",
                "`billing.gateway.webhook-secret`", "`billing.gateway.signature-tolerance`",
                "`billing.payments.stuck-after`", "`billing.payments.reconcile-interval`",
                "`billing.outbox.publish-interval`", "`BILLING_GATEWAY_WEBHOOK_SECRET`",
                "| `spring.sql.init.mode` | `never` |", "Flyway", "`V1__baseline.sql`", "`V2__payments.sql`",
                "| `payments` |", "| `refunds` |", "| `outbox_events` |", "| `payment_gateway_events` |",
                "| `INVOICE_PAID` |", "| `PAYMENT_FAILED` |", "| `PAYMENT_REFUNDED` |",
                "| `PAYMENT` | `PAYMENT_SUCCEEDED` |", "| `PAYMENT` | `PAYMENT_REFUNDED` |",
                "| `INVOICE` | `INVOICE_PAID` | Оплата счёта платежом через шлюз"));
    }

    private static void assertMentions(String file, String text, List<String> fragments) {
        for (String fragment : fragments) {
            assertTrue(text.contains(fragment), file + " must mention " + fragment);
        }
    }
}
