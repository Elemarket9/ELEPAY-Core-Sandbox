package com.elepay.merchant;

import com.elepay.common.ApiException;
import com.elepay.security.ApprovedActionHandler;
import com.elepay.security.MakerCheckerService;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Executes approved {@code FEE_SCHEDULE_CHANGE} maker-checker proposals by updating
 * the merchant's fee schedule (and optional settlement delay / review status).
 */
@Component
class FeeScheduleChangeHandler implements ApprovedActionHandler {
    private final JdbcClient db;

    private final com.elepay.common.OnboardingScreeningStatus screening;

    private MerchantKyb kyb;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setKyb(MerchantKyb kyb) {
        this.kyb = kyb;
    }

    FeeScheduleChangeHandler(JdbcClient db,
            @org.springframework.beans.factory.annotation.Autowired(required = false)
            com.elepay.common.OnboardingScreeningStatus screening) {
        this.db = db;
        this.screening = screening;
    }

    @Override
    public boolean supports(String actionType) {
        return "FEE_SCHEDULE_CHANGE".equals(actionType);
    }

    @Override
    public void execute(MakerCheckerService.Proposal proposal) {
        UUID merchantId = proposal.merchantId() != null
                ? proposal.merchantId()
                : UUID.fromString(proposal.resourceId());
        Map<String, Object> payload = proposal.payload() != null ? proposal.payload() : Map.of();

        Integer feeBps = parseInt(payload.get("feeBps"));
        Long feeFixed = parseLong(payload.get("feeFixed"));
        Integer settlementDelayHours = parseInt(payload.get("settlementDelayHours"));
        String decision = payload.get("decision") == null ? null : String.valueOf(payload.get("decision"));
        String status = null;
        if (decision != null && !"null".equals(decision) && !decision.isBlank()) {
            status = switch (decision) {
                case "approve" -> "active";
                case "reject" -> "rejected";
                case "suspend" -> "suspended";
                default -> null;
            };
        }

        // The screening may have been flagged after the request was made: activation waits for compliance either way
        // (audit 2026-12-20, CMP-2).
        if ("active".equals(status) && screening != null && screening.blocksActivation("merchant", merchantId)) {
            throw ApiException.conflict("screening_hold",
                    "This merchant's screening is flagged; compliance must clear it before it can be approved");
        }

        if ("active".equals(status) && kyb != null) {
            String current = db.sql("SELECT status FROM merchant WHERE id = ? FOR UPDATE").param(merchantId)
                    .query(String.class).optional().orElse(null);
            if (current != null && !"active".equals(current)) {
                // Activation by fee change still needs an approved (or ready) KYB file.
                kyb.onReview(merchantId, "approve", proposal.reviewedBy());
            }
        }

        int updated = db.sql("""
                UPDATE merchant
                SET status = coalesce(:status, status),
                    fee_bps = coalesce(:bps, fee_bps),
                    fee_fixed = coalesce(:fixed, fee_fixed),
                    settlement_delay_hours = coalesce(:delay, settlement_delay_hours),
                    reviewed_by = coalesce(:by, reviewed_by),
                    reviewed_at = now(),
                    review_note = coalesce(:note, review_note)
                WHERE id = :id""")
                .param("status", status)
                .param("bps", feeBps)
                .param("fixed", feeFixed)
                .param("delay", settlementDelayHours)
                .param("by", proposal.reviewedBy())
                .param("note", proposal.reviewNote() != null ? proposal.reviewNote() : proposal.reason())
                .param("id", merchantId)
                .update();

        if (updated == 0) {
            throw ApiException.notFound("Merchant not found for FEE_SCHEDULE_CHANGE: " + merchantId);
        }
    }

    private static Integer parseInt(Object value) {
        if (value == null) return null;
        if (value instanceof Number n) return n.intValue();
        String s = String.valueOf(value).trim();
        if (s.isEmpty() || "null".equalsIgnoreCase(s)) return null;
        return Integer.parseInt(s);
    }

    private static Long parseLong(Object value) {
        if (value == null) return null;
        if (value instanceof Number n) return n.longValue();
        String s = String.valueOf(value).trim();
        if (s.isEmpty() || "null".equalsIgnoreCase(s)) return null;
        return Long.parseLong(s);
    }
}
