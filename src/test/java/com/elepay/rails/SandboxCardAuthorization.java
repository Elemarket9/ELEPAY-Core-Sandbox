package com.elepay.rails;

import com.elepay.common.ApiException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

/** The synthetic acquirer's hosted page. Not compiled into the production artifact. */
@RestController
@Profile("sandbox & !prod & !production & !pilot")
@ConditionalOnProperty(name = {"elepay.rails.sandbox.enabled"}, havingValue = "true")
@RequestMapping("/v1/public/sandbox-rail/authorize")
class SandboxCardAuthorization {
    private final JdbcClient db;
    private final RailTransactions rails;
    private final SimulatedRail simulator;

    SandboxCardAuthorization(JdbcClient db, RailTransactions rails, SimulatedRail simulator) {
        this.db = db;
        this.rails = rails;
        this.simulator = simulator;
    }

    record Attempt(UUID railId, String checkoutReference, String simulatedStatus, boolean canAuthorize) {}

    @GetMapping(value = "/{reference}", produces = MediaType.TEXT_HTML_VALUE)
    ResponseEntity<?> page(@PathVariable String reference) {
        var attempt = lookup(reference);
        if (!attempt.canAuthorize() || !"pending".equals(attempt.simulatedStatus())) return back(attempt);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.TEXT_HTML).body("""
                <!doctype html><html lang="en"><meta charset="utf-8">
                <meta name="viewport" content="width=device-width,initial-scale=1">
                <title>Test card authorization | ELEPAY</title>
                <style>body{font:1rem system-ui;max-width:38rem;margin:4rem auto;padding:0 1.3rem;color:#142e26}
                button{font:inherit;display:block;width:100%%;padding:.8rem;margin:.7rem 0;cursor:pointer}</style>
                <main><p>ELEPAY CORE · SANDBOX</p><h1>Test card authorization</h1>
                <p>Choose a prepaid test scenario. No real card, CVV, or payment is requested.</p>
                <form method="post">
                <input type="hidden" name="proof" value="%s">
                <button type="submit" name="scenario" value="approve">Approve test card ending 4242</button>
                <button type="submit" name="scenario" value="decline">Decline test card ending 0002</button>
                </form></main></html>
                """.formatted(proof(reference)));
    }

    @PostMapping(value = "/{reference}", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    @Transactional
    ResponseEntity<Void> authorize(@PathVariable String reference, @RequestParam String scenario,
                                   @RequestParam String proof) {
        var attempt = lookup(reference);
        if (!MessageDigest.isEqual(proof(reference).getBytes(StandardCharsets.US_ASCII),
                proof.getBytes(StandardCharsets.UTF_8))) {
            throw ApiException.forbidden("Reopen the test card authorization page");
        }
        if (!"approve".equals(scenario) && !"decline".equals(scenario)) {
            throw ApiException.badRequest("unknown_card_fixture", "Choose an available test card scenario");
        }
        if (attempt.canAuthorize() && "pending".equals(attempt.simulatedStatus())) {
            simulator.settle(reference, "approve".equals(scenario));
            // Read the stored outcome (including a concurrent winner) and use normal settlement.
            rails.apply(attempt.railId(), simulator.query("charge", reference, null), "sandbox-card");
        }
        return back(attempt);
    }

    private Attempt lookup(String reference) {
        if (!"sandbox".equals(rails.defaultRail()) || !reference.matches("EPC[A-Z0-9]{12}")) {
            throw ApiException.notFound("Sandbox card payment not found");
        }
        return db.sql("""
                SELECT r.id, c.reference, s.status,
                       c.status='processing' AND c.expires_at>now() AND a.status='pending'
                FROM simulated_rail_txn s
                JOIN rail_transaction r ON r.reference=s.reference
                JOIN payment_attempt a ON a.id=r.purpose_id AND a.rail_tx=r.id
                JOIN checkout c ON c.id=a.checkout_id
                WHERE s.reference=:ref AND s.direction='charge'
                  AND r.rail='sandbox' AND r.direction='charge' AND r.channel='card'
                  AND r.purpose='checkout' AND a.method='card'
                """).param("ref", reference).query((rs, row) -> new Attempt(
                    rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getBoolean(4))).optional()
                .orElseThrow(() -> ApiException.notFound("Sandbox card payment not found"));
    }

    private String proof(String reference) {
        return simulator.sign("elepay-sandbox-card-authorization-v1:" + reference);
    }

    private ResponseEntity<Void> back(Attempt attempt) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER).cacheControl(CacheControl.noStore())
                .location(URI.create("/pay/" + attempt.checkoutReference())).build();
    }
}
