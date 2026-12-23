package com.elepay.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.elepay.common.ApiException;
import com.elepay.common.Idempotency;
import com.elepay.merchant.MerchantAccess;
import com.elepay.rails.NameVerifications;
import com.elepay.rails.RailTransactions;
import com.elepay.wallet.CustomerDirectory;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class PublicCheckoutsRateLimitTest {

    private PublicCheckouts createController(int maxAttemptsPerWindow) {
        CheckoutService checkouts = mock(CheckoutService.class);
        when(checkouts.startRailPayment(anyString(), anyString(), any(), any(), any(), anyString()))
                .thenReturn(new CheckoutService.PaymentResult("CHK123", "processing", "bank", 1000, 0, 1000, null, null, null, null));
        when(checkouts.status("CHK123"))
                .thenReturn(new CheckoutService.PaymentResult("CHK123", "processing", "bank", 1000, 0, 1000, null, null, null, null));

        Idempotency idempotency = mock(Idempotency.class);
        when(idempotency.execute(anyString(), anyString(), any(), any(), any(Supplier.class)))
                .thenAnswer(inv -> ((Supplier<?>) inv.getArgument(4)).get());

        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        return new PublicCheckouts(
                checkouts,
                mock(MerchantAccess.class),
                mock(RailTransactions.class),
                mock(CustomerDirectory.class),
                idempotency,
                mock(JdbcClient.class),
                tm,
                mock(StoreCheckoutReturns.class),
                List.of(),
                mock(NameVerifications.class),
                "https://pay.elepay.example",
                null,
                60_000L,
                maxAttemptsPerWindow
        );
    }

    @Test
    void trustedProxyUsesForwardedClientIpForSeparateRateLimitBuckets() {
        PublicCheckouts controller = createController(1);
        controller.setTrustedProxies("10.0.0.1");

        var req1 = new MockHttpServletRequest("POST", "/v1/public/checkouts/CHK123/pay");
        req1.setRemoteAddr("10.0.0.1");
        req1.addHeader("X-Forwarded-For", "198.51.100.10");

        var req2 = new MockHttpServletRequest("POST", "/v1/public/checkouts/CHK123/pay");
        req2.setRemoteAddr("10.0.0.1");
        req2.addHeader("X-Forwarded-For", "198.51.100.20");

        var pay = new PublicCheckouts.RailPay("bank", null, null, null);

        assertThat(controller.payWithRail("CHK123", "k1", null, pay, req1, new MockHttpServletResponse()).status())
                .isEqualTo("processing");
        assertThat(controller.payWithRail("CHK123", "k2", null, pay, req2, new MockHttpServletResponse()).status())
                .isEqualTo("processing");

        assertThatThrownBy(() -> controller.payWithRail("CHK123", "k3", null, pay, req1, new MockHttpServletResponse()))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
    }

    @Test
    void untrustedRemoteAddrCannotBypassRateLimitWithSpoofedForwardedFor() {
        PublicCheckouts controller = createController(1);
        controller.setTrustedProxies("10.0.0.1");

        var req1 = new MockHttpServletRequest("POST", "/v1/public/checkouts/CHK123/pay");
        req1.setRemoteAddr("203.0.113.5");
        req1.addHeader("X-Forwarded-For", "198.51.100.10");

        var req2 = new MockHttpServletRequest("POST", "/v1/public/checkouts/CHK123/pay");
        req2.setRemoteAddr("203.0.113.5");
        req2.addHeader("X-Forwarded-For", "198.51.100.99");

        var pay = new PublicCheckouts.RailPay("bank", null, null, null);

        assertThat(controller.payWithRail("CHK123", "k1", null, pay, req1, new MockHttpServletResponse()).status())
                .isEqualTo("processing");

        assertThatThrownBy(() -> controller.payWithRail("CHK123", "k2", null, pay, req2, new MockHttpServletResponse()))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
    }
}
