package com.elepay.rails;

import com.elepay.common.ApiException;
import com.elepay.security.ApprovedActionHandler;
import com.elepay.security.MakerCheckerService;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Runs an approved {@code REVENUE_SWEEP_RECONCILE} request: a revenue sweep stuck in rail {@code mismatch} is
 * released back to revenue or booked as settled only after a second administrator agrees.
 */
@Component
class RevenueSweepReconcileApprovalHandler implements ApprovedActionHandler {
    static final String ACTION = "REVENUE_SWEEP_RECONCILE";

    private final PlatformRevenueSweepService sweepService;

    RevenueSweepReconcileApprovalHandler(PlatformRevenueSweepService sweepService) {
        this.sweepService = sweepService;
    }

    @Override
    public boolean supports(String actionType) {
        return ACTION.equals(actionType);
    }

    @Override
    public void execute(MakerCheckerService.Proposal proposal) {
        Map<String, Object> payload = proposal.payload();
        if (payload == null || payload.get("sweepId") == null || payload.get("resolution") == null) {
            throw ApiException.badRequest("invalid_proposal_payload", ACTION + " needs sweepId and resolution");
        }
        UUID sweepId;
        try {
            sweepId = UUID.fromString(String.valueOf(payload.get("sweepId")));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("invalid_proposal_payload", ACTION + " needs a valid sweepId");
        }
        if (!proposal.resourceId().equals(sweepId.toString())) {
            throw ApiException.badRequest("invalid_proposal_payload", "The request names a different revenue sweep");
        }
        sweepService.reconcileMismatch(sweepId, String.valueOf(payload.get("resolution")),
                proposal.reviewedBy(), String.valueOf(payload.getOrDefault("reason", proposal.reason())));
    }
}
