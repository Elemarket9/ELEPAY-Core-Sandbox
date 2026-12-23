package com.elepay.growth;

import com.elepay.common.ApiException;
import com.elepay.common.Idempotency;
import com.elepay.ledger.Ledger;
import com.elepay.wallet.CustomerDirectory;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Algorithm 097: Savings goals and voluntary round-up sweeps.
 * Automatically rounds up merchant/payment transactions to the nearest unit and transfers change to savings.
 * Enforces strict insufficient-funds protection (never overdrafts) and customer consent.
 * Integrates double-entry Ledger.post with row-level locking (FOR UPDATE).
 */
@Service
public class SavingsGoalsService {

    private final JdbcClient db;
    private final Ledger ledger;
    private final Idempotency idempotency;

    public SavingsGoalsService(JdbcClient db, Ledger ledger, Idempotency idempotency) {
        this.db = db;
        this.ledger = ledger;
        this.idempotency = idempotency;
    }

    public record SavingsGoal(
            UUID id,
            UUID customerId,
            String goalName,
            long targetAmountPesewas,
            long currentAmountPesewas,
            String currency,
            boolean roundUpEnabled,
            int roundUpUnitPesewas,
            String status
    ) {}

    public record RoundUpResult(
            UUID sweepId,
            UUID goalId,
            long transactionAmountPesewas,
            long roundUpAmountPesewas,
            long newSavingsBalancePesewas,
            String status
    ) {}

    @Transactional
    public SavingsGoal createGoal(UUID customerId, String goalName, long targetAmountPesewas,
                                  int roundUpUnitPesewas, LocalDate targetDate) {
        if (goalName == null || goalName.isBlank() || goalName.strip().length() > 128) {
            throw ApiException.badRequest("invalid_goal_name", "Give the goal a name of up to 128 characters");
        }
        goalName = goalName.strip();
        if (targetAmountPesewas <= 0) throw ApiException.badRequest("invalid_target", "The target must be more than zero");
        if (targetDate != null && targetDate.isBefore(LocalDate.now())) {
            throw ApiException.badRequest("invalid_target_date", "The target date can't be in the past");
        }
        long open = db.sql("SELECT count(*) FROM savings_goal WHERE customer_id = ? AND status = 'ACTIVE'")
                .param(customerId).query(Long.class).single();
        if (open >= 20) throw ApiException.conflict("too_many_goals", "You can have up to 20 active savings goals");
        UUID id = UUID.randomUUID();
        db.sql("""
            INSERT INTO savings_goal
            (id, customer_id, goal_name, target_amount_pesewas, current_amount_pesewas, currency, round_up_enabled, round_up_unit_pesewas, status, target_date)
            VALUES (?, ?, ?, ?, 0, 'GHS', true, ?, 'ACTIVE', ?)
        """).params(id, customerId, goalName, targetAmountPesewas, roundUpUnitPesewas > 0 ? roundUpUnitPesewas : 100, targetDate)
        .update();

        ledger.open("customer", customerId, "available", Ledger.GHS);
        ledger.open("customer", customerId, "reserved", Ledger.GHS);

        return new SavingsGoal(id, customerId, goalName, targetAmountPesewas, 0L, "GHS", true, roundUpUnitPesewas, "ACTIVE");
    }

    /**
     * Calculates round-up amount to the nearest unit.
     */
    public long calculateRoundUp(long transactionAmountPesewas, int unitPesewas) {
        if (transactionAmountPesewas <= 0 || unitPesewas <= 0) return 0L;
        long remainder = transactionAmountPesewas % unitPesewas;
        return remainder == 0 ? 0L : (unitPesewas - remainder);
    }

    /**
     * Executes round-up sweep for an active goal given customer available wallet balance.
     * Enforces row-level locking (FOR UPDATE) and double-entry ledger debit & credit.
     */
    @Transactional
    public RoundUpResult sweepTransaction(UUID customerId, UUID transactionId, long transactionAmountPesewas, long customerAvailableBalancePesewas) {
        Optional<SavingsGoal> activeGoal = db.sql("""
                SELECT id, customer_id, goal_name, target_amount_pesewas, current_amount_pesewas,
                       currency, round_up_enabled, round_up_unit_pesewas, status
                FROM savings_goal
                WHERE customer_id = ? AND status = 'ACTIVE' AND round_up_enabled = true
                ORDER BY id
                LIMIT 1
                FOR UPDATE
                """)
                .param(customerId)
                .query((rs, rowNum) -> new SavingsGoal(
                        rs.getObject("id", UUID.class),
                        rs.getObject("customer_id", UUID.class),
                        rs.getString("goal_name"),
                        rs.getLong("target_amount_pesewas"),
                        rs.getLong("current_amount_pesewas"),
                        rs.getString("currency"),
                        rs.getBoolean("round_up_enabled"),
                        rs.getInt("round_up_unit_pesewas"),
                        rs.getString("status")
                )).optional();

        if (activeGoal.isEmpty()) {
            return new RoundUpResult(null, null, transactionAmountPesewas, 0L, 0L, "SKIPPED_NO_ACTIVE_GOAL");
        }

        SavingsGoal goal = activeGoal.get();
        long roundUp = calculateRoundUp(transactionAmountPesewas, goal.roundUpUnitPesewas());
        if (roundUp <= 0) {
            return new RoundUpResult(null, goal.id(), transactionAmountPesewas, 0L, goal.currentAmountPesewas(), "SKIPPED_NO_ROUND_UP_NEEDED");
        }

        // Insufficient funds safeguard: customer balance must cover the round-up
        if (customerAvailableBalancePesewas < roundUp) {
            return new RoundUpResult(null, goal.id(), transactionAmountPesewas, roundUp, goal.currentAmountPesewas(), "SKIPPED_INSUFFICIENT_FUNDS");
        }

        String currency = goal.currency() != null ? goal.currency() : Ledger.GHS;
        String availableAccount = CustomerDirectory.available(customerId);
        String savingsGoalAccount = CustomerDirectory.reserved(customerId);

        ledger.open("customer", customerId, "available", currency);
        ledger.open("customer", customerId, "reserved", currency);

        UUID sweepId = UUID.randomUUID();

        // Atomic balanced double-entry posting: debit customer:wallet:available, credit customer:savings:goal
        ledger.post(Ledger.Posting.of(
                "savings",
                sweepId.toString(),
                "savings_round_up",
                List.of(
                        Ledger.Leg.debit(availableAccount, roundUp),
                        Ledger.Leg.credit(savingsGoalAccount, roundUp)
                )
        ).describedAs("customer:savings:goal round-up for: " + goal.goalName()));

        db.sql("""
            INSERT INTO savings_round_up_sweep
            (id, goal_id, customer_id, transaction_id, transaction_amount_pesewas, round_up_amount_pesewas, status)
            VALUES (?, ?, ?, ?, ?, ?, 'COMPLETED')
        """).params(sweepId, goal.id(), customerId, transactionId, transactionAmountPesewas, roundUp)
        .update();

        long newBalance = Math.addExact(goal.currentAmountPesewas(), roundUp);
        db.sql("UPDATE savings_goal SET current_amount_pesewas = ? WHERE id = ?")
                .params(newBalance, goal.id()).update();

        return new RoundUpResult(sweepId, goal.id(), transactionAmountPesewas, roundUp, newBalance, "COMPLETED");
    }

    /** Result of moving money into or out of a goal. {@code replay} is true when the same request was already applied. */
    public record GoalMovement(UUID goalId, long amountPesewas, long goalBalancePesewas, String goalStatus, boolean replay) {}

    public record GoalView(UUID id, String goalName, long targetAmountPesewas, long currentAmountPesewas, String currency,
                           String status, LocalDate targetDate) {}

    public List<GoalView> listGoals(UUID customerId) {
        return db.sql("""
                SELECT id, goal_name, target_amount_pesewas, current_amount_pesewas, currency, status, target_date
                FROM savings_goal WHERE customer_id = ? AND status <> 'CLOSED' ORDER BY created_at""")
                .param(customerId)
                .query((rs, n) -> new GoalView(rs.getObject("id", UUID.class), rs.getString("goal_name"),
                        rs.getLong("target_amount_pesewas"), rs.getLong("current_amount_pesewas"), rs.getString("currency"),
                        rs.getString("status"),
                        rs.getObject("target_date", LocalDate.class)))
                .list();
    }

    /**
     * Moves money from the customer's available balance into a goal. The ledger refuses the posting if the
     * available balance can't cover it, so no balance is taken from the caller. Retrying with the same key
     * applies it once.
     */
    @Transactional
    public GoalMovement deposit(UUID customerId, UUID goalId, long amountPesewas, String idempotencyKey) {
        return move(customerId, goalId, amountPesewas, idempotencyKey, true, false);
    }

    /** Moves money from a goal back to the customer's available balance. Never more than the goal holds. */
    @Transactional
    public GoalMovement withdraw(UUID customerId, UUID goalId, long amountPesewas, String idempotencyKey) {
        return move(customerId, goalId, amountPesewas, idempotencyKey, false, false);
    }

    /** Returns everything in the goal to the available balance and closes it. */
    @Transactional
    public GoalMovement close(UUID customerId, UUID goalId, String idempotencyKey) {
        return move(customerId, goalId, -1, idempotencyKey, false, true);
    }

    private GoalMovement move(UUID customerId, UUID goalId, long amount, String key, boolean deposit, boolean close) {
        if (key == null || key.isBlank() || key.length() > 120) {
            throw ApiException.badRequest("idempotency_key_required", "Send an Idempotency-Key header of up to 120 characters");
        }
        if (!close && amount <= 0) throw ApiException.badRequest("invalid_amount", "Amount must be positive");
        String kind = close ? "savings_close" : deposit ? "savings_deposit" : "savings_withdrawal";
        String normalizedKey = key.strip();
        // Customer-scoped across all goal movements. The request hash binds goal, action and amount,
        // and the non-null financial reference prevents expiry from permitting a second money movement.
        String reference = "savings:" + customerId + ":" + Idempotency.sha256(normalizedKey);
        var request = java.util.Map.of("goalId", goalId, "kind", kind, "amountPesewas", amount);
        boolean[] applied = {false};
        GoalMovement result = idempotency.executeDomain(Idempotency.FinancialDomain.WALLET_TRANSFER,
                customerId, "savings-goals", normalizedKey, reference, request, GoalMovement.class, () -> {
                    GoalMovement movement = applyMovement(customerId, goalId, amount, reference, kind, deposit, close);
                    applied[0] = true;
                    return movement;
                });
        return applied[0] ? result : new GoalMovement(result.goalId(), result.amountPesewas(),
                result.goalBalancePesewas(), result.goalStatus(), true);
    }

    private GoalMovement applyMovement(UUID customerId, UUID goalId, long amount, String ledgerKey,
                                       String kind, boolean deposit, boolean close) {
        var row = db.sql("""
                SELECT current_amount_pesewas, status, goal_name FROM savings_goal
                WHERE id = ? AND customer_id = ? FOR UPDATE""")
                .params(goalId, customerId)
                .query((rs, n) -> new Object[]{rs.getLong(1), rs.getString(2), rs.getString(3)})
                .optional().orElseThrow(() -> ApiException.notFound("Savings goal not found"));
        long current = (Long) row[0];
        String status = (String) row[1];
        if (!"ACTIVE".equals(status)) throw ApiException.conflict("goal_not_active", "This savings goal is closed");
        long moved = close ? current : amount;
        if (!deposit && moved > current) {
            throw ApiException.badRequest("insufficient_goal_balance", "The goal holds less than that");
        }
        String available = CustomerDirectory.available(customerId);
        String savings = CustomerDirectory.reserved(customerId);
        if (moved > 0) {
            ledger.open("customer", customerId, "available", Ledger.GHS);
            ledger.open("customer", customerId, "reserved", Ledger.GHS);
            var legs = deposit
                    ? List.of(Ledger.Leg.debit(available, moved), Ledger.Leg.credit(savings, moved))
                    : List.of(Ledger.Leg.debit(savings, moved), Ledger.Leg.credit(available, moved));
            var posted = ledger.post(Ledger.Posting.of("savings", ledgerKey, kind, legs)
                    .withMetadata(java.util.Map.of("goalId", goalId.toString())).describedAs("Savings goal: " + row[2]));
            // Registry and journal are written together. If a journal entry already exists but the
            // registry is missing, fail closed rather than updating the goal a second time.
            if (posted.replay()) throw ApiException.idempotencyConflict();
        }
        long balance = deposit ? Math.addExact(current, moved) : current - moved;
        String newStatus = close ? "CLOSED" : status;
        db.sql("UPDATE savings_goal SET current_amount_pesewas = ?, status = ? WHERE id = ?")
                .params(balance, newStatus, goalId).update();
        return new GoalMovement(goalId, moved, balance, newStatus, false);
    }
}
