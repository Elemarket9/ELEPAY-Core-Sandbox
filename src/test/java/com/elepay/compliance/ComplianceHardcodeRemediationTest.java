package com.elepay.compliance;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.risk.ChargebackPredictionService;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class ComplianceHardcodeRemediationTest {

    @Test
    void structuringEvidenceIsValidJsonWithQuotedUuidsAndRespectsMinTxnCount() {
        var service = new StructuringDetectionService(null, 2_000_000L, Duration.ofHours(24), 0.70, 0.99, 3);
        UUID t1 = UUID.randomUUID();
        UUID t2 = UUID.randomUUID();
        String json = service.serializeEvidence(2_000_000L, 3_800_000L, 2, List.of(t1, t2));
        var parsed = new ObjectMapper().readTree(json);
        assertThat(parsed.get("threshold").asLong()).isEqualTo(2_000_000L);
        assertThat(parsed.get("total").asLong()).isEqualTo(3_800_000L);
        assertThat(parsed.get("txnCount").asInt()).isEqualTo(2);
        assertThat(parsed.get("txns").get(0).asString()).isEqualTo(t1.toString());
        assertThat(parsed.get("txns").get(1).asString()).isEqualTo(t2.toString());

        // When minTxnCount=4, 3 just-below transactions below aggregate threshold must NOT trigger Pattern 1.
        var strict = new StructuringDetectionService(null, 2_000_000L, Duration.ofHours(24), 0.70, 0.99, 4);
        UUID customer = UUID.randomUUID();
        Instant now = Instant.now();
        var txns = List.of(
                new StructuringDetectionService.TransactionRecord(UUID.randomUUID(), customer, 1_500_000L, "GHS", now.minus(Duration.ofHours(3))),
                new StructuringDetectionService.TransactionRecord(UUID.randomUUID(), customer, 1_500_000L, "GHS", now.minus(Duration.ofHours(2))),
                new StructuringDetectionService.TransactionRecord(UUID.randomUUID(), customer, 1_500_000L, "GHS", now.minus(Duration.ofHours(1)))
        );
        assertThat(strict.evaluateCustomerTransactions(customer, txns)).isNull();
    }

    @Test
    void reportingUsesNonCollidingUuidRefsAndConfiguredCtrThreshold() {
        var reporting = new Reporting(null);
        UUID user = UUID.randomUUID();
        var m = new Reporting.BogEmiMetrics(10, 1000, 2, 500, 0);
        var r1 = reporting.generateBogEmiMonthlyReport(YearMonth.of(2026, 12), m, user);
        var r2 = reporting.generateBogEmiMonthlyReport(YearMonth.of(2026, 12), m, user);
        assertThat(r1.reportReference()).startsWith("BOG-EMI-2026-12-").hasSize(24);
        assertThat(r1.reportReference()).isNotEqualTo(r2.reportReference());

        var ctr = reporting.generateFicCtrReport("2026-12", List.of(), user);
        assertThat(ctr.reportReference()).startsWith("FIC-CTR-2026-12-").hasSize(24);
        assertThat(ctr.contentPayload()).contains("\"statutoryThresholdGhs\": 20000.00");
    }

    @Test
    void chargebackPredictionParsesConfigurableCurrencyAmountOverrides() {
        var parsed = ChargebackPredictionService.parseCurrencyAmounts(
                "USD=2500, GHS=2000, EUR=-5",
                Map.of("GHS", 1_500L, "USD", 1_500L, "GBP", 1_200L));
        assertThat(parsed.get("USD")).isEqualTo(2_500L);
        assertThat(parsed.get("GHS")).isEqualTo(2_000L);
        assertThat(parsed.get("GBP")).isEqualTo(1_200L);
        assertThat(parsed.containsKey("EUR")).isFalse();
    }
}
