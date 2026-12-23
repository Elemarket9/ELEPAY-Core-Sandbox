package com.elepay.rails;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.elepay.PostgresTestBase;
import com.elepay.identity.KillSwitchService;
import com.elepay.ledger.Ledger;
import com.elepay.common.OpsQueue;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/** A queued payout that was never sent becomes a permanent "unknown" after the bank link changes. */
class QueuedPayoutContractChangeIT extends PostgresTestBase {
    @Autowired JdbcClient db;
    @Autowired ObjectMapper json;
    @Autowired OpsQueue ops;
    @Autowired Ledger ledger;
    @Autowired PlatformTransactionManager tm;
    @Autowired CustodianBankBackstopService custodianBackstop;
    @Autowired KillSwitchService killSwitch;
    @Autowired com.elepay.payout.Payouts payouts;

    @BeforeEach void setUp() { custodianBackstop.resetForTesting(); killSwitch.setGlobalFrozen(false, "test-reset", "test"); }
    @AfterEach void tearDown() { custodianBackstop.resetForTesting(); }

    @Test void neverSentPayoutFailsCleanlyWhenTheBankContractChanged() {
        PaymentRail rail = mock(PaymentRail.class);
        when(rail.name()).thenReturn("bankx");
        when(rail.supports(anyString(), any(), any())).thenReturn(true);
        when(rail.bankContract()).thenReturn("ISO_8583:" + "a".repeat(64));
        RailRegistry registry = mock(RailRegistry.class);
        when(registry.names()).thenReturn(Set.of("bankx"));
        when(registry.defaultName()).thenReturn("bankx");
        when(registry.get("bankx")).thenReturn(rail);
        when(registry.select(anyString(), any(), any())).thenReturn("bankx");
        RailTransactions rt = new RailTransactions(db, json, registry, (org.springframework.context.ApplicationEventPublisher) e -> {}, ops, ledger, tm, false, custodianBackstop, killSwitch);
        rt.setPayouts(payouts);

        var created = new TransactionTemplate(tm).execute(s -> rt.create("bankx", "payout", "payout", UUID.randomUUID(), 50_00L,
                RailTransactions.Request.momo("0241234567", "mtn", "Queued payout")));
        // Ops redeploy the bank profile while the payout waits in 'created' (link busy or paused).
        when(rail.bankContract()).thenReturn("ISO_8583:" + "b".repeat(64));

        var after = rt.submit(created.id());
        verify(rail, never()).payout(any());
        assertThat(after.status()).as("nothing reached the bank, so the payout should fail and release funds, not sit in unknown forever")
                .isEqualTo("failed");
    }
}
