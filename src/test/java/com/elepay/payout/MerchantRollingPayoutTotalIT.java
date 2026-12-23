package com.elepay.payout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.PostgresTestBase;
import com.elepay.common.ApiException;
import com.elepay.common.Idempotency;
import com.elepay.identity.KillSwitchService;
import com.elepay.ledger.Ledger;
import com.elepay.merchant.MerchantAccess;
import com.elepay.security.DualControl;
import com.elepay.security.MakerCheckerService;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * A large payout split into smaller ones still needs a second administrator: every withdrawal, payout batch and
 * retry counts the merchant's payouts on every channel in the large payout window (default 24 hours, large payout
 * amount from Settings → Payouts).
 */
class MerchantRollingPayoutTotalIT extends PostgresTestBase {

    // A GHS 20,000 large payout amount keeps two withdrawals under the separate GHS 50,000 hourly payment limit.
    private static final long LARGE = 2_000_000L;
    private static final long GHS_12K = 1_200_000L;
    private static final long GHS_5K = 500_000L;

    @Autowired JdbcClient db;
    @Autowired Ledger ledger;
    @Autowired Idempotency idempotency;
    @Autowired PlatformTransactionManager txManager;
    @Autowired MakerCheckerService makerChecker;
    @Autowired MerchantAccess merchantAccess;
    @Autowired Payouts payouts;
    @Autowired PayoutVelocityService velocityService;
    @Autowired KillSwitchService killSwitch;

    private MerchantPayouts controller;
    private UUID merchantId;
    private UUID destinationId;
    private String s;

    @BeforeEach
    void setUp() {
        velocityService.resetWindowsForTesting();
        killSwitch.resetForTesting();
        controller = new MerchantPayouts(payouts, merchantAccess, idempotency, db, txManager,
                new DualControl(makerChecker, true));
        controller.useSettingValues(d -> d == PayoutSettings.LARGE_PAYOUT ? String.valueOf(LARGE) : d.defaultValue());

        merchantId = UUID.randomUUID();
        s = UUID.randomUUID().toString().substring(0, 8);
        String code = String.format("%06d", Math.abs(merchantId.hashCode()) % 900000 + 100000);
        db.sql("""
                INSERT INTO merchant (id, legal_name, trading_name, kind, status, contact_phone, merchant_code, created_by)
                VALUES (:id, :name, :name, 'merchant', 'active', '0241234567', :code, 'test')""")
                .param("id", merchantId).param("name", "Rolling Total " + s).param("code", code).update();
        String availAcc = ledger.open("merchant", merchantId, "available", Ledger.GHS);
        ledger.open("merchant", merchantId, "reserved", Ledger.GHS);
        String seedAcc = ledger.openSystem("system:seed:rolling:" + s, "clearing", Ledger.GHS, true);
        ledger.post(Ledger.Posting.of("seed", "rolling-" + s, "seed",
                List.of(Ledger.Leg.debit(seedAcc, 20_000_000L), Ledger.Leg.credit(availAcc, 20_000_000L))));

        destinationId = UUID.randomUUID();
        insertDestination(destinationId, "233241234567", "Kofi Mensah");
        insertDestination(UUID.randomUUID(), "233241234568", "Ama Serwaa");

        db.sql("INSERT INTO merchant_member (merchant_id, subject, role) VALUES (:m, :sub, 'owner')")
                .param("m", merchantId).param("sub", "owner-" + s).update();
        Jwt jwt = Jwt.withTokenValue("tok").header("alg", "none").subject("owner-" + s).build();
        SecurityContextHolder.getContext().setAuthentication(
                new JwtAuthenticationToken(jwt, List.of(() -> "ROLE_merchant")));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private void insertDestination(UUID id, String account, String name) {
        db.sql("""
                INSERT INTO settlement_destination
                    (id, owner_type, owner_id, type, network, account_number, account_name, verification, verified_name,
                     status, created_by, cooling_off_until)
                VALUES (:id, 'merchant', :m, 'momo', 'mtn', :a, :name, 'verified', :name, 'active', 'test',
                        now() - interval '1 hour')""")
                .param("id", id).param("m", merchantId).param("a", account).param("name", name).update();
    }

    private MerchantPayouts.Withdrawal withdrawal(long amount) {
        return new MerchantPayouts.Withdrawal(amount, destinationId);
    }

    private long payoutCount() {
        return db.sql("SELECT count(*) FROM payout WHERE owner_type = 'merchant' AND owner_id = :m")
                .param("m", merchantId).query(Long.class).single();
    }

    private long largePayoutProposals() {
        return db.sql("SELECT count(*) FROM maker_checker_proposal WHERE merchant_id = :m AND action_type = 'LARGE_PAYOUT'")
                .param("m", merchantId).query(Long.class).single();
    }

    @Test
    @DisplayName("A second web withdrawal that takes the day's total to the large payout amount waits for approval")
    void splitWebWithdrawalWaitsForSecondApproval() {
        controller.withdraw(merchantId, "wd-1-" + s, withdrawal(GHS_12K));
        assertThat(payoutCount()).isEqualTo(1L);

        assertThatThrownBy(() -> controller.withdraw(merchantId, "wd-2-" + s, withdrawal(GHS_12K)))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("approve proposal");
        assertThat(payoutCount()).isEqualTo(1L);
        assertThat(largePayoutProposals()).isEqualTo(1L);
    }

    @Test
    @DisplayName("A payout batch counts the merchant's earlier withdrawals toward the large payout amount")
    void batchCountsEarlierWithdrawals() {
        controller.withdraw(merchantId, "wd-1-" + s, withdrawal(GHS_12K));
        var batch = new MerchantPayouts.BatchInput(List.of(
                new MerchantPayouts.ItemInput("b1-" + s, GHS_5K, "momo", "mtn", "0241234567", "Kofi Mensah", null),
                new MerchantPayouts.ItemInput("b2-" + s, GHS_5K, "momo", "mtn", "0241234568", "Ama Serwaa", null)),
                "under the threshold on its own");

        assertThatThrownBy(() -> controller.batch(merchantId, "batch-" + s, batch))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("approve proposal");
        assertThat(payoutCount()).isEqualTo(1L);
    }

    @Test
    @DisplayName("A USSD withdrawal counts the merchant's web payouts, so channels can't be mixed to split a payout")
    void ussdCountsWebPayouts() {
        controller.withdraw(merchantId, "wd-1-" + s, withdrawal(GHS_12K));

        assertThatThrownBy(() -> controller.executeWithdrawal(merchantId, "ussd-1-" + s, withdrawal(GHS_12K), "ussd:owner-" + s))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("ussd_daily_limit_exceeded"));
        assertThat(payoutCount()).isEqualTo(1L);
    }

    @Test
    @DisplayName("Failed, returned and rejected payouts don't count toward the running total")
    void failedPayoutsDoNotCount() {
        controller.withdraw(merchantId, "wd-1-" + s, withdrawal(GHS_12K));
        db.sql("UPDATE payout SET status = 'failed' WHERE owner_type = 'merchant' AND owner_id = :m")
                .param("m", merchantId).update();

        controller.withdraw(merchantId, "wd-2-" + s, withdrawal(GHS_12K));
        assertThat(payoutCount()).isEqualTo(2L);
        assertThat(largePayoutProposals()).isZero();
    }

    @Test
    @DisplayName("Payouts older than the large payout window drop out of the running total")
    void payoutsOutsideTheWindowDropOff() {
        controller.withdraw(merchantId, "wd-1-" + s, withdrawal(GHS_12K));
        db.sql("UPDATE payout SET created_at = now() - interval '25 hours' WHERE owner_type = 'merchant' AND owner_id = :m")
                .param("m", merchantId).update();

        controller.withdraw(merchantId, "wd-2-" + s, withdrawal(GHS_12K));
        assertThat(payoutCount()).isEqualTo(2L);
    }

    @Test
    @DisplayName("Two withdrawals sent at once can't both stay under the large payout amount")
    void concurrentWithdrawalsCannotBothPass() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                String key = "race-" + i + "-" + s;
                results.add(pool.submit(() -> {
                    start.await();
                    try {
                        controller.executeWithdrawal(merchantId, key, withdrawal(GHS_12K), "owner-" + s);
                        return "ok";
                    } catch (ApiException e) {
                        return e.code();
                    }
                }));
            }
            start.countDown();
            List<String> outcomes = new ArrayList<>();
            for (Future<String> f : results) outcomes.add(f.get(60, TimeUnit.SECONDS));
            assertThat(outcomes).containsExactlyInAnyOrder("ok", MerchantPayouts.RUNNING_TOTAL_CODE);
        } finally {
            pool.shutdownNow();
        }
        assertThat(payoutCount()).isEqualTo(1L);
    }

    @Test
    @DisplayName("A payout a second administrator already approved isn't held again by the running total")
    void approvedPayoutIsNotHeldAgain() {
        controller.withdraw(merchantId, "wd-1-" + s, withdrawal(GHS_12K));

        controller.executeWithdrawal(merchantId, "wd-approved-" + s, withdrawal(GHS_12K), "checker-" + s, true);
        assertThat(payoutCount()).isEqualTo(2L);
    }

    @Test
    @DisplayName("The threshold sum can't overflow and is reached at exactly the large payout amount")
    void thresholdArithmetic() {
        assertThat(MerchantPayouts.reachesLargePayout(2_000_000L, 3_000_000L, 5_000_000L)).isTrue();
        assertThat(MerchantPayouts.reachesLargePayout(1_999_999L, 3_000_000L, 5_000_000L)).isFalse();
        assertThat(MerchantPayouts.reachesLargePayout(Long.MAX_VALUE, 1L, 5_000_000L)).isTrue();
        assertThat(MerchantPayouts.reachesLargePayout(0L, 5_000_000L, 5_000_000L)).isTrue();
    }
}
