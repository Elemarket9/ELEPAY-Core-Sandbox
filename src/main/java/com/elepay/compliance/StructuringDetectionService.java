package com.elepay.compliance;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Structuring (smurfing) detection engine (Algorithm 044).
 * Identifies transaction splitting patterns designed to evade regulatory
 * Cash Transaction Reporting (CTR) thresholds (e.g. Bank of Ghana / FIC 20,000 GHS threshold)
 * across configurable rolling time windows.
 */
public class StructuringDetectionService {

    public record TransactionRecord(
            UUID transactionId,
            UUID customerId,
            long amountPesewas,
            String currency,
            Instant timestamp
    ) {}

    public record StructuringAlert(
            UUID caseId,
            String caseNumber,
            UUID customerId,
            long aggregatePesewas,
            long reportingThresholdPesewas,
            int transactionCount,
            double structuringConfidence,
            List<UUID> transactionIds,
            Instant detectedAt
    ) {}

    private final JdbcClient db;
    private final long reportingThresholdPesewas; // Default: 20,000 GHS = 2,000,000 pesewas
    private final Duration rollingWindow;         // Default: 24 hours
    private final double smurfRatioMin;           // 0.70 of threshold
    private final double smurfRatioMax;           // 0.99 of threshold
    private final int minTxnCount;                // Minimum 3 transactions

    private com.elepay.common.SettingValues liveSettings;
    private AlertPrioritizationService alertPrioritization;
    private tools.jackson.databind.ObjectMapper json = new tools.jackson.databind.ObjectMapper();
    private volatile String defaultCurrency = "GHS";

    /** Business thresholds are console settings (maker-checker), not environment variables. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlatformSettings(com.elepay.common.PlatformSettings platformSettings) {
        this.liveSettings = platformSettings;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDefaultCurrency(@org.springframework.beans.factory.annotation.Value("${elepay.currency.default:GHS}") String currency) {
        if (currency != null && !currency.isBlank()) {
            this.defaultCurrency = currency.strip().toUpperCase(java.util.Locale.ROOT);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAlertPrioritizationService(AlertPrioritizationService alertPrioritization) {
        this.alertPrioritization = alertPrioritization;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setObjectMapper(tools.jackson.databind.ObjectMapper json) {
        if (json != null) this.json = json;
    }

    private Duration rollingWindow() {
        return liveSettings != null ? Duration.ofHours(liveSettings.getLong(ComplianceSettings.STRUCTURING_WINDOW_HOURS))
                : rollingWindow;
    }

    private long reportingThresholdPesewas() {
        return liveSettings != null ? liveSettings.getLong(ComplianceSettings.STRUCTURING_THRESHOLD) : reportingThresholdPesewas;
    }

    private double smurfRatioMin() {
        return liveSettings != null ? liveSettings.getDouble(ComplianceSettings.SMURF_RATIO_MIN) : smurfRatioMin;
    }

    private double smurfRatioMax() {
        return liveSettings != null ? liveSettings.getDouble(ComplianceSettings.SMURF_RATIO_MAX) : smurfRatioMax;
    }

    private int minTxnCount() {
        return liveSettings != null ? (int) liveSettings.getLong(ComplianceSettings.STRUCTURING_MIN_COUNT) : minTxnCount;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public StructuringDetectionService(JdbcClient db) {
        this(db, 2_000_000L, Duration.ofHours(24), 0.70, 0.99, 3);
    }

    public StructuringDetectionService(
            JdbcClient db,
            long reportingThresholdPesewas,
            Duration rollingWindow,
            double smurfRatioMin,
            double smurfRatioMax,
            int minTxnCount
    ) {
        this.db = db;
        this.reportingThresholdPesewas = reportingThresholdPesewas;
        this.rollingWindow = rollingWindow;
        this.smurfRatioMin = smurfRatioMin;
        this.smurfRatioMax = smurfRatioMax;
        this.minTxnCount = minTxnCount;
    }

    public StructuringAlert evaluateCustomerTransactions(UUID customerId, List<TransactionRecord> transactions) {
        return evaluateCustomerTransactions(customerId, transactions, "customer");
    }

    /** As above for a subject type; at most one open structuring case per subject per rolling window. */
    public StructuringAlert evaluateCustomerTransactions(UUID customerId, List<TransactionRecord> transactions,
                                                         String subjectType) {
        Objects.requireNonNull(customerId, "customerId cannot be null");
        int minCount = Math.max(2, minTxnCount());
        if (transactions == null || transactions.size() < minCount) {
            return null;
        }

        Instant now = Instant.now();
        Instant windowStart = now.minus(rollingWindow());

        String cur = defaultCurrency;
        // Filter transactions in rolling window for configured monitoring currency
        List<TransactionRecord> windowTxns = transactions.stream()
                .filter(t -> t.customerId().equals(customerId))
                .filter(t -> t.timestamp().isAfter(windowStart))
                .filter(t -> cur.equalsIgnoreCase(t.currency()))
                .toList();

        if (windowTxns.size() < minCount) {
            return null;
        }

        long totalPesewas = 0;
        int subThresholdCount = 0;
        long lowerBound = (long) (reportingThresholdPesewas() * smurfRatioMin());
        long upperBound = (long) (reportingThresholdPesewas() * smurfRatioMax());
        List<UUID> matchedTxnIds = new ArrayList<>();

        for (TransactionRecord t : windowTxns) {
            totalPesewas += t.amountPesewas();
            matchedTxnIds.add(t.transactionId());
            if (t.amountPesewas() >= lowerBound && t.amountPesewas() <= upperBound) {
                subThresholdCount++;
            }
        }

        // Smurfing Pattern 1: Multiple individual transactions clustered just below the threshold
        boolean patternJustBelowThreshold = subThresholdCount >= minCount;
        // Smurfing Pattern 2: Aggregate volume exceeds CTR reporting threshold while each individual tx < threshold
        boolean patternAggregateExceeded = totalPesewas >= reportingThresholdPesewas()
                && windowTxns.stream().allMatch(t -> t.amountPesewas() < reportingThresholdPesewas());

        if (!patternJustBelowThreshold && !patternAggregateExceeded) {
            return null;
        }

        double confidence = 0.50;
        if (patternJustBelowThreshold) confidence += 0.25;
        if (patternAggregateExceeded) confidence += 0.25;
        confidence = Math.min(1.0, confidence);

        if (db != null) {
            boolean open = db.sql("""
                    SELECT EXISTS (SELECT 1 FROM compliance_case
                                   WHERE customer_id = ? AND case_type = 'STRUCTURING'
                                     AND status IN ('OPEN', 'INVESTIGATING')
                                     AND created_at > ?)""")
                    .params(customerId, java.sql.Timestamp.from(windowStart)).query(Boolean.class).single();
            if (open) return null;
        }
        UUID caseId = UUID.randomUUID();
        String caseNumber = CaseNumbers.next(db, "STRUC");
        StructuringAlert alert = new StructuringAlert(
                caseId,
                caseNumber,
                customerId,
                totalPesewas,
                reportingThresholdPesewas(),
                windowTxns.size(),
                confidence,
                matchedTxnIds,
                now
        );

        if (db != null) {
            // No catch: a structuring case that was not stored must not look as if it was.
            String evidence = serializeEvidence(reportingThresholdPesewas(), totalPesewas, windowTxns.size(), matchedTxnIds);
            AlertPrioritizationService prioritizer = alertPrioritization != null
                    ? alertPrioritization : new AlertPrioritizationService(null);
            var breakdown = prioritizer.calculateScore("HIGH", totalPesewas, confidence, now);
            db.sql("""
                INSERT INTO compliance_case
                (id, case_number, case_type, customer_id, subject_type, priority, priority_score, exposure_amount_pesewas, confidence_score, triggered_rule, status, evidence_payload, created_at, updated_at)
                VALUES (?, ?, 'STRUCTURING', ?, ?, ?, ?, ?, ?, 'SMURFING_ROLLING_WINDOW', 'OPEN', ?, now(), now())
                """)
                .params(caseId, caseNumber, customerId, subjectType == null ? "customer" : subjectType,
                        breakdown.calculatedTier().name(), breakdown.totalScore(),
                        totalPesewas, confidence, evidence)
                .update();
        }

        return alert;
    }

    String serializeEvidence(long threshold, long total, int txnCount, List<UUID> txnIds) {
        return json.writeValueAsString(java.util.Map.of(
                "threshold", threshold,
                "total", total,
                "txnCount", txnCount,
                "txns", txnIds.stream().map(UUID::toString).toList()
        ));
    }
}
