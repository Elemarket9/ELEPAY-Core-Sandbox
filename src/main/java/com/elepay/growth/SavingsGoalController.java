package com.elepay.growth;

import com.elepay.identity.Actor;
import com.elepay.wallet.Wallets;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

/**
 * Customers set money aside in savings goals inside their wallet. Money stays theirs and counts toward their
 * holding limit. Moving it between the available balance and a goal needs an Idempotency-Key, so a retried tap
 * moves money once. Behind the main-admin {@code growth} switch and the consumer wallet.
 */
@RestController
@RequestMapping("/v1/savings-goals")
class SavingsGoalController {
    private final SavingsGoalsService goals;
    private final Wallets wallets;

    SavingsGoalController(SavingsGoalsService goals, Wallets wallets) {
        this.goals = goals;
        this.wallets = wallets;
    }

    record CreateGoalRequest(String name, Long targetAmountPesewas, LocalDate targetDate) {}

    record AmountRequest(Long amountPesewas) {}

    @GetMapping
    public List<SavingsGoalsService.GoalView> listSavingsGoals() {
        return goals.listGoals(wallets.customer(Actor.current()));
    }

    @PostMapping
    public SavingsGoalsService.GoalView createSavingsGoal(@RequestBody CreateGoalRequest req) {
        UUID customer = wallets.customer(Actor.current());
        var goal = goals.createGoal(customer, req.name(), req.targetAmountPesewas() == null ? 0 : req.targetAmountPesewas(),
                100, req.targetDate());
        return goals.listGoals(customer).stream().filter(g -> g.id().equals(goal.id())).findFirst().orElseThrow();
    }

    @PostMapping("/{goalId}/deposits")
    public SavingsGoalsService.GoalMovement depositToSavingsGoal(@PathVariable UUID goalId, @RequestBody AmountRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return goals.deposit(wallets.customer(Actor.current()), goalId, amount(req), key);
    }

    @PostMapping("/{goalId}/withdrawals")
    public SavingsGoalsService.GoalMovement withdrawFromSavingsGoal(@PathVariable UUID goalId, @RequestBody AmountRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return goals.withdraw(wallets.customer(Actor.current()), goalId, amount(req), key);
    }

    @PostMapping("/{goalId}/closure")
    public SavingsGoalsService.GoalMovement closeSavingsGoal(@PathVariable UUID goalId,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return goals.close(wallets.customer(Actor.current()), goalId, key);
    }

    private static long amount(AmountRequest req) {
        return req == null || req.amountPesewas() == null ? 0 : req.amountPesewas();
    }
}
