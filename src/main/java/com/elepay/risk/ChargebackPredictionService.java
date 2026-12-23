package com.elepay.risk;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

/**
 * Algorithm 036: Chargeback prediction.
 * Estimates dispute and chargeback risk using a calibrated probability model prior to merchant
 * settlement, calculating expected financial loss and issuing automated settlement hold/reserve actions.
 */
@Service
public class ChargebackPredictionService {

    private static final Map<String, Long> DEFAULT_DISPUTE_FEES = Map.of(
            "GHS", 1_500L,       // 15.00 GHS in pesewas
            "USD", 1_500L,       // 15.00 USD in cents
            "EUR", 1_500L,       // 15.00 EUR in cents
            "GBP", 1_200L,       // 12.00 GBP in pence
            "NGN", 500_000L,     // 5,000.00 NGN in kobo
            "KES", 150_000L,     // 1,500.00 KES in cents
            "ZAR", 25_000L       // 250.00 ZAR in cents
    );
    private static final Map<String, Long> DEFAULT_HIGH_AMOUNT_THRESHOLDS = Map.of(
            "GHS", 500_000L,     // 5,000.00 GHS
            "USD", 35_000L,      // $350.00
            "EUR", 35_000L,      // €350.00
            "GBP", 30_000L,      // £300.00
            "NGN", 50_000_000L,  // 500,000.00 NGN
            "KES", 5_000_000L,   // 50,000.00 KES
            "ZAR", 600_000L      // 6,000.00 ZAR
    );

    private volatile Map<String, Long> disputeFees = DEFAULT_DISPUTE_FEES;
    private volatile Map<String, Long> highAmountThresholds = DEFAULT_HIGH_AMOUNT_THRESHOLDS;
    private volatile long defaultDisputeFeeMinorUnits = 1_500L;
    private volatile long defaultHighAmountMinorUnits = 500_000L;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDisputeFeesCsv(@org.springframework.beans.factory.annotation.Value("${elepay.risk.chargeback.dispute-fees:}") String csv) {
        if (csv != null && !csv.isBlank()) {
            this.disputeFees = parseCurrencyAmounts(csv, DEFAULT_DISPUTE_FEES);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setHighAmountThresholdsCsv(@org.springframework.beans.factory.annotation.Value("${elepay.risk.chargeback.high-amount-thresholds:}") String csv) {
        if (csv != null && !csv.isBlank()) {
            this.highAmountThresholds = parseCurrencyAmounts(csv, DEFAULT_HIGH_AMOUNT_THRESHOLDS);
        }
    }

    public static Map<String, Long> parseCurrencyAmounts(String csv, Map<String, Long> defaults) {
        var parsed = new java.util.HashMap<>(defaults);
        for (String pair : csv.split(",")) {
            String trimmed = pair.trim();
            if (trimmed.isEmpty()) continue;
            int eq = trimmed.indexOf('=');
            if (eq <= 0 || eq == trimmed.length() - 1) continue;
            String cur = trimmed.substring(0, eq).trim().toUpperCase(java.util.Locale.ROOT);
            long amount = Long.parseLong(trimmed.substring(eq + 1).trim());
            if (amount > 0) parsed.put(cur, amount);
        }
        return Map.copyOf(parsed);
    }

    public long getDisputeFeeForCurrency(String currency) {
        if (currency == null || currency.isBlank()) {
            return defaultDisputeFeeMinorUnits;
        }
        String cur = currency.toUpperCase(java.util.Locale.ROOT).trim();
        Long fee = disputeFees.get(cur);
        if (fee != null) {
            return fee;
        }
        // Try looking up dynamic FX rate from fx_rate_source (GHS -> target currency)
        try {
            Double rate = db.sql("""
                    SELECT mid_rate FROM fx_rate_source
                    WHERE source_currency = 'GHS' AND destination_currency = :cur
                    ORDER BY captured_at DESC LIMIT 1""")
                    .param("cur", cur)
                    .query(Double.class)
                    .optional()
                    .orElse(null);
            if (rate != null && rate > 0) {
                return Math.round(defaultDisputeFeeMinorUnits * rate);
            }
        } catch (Exception e) {
            // Rate table missing or unreadable: use the GHS default, but say so.
            org.slf4j.LoggerFactory.getLogger(ChargebackPredictionService.class)
                    .warn("FX rate lookup for chargeback threshold failed; using default: {}", e.getMessage());
        }
        return defaultDisputeFeeMinorUnits;
    }

    public long getHighAmountThresholdMinorUnits(String currency) {
        if (currency == null || currency.isBlank()) {
            return defaultHighAmountMinorUnits;
        }
        String cur = currency.toUpperCase(java.util.Locale.ROOT).trim();
        Long threshold = highAmountThresholds.get(cur);
        return threshold != null ? threshold : defaultHighAmountMinorUnits;
    }

    private final JdbcClient db;

    public ChargebackPredictionService(JdbcClient db) {
        this.db = db;
    }

    public enum SettlementAction {
        CLEAR,
        DELAY_SETTLEMENT,
        REQUIRE_RESERVE,
        HOLD_AND_REVIEW
    }

    public record PaymentRiskProfile(
            String paymentId,
            String merchantId,
            String mcc,
            long amountMinorUnits,
            String currency,
            boolean isCrossBorderCard,
            String threeDsStatus, // FRICTIONLESS, CHALLENGED, EXEMPTED, NONE
            double merchantHistoricalDisputeRate,
            int buyerDisputeHistoryCount
    ) {}

    public record ChargebackAssessment(
            String paymentId,
            String merchantId,
            double calibratedProbability,
            long expectedLossMinorUnits,
            SettlementAction recommendedAction,
            String decisionExplanation,
            OffsetDateTime predictedAt
    ) {}

    @Transactional
    public ChargebackAssessment predictChargeback(PaymentRiskProfile profile) {
        OffsetDateTime now = OffsetDateTime.now();

        // Base calibrated log-odds prior for general chargeback rate (~0.8% baseline)
        double z = -4.8;

        // MCC Category risk
        if ("7995".equals(profile.mcc()) || "5734".equals(profile.mcc()) || "4816".equals(profile.mcc())) {
            z += 1.2; // Higher dispute categories (gaming, digital software, cyberlockers)
        } else if ("5411".equals(profile.mcc()) || "5541".equals(profile.mcc())) {
            z -= 0.6; // Grocery, fuel (low dispute categories)
        }

        // Cross border card mismatch
        if (profile.isCrossBorderCard()) {
            z += 0.8;
        }

        // 3-D Secure protection
        if ("CHALLENGED".equalsIgnoreCase(profile.threeDsStatus())) {
            z -= 1.5; // Strong liability shift to issuer
        } else if ("FRICTIONLESS".equalsIgnoreCase(profile.threeDsStatus())) {
            z -= 0.8; // Authenticated frictionless
        } else if ("NONE".equalsIgnoreCase(profile.threeDsStatus())) {
            z += 1.8; // No 3DS: maximum merchant liability
        }

        // Merchant historical dispute rate
        if (profile.merchantHistoricalDisputeRate() >= 0.015) {
            z += 1.4;
        } else if (profile.merchantHistoricalDisputeRate() >= 0.008) {
            z += 0.6;
        }

        // Buyer dispute history
        if (profile.buyerDisputeHistoryCount() >= 2) {
            z += 1.6;
        } else if (profile.buyerDisputeHistoryCount() == 1) {
            z += 0.7;
        }

        // High amount effect calibrated per currency
        if (profile.amountMinorUnits() > getHighAmountThresholdMinorUnits(profile.currency())) {
            z += 0.5;
        }

        // Calibrated probability via sigmoid: 1 / (1 + exp(-z))
        double probability = 1.0 / (1.0 + Math.exp(-z));
        probability = Math.max(0.0001, Math.min(0.9999, probability));

        // Expected financial loss = P(chargeback) * (Amount + ChargebackFee)
        long disputeFee = getDisputeFeeForCurrency(profile.currency());
        long totalExposureMinorUnits = profile.amountMinorUnits() + disputeFee;
        long expectedLoss = Math.round(probability * totalExposureMinorUnits);

        SettlementAction action;
        String explanation;

        if (probability >= 0.15) {
            action = SettlementAction.HOLD_AND_REVIEW;
            explanation = String.format("Critical dispute probability (%.2f%%). Expected loss: %d %s minor units (dispute fee: %d). Settlement held pending review",
                    probability * 100, expectedLoss, profile.currency(), disputeFee);
        } else if (probability >= 0.06) {
            action = SettlementAction.REQUIRE_RESERVE;
            explanation = String.format("Elevated dispute probability (%.2f%%). Expected loss: %d %s minor units (dispute fee: %d). Rolling reserve allocation required",
                    probability * 100, expectedLoss, profile.currency(), disputeFee);
        } else if (probability >= 0.02) {
            action = SettlementAction.DELAY_SETTLEMENT;
            explanation = String.format("Moderate dispute probability (%.2f%%). Delaying settlement payout by 48h observation window",
                    probability * 100);
        } else {
            action = SettlementAction.CLEAR;
            explanation = String.format("Low dispute probability (%.2f%%). Cleared for immediate settlement batching",
                    probability * 100);
        }

        // Persist prediction
        db.sql("""
            INSERT INTO risk_chargeback_predictions (
                id, payment_id, merchant_id, mcc, amount_minor_units, currency,
                calibrated_probability, expected_loss_minor_units, recommended_action,
                decision_explanation, predicted_at
            ) VALUES (
                :id, :pmtId, :merchId, :mcc, :amt, :curr,
                :prob, :loss, :action,
                :exp, :now
            )
        """)
                .param("id", UUID.randomUUID())
                .param("pmtId", profile.paymentId())
                .param("merchId", profile.merchantId())
                .param("mcc", profile.mcc())
                .param("amt", profile.amountMinorUnits())
                .param("curr", profile.currency())
                .param("prob", probability)
                .param("loss", expectedLoss)
                .param("action", action.name())
                .param("exp", explanation)
                .param("now", now)
                .update();

        return new ChargebackAssessment(
                profile.paymentId(),
                profile.merchantId(),
                probability,
                expectedLoss,
                action,
                explanation,
                now
        );
    }
}
