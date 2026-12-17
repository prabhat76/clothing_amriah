package com.clothing.ai.payment.service;

import com.clothing.ai.common.exception.BadRequestException;
import com.clothing.ai.config.AppProperties;
import com.clothing.ai.order.repository.OrderRepository;
import com.clothing.ai.payment.repository.PaymentRepository;
import com.paypal.core.PayPalHttpClient;
import com.paypal.core.PayPalEnvironment;
import com.paypal.http.HttpRequest;
import com.paypal.http.HttpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PaymentServicePayPalWebhookTest {

    private PaymentService service;

    @BeforeEach
    void setUp() {
        AppProperties properties = new AppProperties();
        AppProperties.Payment.Paypal paypal = properties.getPayment().getPaypal();
        paypal.setClientId("sandbox-client-id");
        paypal.setClientSecret("sandbox-client-secret");
        paypal.setWebhookId("sandbox-webhook-id");

        PayPalHttpClient paypalClient = new PayPalHttpClient(
                new PayPalEnvironment.Sandbox("sandbox-client-id", "sandbox-client-secret")) {
            @Override
            @SuppressWarnings("unchecked")
            public <T> HttpResponse<T> execute(HttpRequest<T> request) throws IOException {
                assertEquals("/v1/notifications/verify-webhook-signature", request.path());
                assertEquals("POST", request.verb());
                assertEquals("sandbox-webhook-id",
                        ((Map<?, ?>) request.requestBody()).get("webhook_id"));
                return (HttpResponse<T>) (HttpResponse<?>) response(Map.of("verification_status", "FAILURE"));
            }
        };
        service = new PaymentService(
                unusedRepository(PaymentRepository.class),
                unusedRepository(OrderRepository.class),
                properties) {
            @Override
            PayPalHttpClient buildPayPalClient(AppProperties.Payment.Paypal config) {
                return paypalClient;
            }
        };
    }

    @Test
    void rejectsWebhookWhenPayPalSignatureVerificationFails() {
        assertThrows(BadRequestException.class, () -> service.handlePayPalWebhook(
                "{\"event_type\":\"PAYMENT.CAPTURE.COMPLETED\",\"resource\":{\"id\":\"capture-123\"}}",
                "transmission-id", "2026-01-01T00:00:00Z", "https://example.test/cert",
                "SHA256withRSA", "invalid-signature"));
    }

    private static <T> HttpResponse<T> response(T result) {
        return new TestHttpResponse<>(result);
    }

    @SuppressWarnings("unchecked")
    private static <T> T unusedRepository(Class<T> repositoryType) {
        return (T) Proxy.newProxyInstance(
                repositoryType.getClassLoader(),
                new Class<?>[]{repositoryType},
                (proxy, method, args) -> {
                    throw new AssertionError("Repository should not be used before webhook verification");
                });
    }

    private static final class TestHttpResponse<T> extends HttpResponse<T> {
        private TestHttpResponse(T result) {
            super(null, 200, result);
        }
    }
}
