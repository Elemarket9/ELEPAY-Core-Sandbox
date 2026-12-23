package com.elepay.merchanttools.pos;

import com.elepay.common.ApiException;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * A card sale waiting on a managed reader is a payment in flight: the customer can still tap. While it waits,
 * nothing else may take a payment on the bill, change what it costs, split it or void it. Call with the order
 * row already locked, so a reader sale cannot start between this check and the caller's write.
 */
public final class CardReaderGuard {
    private CardReaderGuard() {}

    public static void requireNoWaitingSale(JdbcClient db, UUID orderId) {
        boolean waiting = db.sql("""
                SELECT EXISTS (SELECT 1 FROM pos_managed_card_sale WHERE order_id = :id AND state = 'WAITING')
                """).param("id", orderId).query(Boolean.class).single();
        if (waiting) {
            throw ApiException.conflict("card_reader_waiting",
                    "A card payment is waiting on the reader. Check or cancel the reader payment first.");
        }
    }
}
