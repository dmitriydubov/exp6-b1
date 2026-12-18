package com.example.billing.config;

import com.example.billing.adapter.gateway.GatewayClientSettings;
import com.example.billing.adapter.gateway.JacksonGatewayEventParser;
import com.example.billing.adapter.gateway.RestClientPaymentGateway;
import com.example.billing.adapter.outbox.LoggingEventPublisher;
import com.example.billing.adapter.outbox.OutboxPublishJob;
import com.example.billing.adapter.persistence.JdbcGatewayEventRepository;
import com.example.billing.adapter.persistence.JdbcOutboxRepository;
import com.example.billing.adapter.persistence.JdbcPaymentRepository;
import com.example.billing.adapter.persistence.JdbcRefundRepository;
import com.example.billing.adapter.scheduling.PaymentReconciliationJob;
import com.example.billing.application.AuditService;
import com.example.billing.application.EventPublisher;
import com.example.billing.application.GatewayEventParser;
import com.example.billing.application.GatewayEventRepository;
import com.example.billing.application.GatewayRetrier;
import com.example.billing.application.IdGenerator;
import com.example.billing.application.InvoiceRepository;
import com.example.billing.application.OutboxRelay;
import com.example.billing.application.OutboxRepository;
import com.example.billing.application.OutboxService;
import com.example.billing.application.PaymentGateway;
import com.example.billing.application.PaymentRecorder;
import com.example.billing.application.PaymentRepository;
import com.example.billing.application.PaymentService;
import com.example.billing.application.ReconciliationService;
import com.example.billing.application.ReconciliationSettings;
import com.example.billing.application.RefundRecorder;
import com.example.billing.application.RefundRepository;
import com.example.billing.application.RefundService;
import com.example.billing.application.RetrySettings;
import com.example.billing.application.Sleeper;
import com.example.billing.application.WebhookService;
import com.example.billing.application.WebhookSettings;
import com.example.billing.application.WebhookSignatureVerifier;
import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import tools.jackson.databind.json.JsonMapper;

/**
 * Wires gateway payments: repositories, the gateway client, transactional steps, orchestrating services, the outbox,
 * and the background reconciliation and publication jobs.
 */
@Configuration
@EnableScheduling
@EnableConfigurationProperties({GatewayProperties.class, PaymentProperties.class, OutboxProperties.class})
public class PaymentConfiguration {

    private final IdGenerator ids;
    private final Clock clock;

    public PaymentConfiguration(IdGenerator ids, Clock clock) {
        this.ids = ids;
        this.clock = clock;
    }

    @Bean
    public PaymentRepository paymentRepository(JdbcClient jdbc) {
        return new JdbcPaymentRepository(jdbc);
    }

    @Bean
    public RefundRepository refundRepository(JdbcClient jdbc) {
        return new JdbcRefundRepository(jdbc);
    }

    @Bean
    public OutboxRepository outboxRepository(JdbcClient jdbc) {
        return new JdbcOutboxRepository(jdbc);
    }

    @Bean
    public GatewayEventRepository gatewayEventRepository(JdbcClient jdbc) {
        return new JdbcGatewayEventRepository(jdbc);
    }

    @Bean
    public PaymentGateway paymentGateway(GatewayProperties gateway) {
        GatewayClientSettings settings = new GatewayClientSettings(
                gateway.baseUrl(), gateway.connectTimeout(), gateway.readTimeout(), gateway.currency());
        return new RestClientPaymentGateway(settings, JsonMapper.builder().build());
    }

    @Bean
    public GatewayEventParser gatewayEventParser() {
        return new JacksonGatewayEventParser(JsonMapper.builder().build());
    }

    @Bean
    public Sleeper gatewayRetrySleeper() {
        return Thread::sleep;
    }

    @Bean
    public EventPublisher eventPublisher() {
        return new LoggingEventPublisher();
    }

    @Bean
    public GatewayRetrier gatewayRetrier(GatewayProperties gateway, Sleeper sleeper) {
        return new GatewayRetrier(new RetrySettings(gateway.maxAttempts(), gateway.initialBackoff()), sleeper);
    }

    @Bean
    public OutboxService outboxService(OutboxRepository outbox) {
        return new OutboxService(outbox, ids, clock);
    }

    @Bean
    public PaymentRecorder paymentRecorder(
            InvoiceRepository invoices,
            PaymentRepository payments,
            GatewayEventRepository gatewayEvents,
            OutboxService outbox,
            AuditService audit
    ) {
        return new PaymentRecorder(invoices, payments, gatewayEvents, outbox, audit, ids, clock);
    }

    @Bean
    public RefundRecorder refundRecorder(
            PaymentRepository payments,
            RefundRepository refunds,
            OutboxService outbox,
            AuditService audit
    ) {
        return new RefundRecorder(payments, refunds, outbox, audit, ids, clock);
    }

    @Bean
    public PaymentService paymentService(
            PaymentRecorder recorder,
            PaymentRepository payments,
            InvoiceRepository invoices,
            PaymentGateway gateway,
            GatewayRetrier retrier
    ) {
        return new PaymentService(recorder, payments, invoices, gateway, retrier);
    }

    @Bean
    public RefundService refundService(
            RefundRecorder recorder,
            PaymentService payments,
            RefundRepository refunds,
            PaymentGateway gateway,
            GatewayRetrier retrier
    ) {
        return new RefundService(recorder, payments, refunds, gateway, retrier);
    }

    @Bean
    public ReconciliationService reconciliationService(
            PaymentRepository payments,
            RefundRepository refunds,
            PaymentRecorder paymentRecorder,
            RefundRecorder refundRecorder,
            PaymentGateway gateway,
            PaymentProperties properties
    ) {
        return new ReconciliationService(payments, refunds, paymentRecorder, refundRecorder, gateway,
                new ReconciliationSettings(properties.stuckAfter()), clock);
    }

    @Bean
    public WebhookService webhookService(GatewayProperties gateway, GatewayEventParser parser, PaymentRecorder recorder) {
        WebhookSettings settings = new WebhookSettings(gateway.webhookSecret(), gateway.signatureTolerance());
        return new WebhookService(new WebhookSignatureVerifier(settings, clock), parser, recorder, clock);
    }

    @Bean
    public OutboxRelay outboxRelay(OutboxService outbox, EventPublisher publisher) {
        return new OutboxRelay(outbox, publisher);
    }

    @Bean
    public PaymentReconciliationJob paymentReconciliationJob(ReconciliationService reconciliation) {
        return new PaymentReconciliationJob(reconciliation);
    }

    @Bean
    public OutboxPublishJob outboxPublishJob(OutboxRelay relay) {
        return new OutboxPublishJob(relay);
    }
}
