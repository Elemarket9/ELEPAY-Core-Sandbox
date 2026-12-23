package com.elepay.agents;

import com.elepay.ledger.Ledger;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AgentCommissionEngine {

    private final JdbcClient db;
    private final Ledger ledger;

    public AgentCommissionEngine(JdbcClient db, Ledger ledger) {
        this.db = db;
        this.ledger = ledger;
    }

    public record CommissionCalculation(
            long grossCommissionPesewas,
            long agentSharePesewas,
            long platformSharePesewas,
            int commissionRateBps,
            int platformShareBps
    ) {}

    public record DailyPayoutSummary(
            int agentsPaid,
            long totalCommissionPaidPesewas
    ) {}

    record FloatRow(UUID floatId, UUID agentId, long available, long accrued) {}

    private static final int DEFAULT_RATE_BPS = 50;
    private static final long DEFAULT_MIN_COMMISSION_PESEWAS = 50L;
    private static final int DEFAULT_PLATFORM_SHARE_BPS = 2000;

    private int defaultRateBps = DEFAULT_RATE_BPS;
    private long defaultMinCommissionPesewas = DEFAULT_MIN_COMMISSION_PESEWAS;
    private int defaultPlatformShareBps = DEFAULT_PLATFORM_SHARE_BPS;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDefaults(
            @org.springframework.beans.factory.annotation.Value("${elepay.agents.default-commission-rate-bps:50}") int defaultRateBps,
            @org.springframework.beans.factory.annotation.Value("${elepay.agents.default-min-commission-pesewas:50}") long defaultMinCommissionPesewas,
            @org.springframework.beans.factory.annotation.Value("${elepay.agents.default-platform-share-bps:2000}") int defaultPlatformShareBps
    ) {
        if (defaultRateBps >= 0) this.defaultRateBps = defaultRateBps;
        if (defaultMinCommissionPesewas >= 0) this.defaultMinCommissionPesewas = defaultMinCommissionPesewas;
        if (defaultPlatformShareBps >= 0 && defaultPlatformShareBps <= 10_000) this.defaultPlatformShareBps = defaultPlatformShareBps;
    }

    static long multiplyBpsHalfUp(long amount, int bps) {
        return java.math.BigDecimal.valueOf(amount)
                .multiply(java.math.BigDecimal.valueOf(bps))
                .divide(java.math.BigDecimal.valueOf(10_000L), 0, java.math.RoundingMode.HALF_UP)
                .longValueExact();
    }

    private CommissionCalculation defaultFallback(long amountPesewas) {
        long gross = Math.max(defaultMinCommissionPesewas, multiplyBpsHalfUp(amountPesewas, defaultRateBps));
        long platformShare = multiplyBpsHalfUp(gross, defaultPlatformShareBps);
        return new CommissionCalculation(gross, gross - platformShare, platformShare, defaultRateBps, defaultPlatformShareBps);
    }

    public CommissionCalculation calculateCommission(String kycTier, String transactionType, long amountPesewas) {
        if (db == null) {
            return defaultFallback(amountPesewas);
        }
        return db.sql("""
            SELECT commission_rate_bps, fixed_commission_pesewas, platform_share_bps
            FROM agent_commission_tier
            WHERE kyc_tier = ? AND transaction_type = ?
              AND min_amount_pesewas <= ? AND max_amount_pesewas >= ?
            LIMIT 1
        """).params(kycTier, transactionType, amountPesewas, amountPesewas)
        .query((rs, rowNum) -> {
            int rateBps = rs.getInt("commission_rate_bps");
            long fixed = rs.getLong("fixed_commission_pesewas");
            int platBps = rs.getInt("platform_share_bps");

            long variable = multiplyBpsHalfUp(amountPesewas, rateBps);
            long gross = fixed + variable;
            long platformShare = multiplyBpsHalfUp(gross, platBps);
            long agentShare = gross - platformShare;

            return new CommissionCalculation(gross, agentShare, platformShare, rateBps, platBps);
        }).optional().orElseGet(() -> defaultFallback(amountPesewas));
    }

    @Transactional
    public DailyPayoutSummary executeDailyCommissionPayouts() {
        List<FloatRow> agentsWithCommission = db.sql("""
            SELECT id, agent_id, available_float_pesewas, accrued_commission_pesewas
            FROM agent_float_account
            WHERE accrued_commission_pesewas > 0
            FOR UPDATE
        """).query((rs, rowNum) -> new FloatRow(
                rs.getObject("id", UUID.class),
                rs.getObject("agent_id", UUID.class),
                rs.getLong("available_float_pesewas"),
                rs.getLong("accrued_commission_pesewas")
        )).list();

        long totalPaid = 0;
        int count = 0;

        for (var a : agentsWithCommission) {
            long accrued = a.accrued();
            long before = a.available();
            long after = before + accrued;

            String agentFloat = ledger.open("merchant", a.agentId(), "available", Ledger.GHS);
            UUID txnId = UUID.randomUUID();
            String ref = "COMM-PAY-" + txnId.toString().substring(0, 8).toUpperCase();

            List<Ledger.Leg> legs = new ArrayList<>(ledger.debitAcrossStripes(Ledger.REVENUE, accrued));
            legs.add(Ledger.Leg.credit(agentFloat, accrued));
            var posted = ledger.post(Ledger.Posting.of("agent-commission", ref, "agent_commission_payout", legs));

            db.sql("""
                UPDATE agent_float_account
                SET available_float_pesewas = available_float_pesewas + ?,
                    total_lifetime_commission_pesewas = total_lifetime_commission_pesewas + ?,
                    accrued_commission_pesewas = 0,
                    updated_at = now()
                WHERE id = ?
            """).params(accrued, accrued, a.floatId()).update();

            db.sql("""
                INSERT INTO agent_transaction
                (id, agent_id, transaction_type, customer_identifier, amount_pesewas,
                 float_before_pesewas, float_after_pesewas, agent_commission_pesewas,
                 platform_fee_pesewas, reference, status, journal_tx)
                VALUES (?, ?, 'COMMISSION_PAYOUT', 'AGENT_COMMISSION', ?, ?, ?, ?, 0, ?, 'COMPLETED', ?)
            """).params(txnId, a.agentId(), accrued, before, after, accrued, ref, posted.transactionId()).update();

            totalPaid += accrued;
            count++;
        }

        return new DailyPayoutSummary(count, totalPaid);
    }
}
