package com.elepay.ledger;

import com.elepay.common.ApiException;
import com.elepay.identity.Actor;
import com.elepay.identity.Duty;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

/**
 * Signed point-in-time balance snapshots for finance and auditors: take one for a ledger account, then verify
 * later that the balance rebuilt from journal entries still matches and the signature is intact.
 */
@RestController
@RequestMapping("/v1/ops/ledger/snapshots")
class BalanceSnapshotController {
    private final BalanceSnapshots snapshots;

    BalanceSnapshotController(BalanceSnapshots snapshots) {
        this.snapshots = snapshots;
    }

    record SnapshotRequest(String accountCode) {}

    @PostMapping
    public BalanceSnapshots.Snapshot takeBalanceSnapshot(@RequestBody SnapshotRequest req) {
        Actor.current().require(Duty.FINANCE);
        if (req.accountCode() == null || req.accountCode().isBlank() || req.accountCode().length() > 200) {
            throw ApiException.badRequest("account_required", "Enter the ledger account code");
        }
        return snapshots.createSnapshot(req.accountCode().strip());
    }

    @GetMapping("/{snapshotId}/verification")
    public BalanceSnapshots.VerificationResult verifyBalanceSnapshot(@PathVariable UUID snapshotId) {
        Actor.current().require(Duty.VIEW_FINANCE);
        return snapshots.verify(snapshotId);
    }
}
