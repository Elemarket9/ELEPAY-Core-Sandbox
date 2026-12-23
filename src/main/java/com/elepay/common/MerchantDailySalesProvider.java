package com.elepay.common;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Contributes a merchant's paid sales totals for a time window from its owning module
 * without coupling modules across table or optional-module boundaries.
 */
public interface MerchantDailySalesProvider {
    record DailySales(long amountPesewas, int count) {}

    DailySales paidSales(UUID merchantId, OffsetDateTime startInclusive, OffsetDateTime endExclusive);
}
