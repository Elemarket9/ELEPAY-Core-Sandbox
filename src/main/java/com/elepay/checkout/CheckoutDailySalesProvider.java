package com.elepay.checkout;

import com.elepay.common.MerchantDailySalesProvider;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Contributes paid checkout allocation totals for a merchant within a time window. */
@Component
class CheckoutDailySalesProvider implements MerchantDailySalesProvider {
    private final JdbcClient db;

    CheckoutDailySalesProvider(JdbcClient db) {
        this.db = db;
    }

    @Override
    public DailySales paidSales(UUID merchantId, OffsetDateTime startInclusive, OffsetDateTime endExclusive) {
        var row = db.sql("""
                SELECT COALESCE(SUM(ca.amount - ca.refunded), 0),
                       COUNT(DISTINCT c.id) FILTER (WHERE ca.amount > ca.refunded)::int
                FROM checkout c
                JOIN checkout_allocation ca ON ca.checkout_id = c.id
                WHERE ca.merchant_id = :m
                  AND c.status = 'paid'
                  AND COALESCE(c.paid_at, c.created_at) >= :dayStart
                  AND COALESCE(c.paid_at, c.created_at) < :dayEnd""")
                .param("m", merchantId)
                .param("dayStart", startInclusive)
                .param("dayEnd", endExclusive)
                .query((rs, i) -> new long[]{rs.getLong(1), rs.getInt(2)})
                .single();
        return new DailySales(row[0], Math.toIntExact(row[1]));
    }
}
