package com.elepay.merchanttools.restaurant;

import com.elepay.common.ApiException;
import com.elepay.common.OpsQueue;
import com.elepay.merchant.MerchantAccess;
import com.elepay.merchanttools.pos.CardReaderGuard;
import com.elepay.merchanttools.pos.PosCashierService;
import com.elepay.merchanttools.pos.PosOrderService;
import com.elepay.merchanttools.pos.PosVoidDiscountService;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * When the kitchen cancels food ("out of jollof"), guests must not be charged for what will never arrive.
 *
 * <ul>
 *   <li>Nothing paid yet: the cancelled dishes come off the bill. If nothing is left on it, the order is voided
 *       and its table freed, so the waiter can take a new order.</li>
 *   <li>Managed card reader waiting: leave both the ticket and bill alone until the reader has an outcome.</li>
 *   <li>Other payments under way or already taken: the bill is left alone and a person is asked to decide on a
 *       refund. No money moves from here.</li>
 * </ul>
 *
 * Taking dishes off a bill is a void, and every other void at the till needs a manager. So the bill changes only
 * when a merchant owner or admin cancels, or the request carries a manager's badge and PIN. Otherwise the kitchen's
 * cancel still stands but the bill is left for a manager to void at the till. Without this a cashier could send any
 * dishes to the kitchen and cancel them to take them off a bill with no PIN (audit 2026-12-20, M1).
 */
@Service
public class KitchenCancellation {
    private final JdbcClient db;
    private final KdsService kitchen;
    private final PosOrderService orders;
    private final PosVoidDiscountService bills;
    private final OpsQueue ops;
    private final PosCashierService cashiers;
    /** A refused bill change is undone on its own, so the kitchen's cancel still stands. */
    private final TransactionTemplate savepoint;

    public KitchenCancellation(JdbcClient db, KdsService kitchen, PosOrderService orders, PosVoidDiscountService bills,
                               OpsQueue ops, PosCashierService cashiers, PlatformTransactionManager tm) {
        this.db = db;
        this.kitchen = kitchen;
        this.orders = orders;
        this.bills = bills;
        this.ops = ops;
        this.cashiers = cashiers;
        this.savepoint = new TransactionTemplate(tm);
        this.savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }

    /** Who may take the cancelled dishes off the bill: the manager's cashier id (if any) and name. */
    record BillApproval(UUID approvedBy, String approvedByName) {}

    BillApproval billApproval(MerchantAccess.Access caller, String managerBadgeNumber, String managerPin) {
        if (managerPin != null && !managerPin.isBlank()) {
            PosCashierService.Cashier manager = cashiers.verifyManagerPin(caller.merchantId(), managerBadgeNumber, managerPin);
            return new BillApproval(manager.id(), manager.name());
        }
        boolean person = caller.actor() != null && !caller.actor().isApiKey();
        if (person && ("owner".equals(caller.role()) || "admin".equals(caller.role()))) {
            return new BillApproval(null, caller.actor().subject());
        }
        return null;
    }

    @Transactional
    public KdsService.BumpResult cancel(UUID ticketId, String actionId, String reason, MerchantAccess.Access caller,
                                        String managerBadgeNumber, String managerPin) {
        // A wrong PIN refuses the whole cancel before anything changes, so it can be retried.
        BillApproval approval = billApproval(caller, managerBadgeNumber, managerPin);
        UUID orderId = db.sql("SELECT order_id FROM restaurant_kds_ticket WHERE id = :id").param("id", ticketId)
                .query((rs, i) -> java.util.Optional.ofNullable(rs.getObject(1, UUID.class))).optional()
                .flatMap(o -> o).orElse(null);
        // The order first, then its tickets: the same sequence as voiding at the till, so neither waits on the other.
        if (orderId != null) {
            db.sql("SELECT id FROM pos_order WHERE id = :id FOR UPDATE").param("id", orderId).query(UUID.class).optional();
            // Reject before updating tickets so the same kitchen action can be retried once the reader settles.
            CardReaderGuard.requireNoWaitingSale(db, orderId);
        }
        KdsService.BumpResult result = kitchen.cancel(ticketId, actionId, reason);
        if (orderId == null || !result.applied()) return result;

        String why = reason == null || reason.isBlank() ? "Cancelled by the kitchen" : "Kitchen: " + reason.strip();
        if (approval == null) {
            // The food stops, but the bill waits for a manager to void the dishes at the till. Until then it cannot
            // be paid, and the managers are told (restaurant audit 2026-12-20).
            var order = orders.getOrder(orderId).orElseThrow();
            ops.raise("kitchen_cancel_needs_manager", "medium", "pos_order:" + orderId + ":" + ticketId, Map.of(
                    "merchantId", order.merchantId().toString(),
                    "orderNumber", order.orderNumber(),
                    "reason", why));
            followLiveTicket(orderId, ticketId);
            return result;
        }
        try {
            savepoint.executeWithoutResult(tx -> bills.removeCancelledDishes(orderId, ticketId, why,
                    approval.approvedBy(), approval.approvedByName()));
        } catch (ApiException e) {
            var order = orders.getOrder(orderId).orElseThrow();
            if (!"VOIDED".equals(order.status())) {
                ops.raise("kitchen_cancelled_paid_order", "high", "pos_order:" + orderId + ":" + ticketId, Map.of(
                        "merchantId", order.merchantId().toString(),
                        "orderNumber", order.orderNumber(),
                        "status", order.status(),
                        "paidPesewas", String.valueOf(order.paidPesewas()),
                        "totalPesewas", String.valueOf(order.totalPesewas()),
                        "reason", why));
            }
        }
        followLiveTicket(orderId, ticketId);
        return result;
    }

    private void followLiveTicket(UUID orderId, UUID ticketId) {
        // The waiter follows the newest round that is still coming, not the cancelled one.
        db.sql("""
                UPDATE restaurant_waiter_order w SET ticket_id = live.id
                FROM (SELECT id FROM restaurant_kds_ticket WHERE order_id = :o AND status <> 'CANCELLED'
                      ORDER BY created_at DESC, id DESC LIMIT 1) live
                WHERE w.order_id = :o AND w.ticket_id = :t
                """).param("o", orderId).param("t", ticketId).update();
    }
}
