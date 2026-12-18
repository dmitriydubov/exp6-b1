package com.example.billing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.testsupport.SourceFiles;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Import-level layering rules of the service, checked over the main sources.
 */
class ArchitectureTest {

    static final Path MAIN = Path.of("src/main/java/com/example/billing");

    @Test
    @DisplayName("AC-40: слои — domain без Spring, Jackson, JDBC и HTTP; RestClient и JSON шлюза — только в адаптере; "
            + "контроллеры и фоновые задачи только вызывают сервисы; шаги записи — отдельный бин")
    void layersDependOnlyInward() {
        Map<String, String> sources = SourceFiles.read(MAIN);

        forPackage(sources, "domain/", (file, text) -> {
            for (String forbidden : List.of("import org.springframework", "import tools.jackson", "import com.fasterxml",
                    "import java.sql", "import javax.sql", "import java.net", "import com.example.billing.application",
                    "import com.example.billing.adapter", "import com.example.billing.config")) {
                assertFalse(text.contains(forbidden), file + " imports " + forbidden);
            }
        });
        forPackage(sources, "application/", (file, text) -> {
            for (String forbidden : List.of("import tools.jackson", "import com.fasterxml", "import java.net",
                    "import org.springframework.web", "import org.springframework.http", "import org.springframework.jdbc",
                    "import org.springframework.dao", "import java.sql", "import com.example.billing.adapter",
                    "import com.example.billing.config")) {
                assertFalse(text.contains(forbidden), file + " imports " + forbidden);
            }
        });
        sources.forEach((file, text) -> {
            if (!file.startsWith("adapter/gateway/")) {
                assertFalse(text.contains("RestClient;") || text.contains("JdkClientHttpRequestFactory"),
                        file + " uses the HTTP client of the gateway");
            }
        });
        forPackage(sources, "adapter/web/", (file, text) -> {
            assertFalse(text.contains("Repository"), file + " talks to storage directly");
            assertFalse(text.contains("JdbcClient"), file + " talks to storage directly");
            assertFalse(text.contains("PaymentGateway"), file + " talks to the gateway directly");
        });
        for (String job : List.of("adapter/scheduling/PaymentReconciliationJob.java", "adapter/outbox/OutboxPublishJob.java")) {
            String text = sources.get(job);
            assertTrue(text.contains("@Scheduled"), job);
            assertFalse(text.contains("Repository") || text.contains("JdbcClient") || text.contains("PaymentGateway"), job);
        }
        for (String orchestrator : List.of("PaymentService", "RefundService", "ReconciliationService", "WebhookService",
                "OutboxRelay")) {
            assertFalse(sources.get("application/" + orchestrator + ".java").contains("@Transactional"),
                    orchestrator + " must not open transactions: it calls the gateway");
        }
        for (String steps : List.of("PaymentRecorder", "RefundRecorder")) {
            String text = sources.get("application/" + steps + ".java");
            assertEquals(steps.equals("PaymentRecorder") ? 3 : 2, count(text, "@Transactional\n    public "), steps);
            assertFalse(text.contains("PaymentGateway"), steps + " must not call the gateway");
        }
    }

    private static void forPackage(Map<String, String> sources, String prefix,
            java.util.function.BiConsumer<String, String> check) {
        sources.forEach((file, text) -> {
            if (file.startsWith(prefix)) {
                check.accept(file, text);
            }
        });
    }

    private static int count(String text, String needle) {
        int count = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + 1)) {
            count++;
        }
        return count;
    }
}
