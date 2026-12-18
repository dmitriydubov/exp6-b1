package com.example.billing.integration;

import com.example.billing.application.PaymentGateway;
import com.example.billing.testsupport.MutableClock;
import com.example.billing.testsupport.RecordingPaymentGateway;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * Test beans of the payment integration contexts: a clock the test moves and a gateway port wrapper that records
 * every call and whether a database transaction was active during it.
 */
@TestConfiguration(proxyBeanMethods = false)
public class PaymentTestBeans {

    @Bean
    @Primary
    public MutableClock testClock() {
        return new MutableClock(PaymentIntegrationSupport.T0);
    }

    @Bean
    @Primary
    public RecordingPaymentGateway recordingPaymentGateway(@Qualifier("paymentGateway") PaymentGateway delegate) {
        return new RecordingPaymentGateway(delegate);
    }
}
