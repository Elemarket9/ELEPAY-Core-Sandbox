package com.elepay.payout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.common.OpsQueue;
import com.elepay.ledger.Ledger;
import com.elepay.outbox.Outbox;
import com.elepay.rails.NameVerifications;
import com.elepay.rails.RailEvents;
import com.elepay.rails.RailTransactions;
import java.sql.ResultSet;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.simple.JdbcClient.MappedQuerySpec;
import org.springframework.jdbc.core.simple.JdbcClient.StatementSpec;
import tools.jackson.databind.ObjectMapper;

class PayoutCompletionInvariantTest {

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

    private static Payouts newPayouts(JdbcClient db, Ledger ledger, OpsQueue ops) {
        return new Payouts(
                db, ledger, mock(RailTransactions.class), mock(NameVerifications.class),
                mock(Outbox.class), mock(Audit.class), ops, mock(ObjectMapper.class),
                mock(ApplicationEventPublisher.class), null, null);
    }

    @SuppressWarnings("unchecked")
    private static JdbcClient stubDb(
            UUID payoutId, String ref, UUID ownerId,
            String lockedStatus, long lockedAmount,
            String currentStatus, long currentAmount) {
        JdbcClient db = mock(JdbcClient.class);
        OffsetDateTime createdAt = OffsetDateTime.now();

        StatementSpec lockSpec = stubSpec();
        when(lockSpec.query(any(RowMapper.class))).thenAnswer(inv -> {
            RowMapper<Object> mapper = inv.getArgument(0);
            ResultSet rs = mock(ResultSet.class);
            when(rs.getObject(1, UUID.class)).thenReturn(payoutId);
            when(rs.getString(2)).thenReturn(ref);
            when(rs.getString(3)).thenReturn("merchant");
            when(rs.getObject(4, UUID.class)).thenReturn(ownerId);
            when(rs.getLong(5)).thenReturn(lockedAmount);
            when(rs.getString(6)).thenReturn(lockedStatus);
            when(rs.getObject(7, UUID.class)).thenReturn(null);
            when(rs.getObject(8, OffsetDateTime.class)).thenReturn(createdAt);
            return stubMapped(Optional.of(mapper.mapRow(rs, 0)));
        });
        when(db.sql(argThat((String s) -> s != null && s.contains("FROM payout WHERE id = :id FOR UPDATE"))))
                .thenReturn(lockSpec);

        StatementSpec stillSpec = stubSpec();
        when(stillSpec.query(any(RowMapper.class))).thenAnswer(inv -> {
            RowMapper<Object> mapper = inv.getArgument(0);
            ResultSet rs = mock(ResultSet.class);
            when(rs.getString(1)).thenReturn(currentStatus);
            when(rs.getLong(2)).thenReturn(currentAmount);
            return stubMapped(Optional.of(mapper.mapRow(rs, 0)));
        });
        when(db.sql("SELECT status, amount FROM payout WHERE id = :id")).thenReturn(stillSpec);

        return db;
    }

    @Test
    void onSucceededAbortsAndRaisesOpsAlertWhenStatusChangesUnderLock() {
        UUID payoutId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        JdbcClient db = stubDb(payoutId, "PAY-SUC-ST", ownerId, "submitted", 10_000L, "succeeded", 10_000L);
        Ledger ledger = mock(Ledger.class);
        OpsQueue ops = mock(OpsQueue.class);

        Payouts payouts = newPayouts(db, ledger, ops);
        RailEvents.Succeeded event = new RailEvents.Succeeded(
                UUID.randomUUID(), "mock", "payout", "payout", payoutId, 10_000L, 0L);

        assertThatThrownBy(() -> payouts.onSucceeded(event))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(api.code()).isEqualTo("payout_state_changed");
                });

        verify(ops).raise(eq("payout_completion_invariant_failed"), eq("high"), eq("payout:PAY-SUC-ST"), anyMap());
        verifyNoInteractions(ledger);
    }

    @Test
    void onSucceededAbortsAndRaisesOpsAlertWhenAmountChangesUnderLock() {
        UUID payoutId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        JdbcClient db = stubDb(payoutId, "PAY-SUC-AM", ownerId, "reserved", 10_000L, "reserved", 9_999L);
        Ledger ledger = mock(Ledger.class);
        OpsQueue ops = mock(OpsQueue.class);

        Payouts payouts = newPayouts(db, ledger, ops);
        RailEvents.Succeeded event = new RailEvents.Succeeded(
                UUID.randomUUID(), "mock", "payout", "payout", payoutId, 10_000L, 0L);

        assertThatThrownBy(() -> payouts.onSucceeded(event))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(api.code()).isEqualTo("payout_state_changed");
                });

        verify(ops).raise(eq("payout_completion_invariant_failed"), eq("high"), eq("payout:PAY-SUC-AM"), anyMap());
        verifyNoInteractions(ledger);
    }

    @Test
    void onFailedAbortsAndRaisesOpsAlertWhenStateChangesUnderLock() {
        UUID payoutId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        JdbcClient db = stubDb(payoutId, "PAY-FAIL-ST", ownerId, "submitted", 10_000L, "failed", 10_000L);
        Ledger ledger = mock(Ledger.class);
        OpsQueue ops = mock(OpsQueue.class);

        Payouts payouts = newPayouts(db, ledger, ops);
        RailEvents.Failed event = new RailEvents.Failed(
                UUID.randomUUID(), "mock", "payout", "payout", payoutId, 10_000L, "declined");

        assertThatThrownBy(() -> payouts.onFailed(event))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(api.code()).isEqualTo("payout_state_changed");
                });

        verify(ops).raise(eq("payout_completion_invariant_failed"), eq("high"), eq("payout:PAY-FAIL-ST"), anyMap());
        verifyNoInteractions(ledger);
    }

    @Test
    void onReturnedAbortsAndRaisesOpsAlertWhenStateChangesUnderLock() {
        UUID payoutId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        JdbcClient db = stubDb(payoutId, "PAY-RET-ST", ownerId, "succeeded", 10_000L, "returned", 10_000L);
        Ledger ledger = mock(Ledger.class);
        OpsQueue ops = mock(OpsQueue.class);

        Payouts payouts = newPayouts(db, ledger, ops);
        RailEvents.Returned event = new RailEvents.Returned(
                UUID.randomUUID(), "mock", "payout", "payout", payoutId, 10_000L, "bounced");

        assertThatThrownBy(() -> payouts.onReturned(event))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(api.code()).isEqualTo("payout_state_changed");
                });

        verify(ops).raise(eq("payout_completion_invariant_failed"), eq("high"), eq("payout:PAY-RET-ST"), anyMap());
        verifyNoInteractions(ledger);
    }

    @Test
    void nonPositiveAmountAbortsBeforeLedgerPost() {
        UUID payoutId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        JdbcClient db = stubDb(payoutId, "PAY-ZERO", ownerId, "submitted", 0L, "submitted", 0L);
        Ledger ledger = mock(Ledger.class);
        OpsQueue ops = mock(OpsQueue.class);

        Payouts payouts = newPayouts(db, ledger, ops);
        RailEvents.Succeeded event = new RailEvents.Succeeded(
                UUID.randomUUID(), "mock", "payout", "payout", payoutId, 0L, 0L);

        assertThatThrownBy(() -> payouts.onSucceeded(event))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(api.code()).isEqualTo("invalid_payout_amount");
                });

        verifyNoInteractions(ledger);
        verifyNoInteractions(ops);
    }
}
