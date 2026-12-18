package com.example.billing.adapter.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.example.billing.adapter.web.ApiViews.ErrorView;
import com.example.billing.application.BillingException;
import java.lang.reflect.Method;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.method.annotation.ExceptionHandlerMethodResolver;

class PaymentErrorMappingTest {

    private final ApiExceptionHandler handler = new ApiExceptionHandler();
    private final ExceptionHandlerMethodResolver resolver = new ExceptionHandlerMethodResolver(ApiExceptionHandler.class);

    @Test
    @Tag("risk-infra-errors")
    @Tag("risk-contract")
    @DisplayName("AC-42: временные ошибки БД → 409 CONCURRENT_MODIFICATION transaction, прочие RuntimeException не ловятся")
    void transientDatabaseErrorsBecomeConflict() {
        for (RuntimeException ex : new RuntimeException[] {
                new CannotAcquireLockException("lock"),
                new QueryTimeoutException("timeout"),
                new ConcurrencyFailureException("conflict")}) {
            Method method = resolver.resolveMethod(ex);
            assertNotNull(method, ex.getClass().getSimpleName());
            assertEquals("handleTransientDataAccess", method.getName());
            ResponseEntity<ErrorView> response = handler.handleTransientDataAccess(
                    (org.springframework.dao.TransientDataAccessException) ex);
            assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
            assertEquals(new ErrorView("CONCURRENT_MODIFICATION", "transaction"), response.getBody());
        }
        assertNull(resolver.resolveMethod(new RuntimeException("control")));
        assertNull(resolver.resolveMethod(new IllegalStateException("control")));
        assertNull(resolver.resolveMethod(new DataIntegrityViolationException("not transient")));
    }

    @Test
    @Tag("risk-contract")
    @DisplayName("AC-14: отказ подписи — 401 с прежним телом {error, detail}")
    void unauthorizedKeepsErrorShape() {
        ResponseEntity<ErrorView> stale = handler.handleBilling(BillingException.unauthorized("STALE_SIGNATURE", "t"));
        assertEquals(HttpStatus.UNAUTHORIZED, stale.getStatusCode());
        assertEquals(new ErrorView("STALE_SIGNATURE", "t"), stale.getBody());
    }
}
