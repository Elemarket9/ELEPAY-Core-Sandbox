package com.elepay.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.elepay.checkout.CheckoutService.Checkout;
import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.common.Idempotency;
import com.elepay.common.OpsQueue;
import com.elepay.ledger.Ledger;
import com.elepay.merchant.MerchantAccess;
import com.elepay.outbox.Outbox;
import com.elepay.rails.NameVerifications;
import com.elepay.rails.RailEvents;
import com.elepay.rails.RailTransactions;
import com.elepay.wallet.CustomerDirectory;
import java.sql.ResultSet;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.simple.JdbcClient.MappedQuerySpec;
import org.springframework.jdbc.core.simple.JdbcClient.StatementSpec;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class CheckoutHardeningTest {

    @SuppressWarnings("unchecked")
    private static StatementSpec stubSpec() {
        StatementSpec spec = mock(StatementSpec.class);
        when(spec.param(anyString(), any())).thenReturn(spec);
        return spec;
    }

    @SuppressWarnings("unchecked")
    private static <T> MappedQuerySpec<T> stubMapped(Optional<T> value) {
        MappedQuerySpec<T> mapped = mock(MappedQuerySpec.class);
        when(mapped.optional()).thenReturn(value);
        when(mapped.list()).thenReturn(value.map(List::of).orElse(List.of()));
        if (value.isPresent()) {
            when(mapped.single()).thenReturn(value.get());
        }
        return mapped;
    }

    private CheckoutCompletionService newCompletionService(
            JdbcClient db, RailTransactions rails, CheckoutConfigService config, CheckoutStore store) {
        return new CheckoutCompletionService(
                db, mock(Ledger.class), rails, mock(Outbox.class), mock(Audit.class),
                mock(OpsQueue.class), mock(CustomerDirectory.class), config, store);
    }

    private Checkout openCheckout(UUID id, UUID collectorId, String ref) {
        OffsetDateTime now = OffsetDateTime.now();
        return new Checkout(id, ref, collectorId, "Shop", null, "open", 10_000L, "Order",
                null, 0L, null, null, null, now.plusMinutes(30), null, now, null, List.of(), "GHS");
    }

    private void stubCommonStartRailQueries(
            JdbcClient db, StatementSpec inFlightSpec, StatementSpec insertSpec, UUID collectorId) {
        StatementSpec phoneSpec = stubSpec();
        MappedQuerySpec<String> emptyPhone = stubMapped(Optional.empty());
        when(phoneSpec.query(String.class)).thenReturn(emptyPhone);
        when(db.sql(argThat((String s) -> s != null && s.contains("SELECT payer_phone FROM checkout"))))
                .thenReturn(phoneSpec);

        StatementSpec allocSpec = stubSpec();
        MappedQuerySpec<UUID> allocMapped = stubMapped(Optional.of(collectorId));
        when(allocSpec.query(UUID.class)).thenReturn(allocMapped);
        when(db.sql(argThat((String s) -> s != null && s.contains("SELECT merchant_id FROM checkout_allocation"))))
                .thenReturn(allocSpec);

        when(db.sql(argThat((String s) -> s != null && s.contains("FROM payment_attempt") && s.contains("IN ('pending', 'succeeded')"))))
                .thenReturn(inFlightSpec);

        if (insertSpec != null) {
            when(db.sql(argThat((String s) -> s != null && s.contains("INSERT INTO payment_attempt"))))
                    .thenReturn(insertSpec);
        }

        StatementSpec statusSpec = stubSpec();
        MappedQuerySpec<Object> emptyStatus = stubMapped(Optional.empty());
        when(statusSpec.query(any(RowMapper.class))).thenReturn(emptyStatus);
        when(db.sql(argThat((String s) -> s != null && s.contains("ORDER BY created_at DESC LIMIT 1"))))
                .thenReturn(statusSpec);
    }

    @Test
    void startRailPaymentReturnsStatusWhenInFlightAttemptExistsUnderLock() {
        UUID checkoutId = UUID.randomUUID();
        UUID collectorId = UUID.randomUUID();
        UUID existingAttempt = UUID.randomUUID();
        String ref = "CHK-LOCK-1";
        Checkout checkout = openCheckout(checkoutId, collectorId, ref);

        JdbcClient db = mock(JdbcClient.class);
        RailTransactions rails = mock(RailTransactions.class);
        CheckoutConfigService config = mock(CheckoutConfigService.class);
        CheckoutStore store = mock(CheckoutStore.class);
        when(store.load(ref, true)).thenReturn(checkout);
        when(store.load(ref, false)).thenReturn(checkout);

        StatementSpec inFlightSpec = stubSpec();
        MappedQuerySpec<UUID> inFlightMapped = stubMapped(Optional.of(existingAttempt));
        when(inFlightSpec.query(UUID.class)).thenReturn(inFlightMapped);
        stubCommonStartRailQueries(db, inFlightSpec, null, collectorId);

        var svc = newCompletionService(db, rails, config, store);
        var result = svc.startRailPayment(ref, "momo", "233240000001", "mtn", null, "https://pay/r");

        assertThat(result.reference()).isEqualTo(ref);
        verifyNoInteractions(rails);
        verify(db, never()).sql(argThat((String s) -> s != null && s.contains("INSERT INTO payment_attempt")));
        verify(db, never()).sql(argThat((String s) -> s != null && s.contains("UPDATE checkout SET status = 'processing'")));
    }

    @Test
    void startRailPaymentReturnsStatusWhenOnConflictDoNothingInsertsZeroRows() {
        UUID checkoutId = UUID.randomUUID();
        UUID collectorId = UUID.randomUUID();
        UUID railTxId = UUID.randomUUID();
        String ref = "CHK-RACE-0";
        Checkout checkout = openCheckout(checkoutId, collectorId, ref);

        JdbcClient db = mock(JdbcClient.class);
        RailTransactions rails = mock(RailTransactions.class);
        CheckoutConfigService config = mock(CheckoutConfigService.class);
        CheckoutStore store = mock(CheckoutStore.class);
        when(store.load(ref, true)).thenReturn(checkout);
        when(store.load(ref, false)).thenReturn(checkout);
        when(config.calculateCustomerFee("momo", 10_000L)).thenReturn(150L);
        when(rails.defaultRail()).thenReturn("mock");
        when(rails.create(anyString(), eq("charge"), eq("checkout"), any(UUID.class), eq(10_150L), any()))
                .thenReturn(new RailTransactions.RailTx(railTxId, "mock", "charge", "RR", "checkout",
                        UUID.randomUUID(), 10_150L, "GHS", "momo", "233240000001", "created",
                        null, null, null, null, OffsetDateTime.now(), null, false));

        StatementSpec inFlightSpec = stubSpec();
        MappedQuerySpec<UUID> inFlightEmpty = stubMapped(Optional.empty());
        when(inFlightSpec.query(UUID.class)).thenReturn(inFlightEmpty);
        StatementSpec insertSpec = stubSpec();
        when(insertSpec.update()).thenReturn(0);
        stubCommonStartRailQueries(db, inFlightSpec, insertSpec, collectorId);

        var svc = newCompletionService(db, rails, config, store);
        var result = svc.startRailPayment(ref, "momo", "233240000001", "mtn", null, "https://pay/r");

        assertThat(result.reference()).isEqualTo(ref);
        verify(db, never()).sql(argThat((String s) -> s != null && s.contains("UPDATE checkout SET status = 'processing'")));
    }

    @Test
    void startRailPaymentReturnsStatusWhenUniqueIndexThrowsDataIntegrityViolation() {
        UUID checkoutId = UUID.randomUUID();
        UUID collectorId = UUID.randomUUID();
        UUID railTxId = UUID.randomUUID();
        String ref = "CHK-RACE-EX";
        Checkout checkout = openCheckout(checkoutId, collectorId, ref);

        JdbcClient db = mock(JdbcClient.class);
        RailTransactions rails = mock(RailTransactions.class);
        CheckoutConfigService config = mock(CheckoutConfigService.class);
        CheckoutStore store = mock(CheckoutStore.class);
        when(store.load(ref, true)).thenReturn(checkout);
        when(store.load(ref, false)).thenReturn(checkout);
        when(config.calculateCustomerFee("momo", 10_000L)).thenReturn(150L);
        when(rails.defaultRail()).thenReturn("mock");
        when(rails.create(anyString(), eq("charge"), eq("checkout"), any(UUID.class), eq(10_150L), any()))
                .thenReturn(new RailTransactions.RailTx(railTxId, "mock", "charge", "RR", "checkout",
                        UUID.randomUUID(), 10_150L, "GHS", "momo", "233240000001", "created",
                        null, null, null, null, OffsetDateTime.now(), null, false));

        StatementSpec inFlightSpec = stubSpec();
        MappedQuerySpec<UUID> inFlightEmpty = stubMapped(Optional.empty());
        when(inFlightSpec.query(UUID.class)).thenReturn(inFlightEmpty);
        StatementSpec insertSpec = stubSpec();
        when(insertSpec.update()).thenThrow(new DataIntegrityViolationException("payment_attempt_one_active"));
        stubCommonStartRailQueries(db, inFlightSpec, insertSpec, collectorId);

        var svc = newCompletionService(db, rails, config, store);
        var result = svc.startRailPayment(ref, "momo", "233240000001", "mtn", null, "https://pay/r");

        assertThat(result.reference()).isEqualTo(ref);
        verify(db, never()).sql(argThat((String s) -> s != null && s.contains("UPDATE checkout SET status = 'processing'")));
    }

    @Test
    void completeRefundAbortsAndRaisesOpsAlertWhenStatusChangesUnderLock() throws Exception {
        assertRefundInvariantAborts("RFD-STATUS", "pending", 5_000L, "completed", 5_000L);
    }

    @Test
    void completeRefundAbortsAndRaisesOpsAlertWhenAmountChangesUnderLock() throws Exception {
        assertRefundInvariantAborts("RFD-AMT", "pending", 5_000L, "pending", 4_999L);
    }

    private void assertRefundInvariantAborts(
            String refundRef, String initialStatus, long initialAmount, String currentStatus, long currentAmount)
            throws Exception {
        UUID refundId = UUID.randomUUID();
        UUID railTxId = UUID.randomUUID();
        UUID merchantId = UUID.randomUUID();
        UUID collectorId = UUID.randomUUID();

        JdbcClient db = mock(JdbcClient.class);
        Ledger ledger = mock(Ledger.class);
        OpsQueue ops = mock(OpsQueue.class);

        StatementSpec lockSpec = stubSpec();
        when(lockSpec.query(any(RowMapper.class))).thenAnswer(inv -> {
            RowMapper<Object> mapper = inv.getArgument(0);
            ResultSet rs = mock(ResultSet.class);
            when(rs.getString(1)).thenReturn(refundRef);
            when(rs.getLong(2)).thenReturn(initialAmount);
            when(rs.getString(3)).thenReturn(initialStatus);
            when(rs.getObject(4, UUID.class)).thenReturn(railTxId);
            when(rs.getString(5)).thenReturn("CHK-RFD");
            when(rs.getInt(6)).thenReturn(1);
            when(rs.getObject(7, UUID.class)).thenReturn(merchantId);
            when(rs.getObject(8, UUID.class)).thenReturn(collectorId);
            return stubMapped(Optional.of(mapper.mapRow(rs, 0)));
        });
        when(db.sql(argThat((String s) -> s != null && s.contains("FOR UPDATE OF r")))).thenReturn(lockSpec);

        StatementSpec stillSpec = stubSpec();
        when(stillSpec.query(any(RowMapper.class))).thenAnswer(inv -> {
            RowMapper<Object> mapper = inv.getArgument(0);
            ResultSet rs = mock(ResultSet.class);
            when(rs.getString(1)).thenReturn(currentStatus);
            when(rs.getLong(2)).thenReturn(currentAmount);
            return stubMapped(Optional.of(mapper.mapRow(rs, 0)));
        });
        when(db.sql("SELECT status, amount FROM refund WHERE id = :id")).thenReturn(stillSpec);

        CheckoutRefundService svc = new CheckoutRefundService(
                db, ledger, mock(Outbox.class), mock(Audit.class), ops,
                mock(CustomerDirectory.class), mock(CheckoutStore.class));

        RailEvents.Succeeded event = new RailEvents.Succeeded(
                railTxId, "mock", "payout", "refund", refundId, initialAmount, 0L);

        assertThatThrownBy(() -> svc.onRefundRail(event))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(api.code()).isEqualTo("refund_state_changed");
                });

        verify(ops).raise(eq("refund_completion_invariant_failed"), eq("high"), eq("refund:" + refundRef), anyMap());
        verifyNoInteractions(ledger);
    }

    @Test
    void checkoutFromCodeRejectsAmountAbovePublicCeiling() {
        CheckoutService checkouts = mock(CheckoutService.class);
        MerchantAccess merchants = mock(MerchantAccess.class);
        UUID merchantId = UUID.randomUUID();
        when(merchants.findByCode("SHOP1")).thenReturn(Optional.of(
                new MerchantAccess.Merchant(merchantId, "Shop One", "retail", "active", "SHOP1", 0, 0, 24)));

        PublicCheckouts controller = newPublicCheckouts(checkouts, merchants, mock(JdbcClient.class));
        long overCeiling = PublicCheckouts.PUBLIC_CHECKOUT_MAX_AMOUNT + 1L;

        assertThatThrownBy(() -> controller.checkoutFromCode("SHOP1", null, new PublicCheckouts.AmountRequest(overCeiling, "Big")))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(api.code()).isEqualTo("amount_too_large");
                });

        verify(checkouts, never()).create(any(), any(), any(), any(), any(), anyInt(), any());
    }

    @Test
    void checkoutFromLinkRejectsOpenAmountAbovePublicCeiling() {
        assertLinkRejectsOverCeiling(null, PublicCheckouts.PUBLIC_CHECKOUT_MAX_AMOUNT + 1L);
    }

    @Test
    void checkoutFromLinkRejectsFixedLinkAmountAbovePublicCeiling() {
        assertLinkRejectsOverCeiling(PublicCheckouts.PUBLIC_CHECKOUT_MAX_AMOUNT + 1L, 1_000L);
    }

    private void assertLinkRejectsOverCeiling(Long linkAmount, Long requestedAmount) {
        CheckoutService checkouts = mock(CheckoutService.class);
        JdbcClient db = mock(JdbcClient.class);
        UUID linkId = UUID.randomUUID();
        UUID merchantId = UUID.randomUUID();

        StatementSpec linkSpec = stubSpec();
        when(linkSpec.query(any(RowMapper.class))).thenAnswer(inv -> {
            RowMapper<Object> mapper = inv.getArgument(0);
            ResultSet rs = mock(ResultSet.class);
            when(rs.getObject(1, UUID.class)).thenReturn(linkId);
            when(rs.getObject(2, UUID.class)).thenReturn(merchantId);
            when(rs.getObject(3, UUID.class)).thenReturn(null);
            when(rs.getObject(4)).thenReturn(linkAmount);
            when(rs.getString(5)).thenReturn("Huge Link");
            return stubMapped(Optional.of(mapper.mapRow(rs, 0)));
        });
        when(db.sql(argThat((String s) -> s != null && s.contains("FROM payment_link WHERE slug = :s AND active"))))
                .thenReturn(linkSpec);

        PublicCheckouts controller = newPublicCheckouts(checkouts, mock(MerchantAccess.class), db);

        assertThatThrownBy(() -> controller.checkoutFromLink("huge-link", null,
                new PublicCheckouts.AmountRequest(requestedAmount, "Big")))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(api.code()).isEqualTo("amount_too_large");
                });

        verify(checkouts, never()).create(any(), any(), any(), any(), any(), anyInt(), any());
    }

    private PublicCheckouts newPublicCheckouts(CheckoutService checkouts, MerchantAccess merchants, JdbcClient db) {
        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        return new PublicCheckouts(
                checkouts, merchants, mock(RailTransactions.class), mock(CustomerDirectory.class),
                mock(Idempotency.class), db, tm, mock(StoreCheckoutReturns.class),
                List.of(), mock(NameVerifications.class), "https://pay.elepay.example",
                null, 60_000L, 8);
    }
}
