package com.elepay.rails;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A rail submission made from an afterCommit hook (as payouts, large-payout approvals, dispute refunds and wallet
 * refunds do) must commit its claim before the rail is called. Spring keeps the finished transaction's connection
 * bound during afterCommit, so work that joined it used to commit only after the whole callback, rail calls
 * included (audit 2026-12-20, finding R1).
 */
@org.springframework.context.annotation.Import(RailSubmitAfterCommitIT.ProbeRail.class)
class RailSubmitAfterCommitIT extends PostgresTestBase {

    static final AtomicReference<String> statusSeenByOthers = new AtomicReference<>();
    static DataSource probeDataSource;

    @TestConfiguration
    static class ProbeRail {
        @Bean
        PaymentRail auditProbeRail() {
            return new PaymentRail() {
                @Override public String name() { return "audit-probe"; }
                @Override public boolean callbacksAreAuthoritative() { return false; }
                @Override public Result charge(Charge charge) { return look(charge.reference()); }
                @Override public Result payout(Payout payout) { return look(payout.reference()); }
                @Override public Result refund(Refund refund) { return look(refund.reference()); }
                @Override public Result query(String direction, String reference, String railReference) {
                    return Result.unknown("probe");
                }
                @Override public Callback verifyCallback(Map<String, String> headers, String body) {
                    throw new UnsupportedOperationException();
                }

                private Result look(String reference) {
                    // A separate connection sees only what is committed.
                    try (var c = probeDataSource.getConnection();
                         var ps = c.prepareStatement("SELECT status FROM rail_transaction WHERE reference = ?")) {
                        c.setAutoCommit(true);
                        ps.setString(1, reference);
                        try (var rs = ps.executeQuery()) {
                            statusSeenByOthers.set(rs.next() ? rs.getString(1) : "missing");
                        }
                    } catch (java.sql.SQLException e) {
                        throw new IllegalStateException(e);
                    }
                    return Result.unknown("probe");
                }
            };
        }
    }

    @Autowired RailTransactions rails;
    @Autowired PlatformTransactionManager tm;
    @Autowired DataSource dataSource;
    @Autowired org.springframework.jdbc.core.simple.JdbcClient db;

    @Test
    void theClaimIsCommittedBeforeTheRailIsCalledFromAnAfterCommitHook() {
        probeDataSource = dataSource;
        statusSeenByOthers.set(null);
        var tx = new TransactionTemplate(tm);
        UUID id = tx.execute(s -> rails.create("audit-probe", "charge", "audit_probe", UUID.randomUUID(), 1_000,
                RailTransactions.Request.momo("0241234567", "mtn", "probe")).id());
        // The test profile routes every new payment to the sandbox rail; point this one at the probe instead.
        db.sql("UPDATE rail_transaction SET rail = 'audit-probe' WHERE id = :id").param("id", id).update();

        tx.executeWithoutResult(s -> TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                rails.submitDetached(id);
            }
        }));

        assertThat(statusSeenByOthers.get()).as("claim visible to other connections during the rail call")
                .isEqualTo("unknown");
    }

    @Test
    void insideALiveTransactionEveryStepJoinsIt() {
        // A till tender creates and sends in one transaction: the row is not committed yet, and the caller may hold
        // locks a separate transaction would wait on, so submit must join it rather than open its own.
        probeDataSource = dataSource;
        statusSeenByOthers.set(null);
        var tx = new TransactionTemplate(tm);
        UUID id = tx.execute(s -> {
            UUID created = rails.create("audit-probe", "charge", "audit_probe", UUID.randomUUID(), 1_000,
                    RailTransactions.Request.momo("0241234567", "mtn", "probe")).id();
            db.sql("UPDATE rail_transaction SET rail = 'audit-probe' WHERE id = :id").param("id", created).update();
            assertThat(rails.submit(created).status()).isEqualTo("unknown");
            return created;
        });
        assertThat(statusSeenByOthers.get()).as("nothing committed before the caller commits").isEqualTo("missing");
        assertThat(rails.find(id).orElseThrow().status()).isEqualTo("unknown");
    }
}
