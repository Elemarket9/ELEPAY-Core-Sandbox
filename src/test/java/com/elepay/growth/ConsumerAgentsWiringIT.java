package com.elepay.growth;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.ledger.Ledger;
import com.elepay.wallet.Wallets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

/** Savings goals for customers, the bill catalogue, and the staff agent registry. */
class ConsumerAgentsWiringIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired Ledger ledger;
    @Autowired SavingsGoalsService savings;
    @Autowired com.elepay.identity.KillSwitchService killSwitches;

    private static final List<String> SWITCHES = List.of("consumer-wallet", "growth", "bill-payments", "agent-banking");
    private final Map<String, Boolean> before = new java.util.HashMap<>();

    @org.junit.jupiter.api.BeforeEach void switchOn() {
        for (String k : SWITCHES) {
            before.put(k, killSwitches.isModuleEnabled(k));
            killSwitches.setModuleEnabled(k, true, "test", "test");
        }
    }

    @org.junit.jupiter.api.AfterEach void restore() {
        before.forEach((k, v) -> killSwitches.setModuleEnabled(k, v, "test", "test"));
    }

    @Test void customerSavesWithdrawsAndClosesAGoalWithoutDoubleMoves() {
        var api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String ops = api.token("ops-" + s, "ops");
        String sub = "saver-" + s;
        UUID customer = api.enroll(ops, sub, TestApi.uniquePhone(), "Ama Saver");
        ledger.post(Ledger.Posting.of("savings-it-fund", s, "topup", List.of(
                Ledger.Leg.debit(Ledger.clearing("sandbox"), 10_000L), Ledger.Leg.credit(Wallets.available(customer), 10_000L))));
        String me = api.token(sub);

        var goal = api.call("POST", "/v1/savings-goals", me, null, Map.of("name", "School fees", "targetAmountPesewas", 50_000));
        assertThat(goal.status()).as(goal.body().toString()).isEqualTo(200);
        String id = goal.body().path("id").asString();

        assertThat(api.call("POST", "/v1/savings-goals/" + id + "/deposits", me, null, Map.of("amountPesewas", 4_000)).status())
                .as("an Idempotency-Key is required").isEqualTo(400);
        var dep = api.call("POST", "/v1/savings-goals/" + id + "/deposits", me, "dep-1-" + s, Map.of("amountPesewas", 4_000));
        assertThat(dep.body().path("goalBalancePesewas").asLong()).as(dep.body().toString()).isEqualTo(4_000);
        var retry = api.call("POST", "/v1/savings-goals/" + id + "/deposits", me, "dep-1-" + s, Map.of("amountPesewas", 4_000));
        assertThat(retry.body().path("replay").asBoolean()).isTrue();
        assertThat(retry.body().path("amountPesewas").asLong()).isEqualTo(4_000);
        assertThat(api.call("POST", "/v1/savings-goals/" + id + "/deposits", me, "dep-1-" + s,
                Map.of("amountPesewas", 1_000)).status()).as("changed amount for old key").isEqualTo(409);
        assertThat(api.call("POST", "/v1/savings-goals/" + id + "/withdrawals", me, "dep-1-" + s,
                Map.of("amountPesewas", 4_000)).status()).as("changed action for old key").isEqualTo(409);
        assertThat(ledger.balance(Wallets.available(customer))).isEqualTo(6_000);

        assertThat(api.call("POST", "/v1/savings-goals/" + id + "/deposits", me, "dep-2-" + s, Map.of("amountPesewas", 99_000)).status())
                .as("can't save more than the wallet holds").isIn(400, 409, 422);
        assertThat(api.call("POST", "/v1/savings-goals/" + id + "/withdrawals", me, "wd-0-" + s, Map.of("amountPesewas", 5_000)).status())
                .as("can't take out more than the goal holds").isEqualTo(400);

        var wd = api.call("POST", "/v1/savings-goals/" + id + "/withdrawals", me, "wd-1-" + s, Map.of("amountPesewas", 1_500));
        assertThat(wd.body().path("goalBalancePesewas").asLong()).isEqualTo(2_500);
        var closed = api.call("POST", "/v1/savings-goals/" + id + "/closure", me, "close-" + s, null);
        assertThat(closed.body().path("goalStatus").asString()).isEqualTo("CLOSED");
        var closeRetry = api.call("POST", "/v1/savings-goals/" + id + "/closure", me, "close-" + s, null);
        assertThat(closeRetry.body().path("replay").asBoolean()).isTrue();
        assertThat(closeRetry.body().path("amountPesewas").asLong()).isEqualTo(2_500);
        assertThat(ledger.balance(Wallets.available(customer))).isEqualTo(10_000);
        assertThat(api.call("GET", "/v1/savings-goals", me, null, null).body().size()).isZero();

        // Another customer can't touch this goal.
        String otherSub = "other-" + s;
        api.enroll(ops, otherSub, TestApi.uniquePhone(), "Kofi Other");
        assertThat(api.call("POST", "/v1/savings-goals/" + id + "/withdrawals", api.token(otherSub), "x-" + s,
                Map.of("amountPesewas", 1)).status()).isEqualTo(404);
    }


    @Test void concurrentlyReusedKeyCannotCreditTwoGoals() throws Exception {
        UUID customer = UUID.randomUUID();
        UUID first = savings.createGoal(customer, "First goal", 10_000, 100, null).id();
        UUID second = savings.createGoal(customer, "Second goal", 10_000, 100, null).id();
        ledger.post(Ledger.Posting.of("savings-concurrency-fund", customer.toString(), "topup", List.of(
                Ledger.Leg.debit(Ledger.clearing("sandbox"), 10_000), Ledger.Leg.credit(Wallets.available(customer), 10_000))));
        var start = new java.util.concurrent.CountDownLatch(1);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { start.await(); return savings.deposit(customer, first, 3_000, "one-request"); });
            var b = pool.submit(() -> { start.await(); return savings.deposit(customer, second, 3_000, "one-request"); });
            start.countDown();
            int successful = 0;
            int conflicted = 0;
            for (var future : List.of(a, b)) {
                try {
                    assertThat(future.get(30, java.util.concurrent.TimeUnit.SECONDS).replay()).isFalse();
                    successful++;
                } catch (java.util.concurrent.ExecutionException e) {
                    assertThat(e.getCause()).isInstanceOf(com.elepay.common.ApiException.class)
                            .hasMessageContaining("idempotency");
                    conflicted++;
                }
            }
            assertThat(successful).isEqualTo(1);
            assertThat(conflicted).isEqualTo(1);
        }
        assertThat(savings.listGoals(customer).stream().mapToLong(SavingsGoalsService.GoalView::currentAmountPesewas).sum())
                .isEqualTo(3_000);
        assertThat(ledger.balance(Wallets.available(customer))).isEqualTo(7_000);
        assertThat(ledger.balance(com.elepay.wallet.CustomerDirectory.reserved(customer))).isEqualTo(3_000);
    }

    @Test void emptyGoalClosureIsIdempotent() {
        UUID customer = UUID.randomUUID();
        UUID goal = savings.createGoal(customer, "Empty", 1_000, 100, null).id();
        var first = savings.close(customer, goal, "close-empty");
        var retry = savings.close(customer, goal, "close-empty");
        assertThat(first.goalStatus()).isEqualTo("CLOSED");
        assertThat(first.amountPesewas()).isZero();
        assertThat(retry.replay()).isTrue();
        assertThat(retry.amountPesewas()).isZero();
    }

    @Test void billCatalogueIsReadableByUsers() {
        var api = new TestApi(port);
        var providers = api.call("GET", "/v1/bills/catalog/providers", api.token("u-" + UUID.randomUUID()), null, null);
        assertThat(providers.status()).isEqualTo(200);
        assertThat(providers.body().isArray()).isTrue();
    }

    @Test void agentNeedsASecondPersonToApproveAndRiskCanSuspend() {
        var api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String officerA = api.token("onb-a-" + s, "onboarding_officer");
        String officerB = api.token("onb-b-" + s, "onboarding_officer");
        String risk = api.token("risk-" + s, "risk_compliance");
        String phone = "+233" + (200000000 + Math.floorMod(s.hashCode(), 700000000));
        var body = Map.of("businessName", "Abena Mobile Shop", "proprietorName", "Abena Mensah",
                "ghanaCardNumber", "GHA-123456789-0", "phone", phone, "address", "Adum, near the post office", "city", "Kumasi", "region", "Ashanti");

        assertThat(api.call("POST", "/v1/ops/agents", officerA, null, Map.of("businessName", "X", "proprietorName", "Y",
                "ghanaCardNumber", "12345", "phone", phone)).status()).isEqualTo(400);
        var reg = api.call("POST", "/v1/ops/agents", officerA, null, body);
        assertThat(reg.status()).as(reg.body().toString()).isEqualTo(200);
        assertThat(reg.body().toString()).doesNotContain("GHA-123456789-0").doesNotContain("pin");
        String id = reg.body().path("id").asString();
        assertThat(api.call("POST", "/v1/ops/agents", officerB, null, body).status()).isEqualTo(409);

        assertThat(api.call("POST", "/v1/ops/agents/" + id + "/approval", officerA, null, null).status()).isEqualTo(403);
        var approved = api.call("POST", "/v1/ops/agents/" + id + "/approval", officerB, null, null);
        assertThat(approved.body().path("status").asString()).isEqualTo("ACTIVE");

        assertThat(api.call("POST", "/v1/ops/agents/" + id + "/suspension", officerB, null, Map.of("reason", "x")).status()).isEqualTo(403);
        var suspended = api.call("POST", "/v1/ops/agents/" + id + "/suspension", risk, null, Map.of("reason", "Float shortfall reported"));
        assertThat(suspended.body().path("status").asString()).isEqualTo("SUSPENDED");
        assertThat(api.call("GET", "/v1/ops/agents?status=SUSPENDED", risk, null, null).body().toString()).contains(id);
        assertThat(api.call("GET", "/v1/ops/agents", api.token("u-" + s), null, null).status()).isEqualTo(403);
    }
}
