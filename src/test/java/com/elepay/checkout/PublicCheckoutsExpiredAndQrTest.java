package com.elepay.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.when;

import com.elepay.common.ApiException;
import com.elepay.merchant.MerchantAccess;
import com.elepay.rails.RailTransactions;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.PlatformTransactionManager;

class PublicCheckoutsExpiredAndQrTest {

    private static CheckoutService.Checkout checkout(String status, OffsetDateTime expiresAt) {
        return new CheckoutService.Checkout(
                UUID.randomUUID(), "CHK-TEST1", UUID.randomUUID(), "Demo Shop", null,
                status, 10_000L, "Test checkout", null, 0L, null,
                null, null, expiresAt, null, OffsetDateTime.now(), null, List.of(), "GHS");
    }

    @Test
    void publicCheckoutViewReportsExpiredWhenOpenPastExpiry() {
        CheckoutService checkouts = mock(CheckoutService.class);
        MerchantAccess merchants = mock(MerchantAccess.class);
        RailTransactions rails = mock(RailTransactions.class);
        JdbcClient db = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
        StoreCheckoutReturns returns = mock(StoreCheckoutReturns.class);
        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);

        var expired = checkout("open", OffsetDateTime.now().minusMinutes(5));
        when(checkouts.load(expired.reference(), false)).thenReturn(expired);
        when(db.sql("SELECT payer_phone IS NOT NULL FROM checkout WHERE id = :id")
                .param("id", expired.id()).query(Boolean.class).single()).thenReturn(false);
        when(returns.url(expired.id())).thenReturn(null);

        var controller = new PublicCheckouts(checkouts, merchants, rails, null, null, db, tm,
                returns, List.of(), null, "https://pay.example.test", null, 60_000L, 8);
        var resp = new MockHttpServletResponse();

        var view = controller.view(expired.reference(), resp);
        assertThat(view.status()).isEqualTo("expired");
        assertThat(resp.getHeader("Cache-Control")).isEqualTo("no-store");

        var active = checkout("open", OffsetDateTime.now().plusMinutes(15));
        when(checkouts.load(active.reference(), false)).thenReturn(active);
        when(db.sql("SELECT payer_phone IS NOT NULL FROM checkout WHERE id = :id")
                .param("id", active.id()).query(Boolean.class).single()).thenReturn(false);
        when(returns.url(active.id())).thenReturn(null);
        assertThat(controller.view(active.reference(), new MockHttpServletResponse()).status()).isEqualTo("open");
    }

    @Test
    void checkoutCompletionStatusReportsExpiredWhenOpenPastExpiry() {
        CheckoutStore store = mock(CheckoutStore.class);
        CheckoutConfigService config = mock(CheckoutConfigService.class);
        RailTransactions rails = mock(RailTransactions.class);
        JdbcClient db = mock(JdbcClient.class, RETURNS_DEEP_STUBS);

        var expired = checkout("open", OffsetDateTime.now().minusSeconds(1));
        when(store.load(expired.reference(), false)).thenReturn(expired);
        when(db.sql(anyString()).param("c", expired.id())
                .query(any(org.springframework.jdbc.core.RowMapper.class)).optional()).thenReturn(Optional.empty());

        var completion = new CheckoutCompletionService(db, null, rails, null, null, null, null, config, store);
        var status = completion.status(expired.reference());
        assertThat(status.status()).isEqualTo("expired");
        assertThat(status.message()).isEqualTo("This checkout expired before payment");
    }

    @Test
    void qrValidatesLinkSlugFormatAndOwnership() {
        MerchantAccess access = mock(MerchantAccess.class);
        JdbcClient db = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        UUID merchantId = UUID.randomUUID();
        var merchant = new MerchantAccess.Merchant(merchantId, "Demo Shop", "merchant", "active", "123456", 100, 0, 24);
        when(access.find(merchantId)).thenReturn(Optional.of(merchant));

        var controller = new Checkouts(null, access, null, null, db, tm, null, null, "https://pay.example.test");

        for (String badSlug : List.of("", "../other", "a/b", "slug.ext", "slug%2f1", "-leading", "bad slug")) {
            assertThatThrownBy(() -> controller.qr(merchantId, badSlug))
                    .isInstanceOf(ApiException.class)
                    .satisfies(ex -> {
                        ApiException api = (ApiException) ex;
                        assertThat(api.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                        assertThat(api.code()).isEqualTo("invalid_link_slug");
                    });
        }

        when(db.sql(anyString()).param("s", "missing-slug").param("m", merchantId).query(Boolean.class).single())
                .thenReturn(false);
        assertThatThrownBy(() -> controller.qr(merchantId, "missing-slug"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(api.code()).isEqualTo("not_found");
                });

        when(db.sql(anyString()).param("s", "valid_slug-1").param("m", merchantId).query(Boolean.class).single())
                .thenReturn(true);
        when(access.locality(merchantId)).thenReturn(new MerchantAccess.Locality("Kumasi", "GH"));
        var ok = controller.qr(merchantId, "valid_slug-1");
        assertThat(ok.get("payload")).isEqualTo("https://pay.example.test/pay/l/valid_slug-1");
        assertThat(ok.get("merchantCode")).isEqualTo("123456");
        assertThat(ok.get("qrPayload")).contains("Kumasi").doesNotContain("Accra");
        verify(access, org.mockito.Mockito.atLeastOnce()).require(eq(merchantId), eq(MerchantAccess.Permission.VIEW));
    }

    @Test
    void qrFallsBackToHostedCheckoutWhenCityIsUnknown() {
        MerchantAccess access = mock(MerchantAccess.class);
        JdbcClient db = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        UUID merchantId = UUID.randomUUID();
        var merchant = new MerchantAccess.Merchant(merchantId, "Tamale Mart", "merchant", "active", "654321", 100, 0, 24);
        when(access.find(merchantId)).thenReturn(Optional.of(merchant));
        when(access.locality(merchantId)).thenReturn(new MerchantAccess.Locality(null, "GH"));

        var controller = new Checkouts(null, access, null, null, db, tm, null, null, "https://pay.example.test");
        var res = controller.qr(merchantId, null);

        assertThat(res.get("payload")).isEqualTo("https://pay.example.test/pay/m/654321");
        assertThat(res).doesNotContainKey("qrPayload");
        assertThat(res.get("merchantCode")).isEqualTo("654321");
        assertThat(res.get("merchantName")).isEqualTo("Tamale Mart");
    }
}
