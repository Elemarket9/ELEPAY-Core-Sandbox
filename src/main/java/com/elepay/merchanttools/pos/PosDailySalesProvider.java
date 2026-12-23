package com.elepay.merchanttools.pos;

import com.elepay.common.MerchantDailySalesProvider;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Contributes paid POS order totals not already linked to a checkout allocation. */
@Component
class PosDailySalesProvider implements MerchantDailySalesProvider {
    private final JdbcClient db;

    PosDailySalesProvider(JdbcClient db) {
        this.db = db;
    }

    @Override
    public DailySales paidSales(UUID merchantId, OffsetDateTime startInclusive, OffsetDateTime endExclusive) {
        var row = db.sql("""
                WITH per_order AS (
                    SELECT net.order_id, SUM(net.amount_pesewas) AS net_amount
                    FROM (
                        SELECT p.order_id, p.amount_pesewas
                        FROM pos_tender_payment p
                        JOIN pos_order o ON o.id = p.order_id
                        WHERE o.merchant_id = :m
                          AND p.status IN ('SUCCESS', 'REFUNDED', 'EXTERNAL_REFUND_REQUIRED')
                          AND p.created_at >= :dayStart
                          AND p.created_at < :dayEnd
                          AND NOT EXISTS (
                              SELECT 1 FROM pos_checkout_link pcl
                              WHERE pcl.order_id = o.id AND pcl.status = 'applied'
                          )
                        UNION ALL
                        SELECT p.order_id, -p.amount_pesewas
                        FROM pos_tender_payment p
                        JOIN pos_order o ON o.id = p.order_id
                        WHERE o.merchant_id = :m
                          AND p.status = 'REFUNDED'
                          AND p.refunded_at >= :dayStart
                          AND p.refunded_at < :dayEnd
                          AND NOT EXISTS (
                              SELECT 1 FROM pos_checkout_link pcl
                              WHERE pcl.order_id = o.id AND pcl.status = 'applied'
                          )
                    ) net
                    GROUP BY net.order_id
                )
                SELECT COALESCE(SUM(net_amount), 0), COUNT(*) FILTER (WHERE net_amount > 0)::int
                FROM per_order""")
                .param("m", merchantId)
                .param("dayStart", startInclusive)
                .param("dayEnd", endExclusive)
                .query((rs, i) -> new long[]{rs.getLong(1), rs.getInt(2)})
                .single();
        return new DailySales(row[0], Math.toIntExact(row[1]));
    }
}
