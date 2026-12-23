package com.elepay.wallet;

import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.security.ApprovedActionHandler;
import com.elepay.security.MakerCheckerService;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Runs an approved {@code CUSTOMER_UNFREEZE} request: a frozen or closed customer wallet returns to active only
 * after a second person agrees (audit 2026-12-20, finding C2).
 */
@Component
class CustomerUnfreezeHandler implements ApprovedActionHandler {
    static final String ACTION = "CUSTOMER_UNFREEZE";

    private final JdbcClient db;
    private final Audit audit;

    CustomerUnfreezeHandler(JdbcClient db, Audit audit) {
        this.db = db;
        this.audit = audit;
    }

    @Override
    public boolean supports(String actionType) {
        return ACTION.equals(actionType);
    }

    @Override
    public void execute(MakerCheckerService.Proposal proposal) {
        UUID id;
        try {
            id = UUID.fromString(proposal.resourceId());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("invalid_proposal_payload", ACTION + " needs a customer");
        }
        Object named = proposal.payload() == null ? null : proposal.payload().get("customerId");
        if (named == null || !id.toString().equalsIgnoreCase(String.valueOf(named).trim())) {
            throw ApiException.badRequest("invalid_proposal_payload", ACTION + " names a different customer");
        }
        // Only the status the approver was shown is lifted; anything changed since needs a new request.
        String from = String.valueOf(proposal.payload().get("from"));
        int updated = db.sql("UPDATE customer SET status = 'active' WHERE id = :id AND status = :from")
                .param("id", id).param("from", from).update();
        if (updated == 0) {
            throw ApiException.conflict("customer_status_changed",
                    "This customer's status changed after the request was made; ask again");
        }
        audit.record(proposal.reviewedBy(), "customer.status_changed", "customer:" + id,
                Map.of("status", "active", "from", from, "proposedBy", String.valueOf(proposal.proposedBy()),
                        "reason", String.valueOf(proposal.reason())));
    }
}
