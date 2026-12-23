package com.elepay.bills;

import com.elepay.common.ApiException;
import com.elepay.ledger.Ledger;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.*;

/**
 * Bulk airtime is intentionally unavailable until the batch flow supports real carrier
 * delivery acknowledgements, durable submission and reconciliation. Configuration alone
 * cannot prove delivery; never debit a wallet or report a purchase as completed here.
 */
@Service
public class BulkAirtimeBatchEngine {

    public record AirtimeBatchItem(
            String recipientPhone,
            String network,
            long amountPesewas,
            String itemReference
    ) {}

    public record BatchItemOutcome(
            UUID transactionId,
            String recipientPhone,
            String network,
            long amountPesewas,
            String itemReference,
            boolean success,
            String status
    ) {}

    public record BulkBatchResult(
            UUID batchId,
            String batchReference,
            UUID sponsorCustomerId,
            int totalCount,
            int successCount,
            int failureCount,
            long totalAmountPesewas,
            UUID ledgerTxId,
            List<BatchItemOutcome> itemOutcomes,
            OffsetDateTime executedAt
    ) {}

    public static final String AIRTIME_CLEARING_ACCOUNT = "system:clearing:airtime:GHS";

    // Keep the existing injection contract while the batch implementation is disabled.
    public BulkAirtimeBatchEngine(JdbcClient db, Ledger ledger, CarrierIntegrationClient carriers) {}

    @Transactional
    public BulkBatchResult processBatch(UUID sponsorCustomerId, String batchReference, List<AirtimeBatchItem> items) {
        if (items == null || items.isEmpty()) {
            throw new IllegalArgumentException("Batch must contain at least one airtime recipient");
        }
        throw new ApiException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "airtime_provider_not_connected",
                "Bulk airtime purchases are not available yet");
    }
}
