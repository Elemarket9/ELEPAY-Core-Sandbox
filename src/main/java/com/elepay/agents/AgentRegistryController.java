package com.elepay.agents;

import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.identity.Actor;
import com.elepay.identity.Duty;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

/**
 * Staff register cash agents, a second person approves them, and risk can suspend them. Behind the main-admin
 * {@code agent-banking} switch. Agents don't transact yet: there is no cash-in or cash-out flow, so an approved
 * agent is a vetted record ready for that work. Staff never see or set the agent's PIN. It is set to a random
 * value nobody knows until the agent channel lets the agent choose one.
 */
@RestController
@RequestMapping("/v1/ops/agents")
class AgentRegistryController {
    private static final SecureRandom RANDOM = new SecureRandom();

    private final AgentOnboardingService agents;
    private final JdbcClient db;
    private final Audit audit;

    AgentRegistryController(AgentOnboardingService agents, JdbcClient db, Audit audit) {
        this.agents = agents;
        this.db = db;
        this.audit = audit;
    }

    record RegisterAgentRequest(String businessName, String proprietorName, String ghanaCardNumber, String phone,
                                String address, String city, String region, Double latitude, Double longitude,
                                String kycTier) {}

    record AgentView(UUID id, String agentCode, String businessName, String proprietorName, String phone, String city,
                     String region, String kycTier, long maxSingleCashInPesewas, long maxSingleCashOutPesewas,
                     long dailyVolumeLimitPesewas, String status, String statusReason, String registeredBy,
                     String approvedBy, OffsetDateTime createdAt) {}

    @PostMapping
    @Transactional
    public AgentView registerAgent(@RequestBody RegisterAgentRequest req) {
        Actor actor = Actor.current();
        actor.require(Duty.ONBOARD);
        String name = required(req.businessName(), "businessName", 128);
        String owner = required(req.proprietorName(), "proprietorName", 128);
        String address = required(req.address(), "address", 300);
        String city = required(req.city(), "city", 64);
        String region = required(req.region(), "region", 64);
        String card = required(req.ghanaCardNumber(), "ghanaCardNumber", 20).toUpperCase(java.util.Locale.ROOT);
        if (!card.matches("GHA-\\d{9}-\\d")) {
            throw ApiException.badRequest("invalid_ghana_card", "Enter the Ghana Card number as GHA-000000000-0");
        }
        String phone = required(req.phone(), "phone", 20).replace(" ", "");
        if (!phone.matches("\\+233\\d{9}")) throw ApiException.badRequest("invalid_phone", "Enter the phone as +233 and 9 digits");
        String tier = req.kycTier() == null ? "TIER_1" : req.kycTier().strip().toUpperCase(java.util.Locale.ROOT);
        if (!List.of("TIER_1", "TIER_2", "TIER_3").contains(tier)) {
            throw ApiException.badRequest("invalid_tier", "Tier must be TIER_1, TIER_2 or TIER_3");
        }
        if (db.sql("SELECT count(*) FROM agent_profile WHERE phone = ?").param(phone).query(Long.class).single() > 0) {
            throw ApiException.conflict("agent_phone_exists", "An agent with this phone is already registered");
        }
        byte[] secret = new byte[24];
        RANDOM.nextBytes(secret);
        var profile = agents.registerAgent(new AgentOnboardingService.AgentRegistration(name, owner, card, phone,
                address, city, region, req.latitude(), req.longitude(),
                HexFormat.of().formatHex(secret), tier));
        db.sql("UPDATE agent_profile SET registered_by = ? WHERE id = ?").params(actor.subject(), profile.id()).update();
        audit.record(actor.subject(), "agent.registered", profile.id().toString(), Map.of("tier", tier));
        return view(profile.id());
    }

    @GetMapping
    public List<AgentView> listAgents(@RequestParam(required = false) String status) {
        Actor.current().require(Duty.ONBOARD, Duty.RISK, Duty.VIEW_RISK);
        return db.sql(SELECT + (status == null ? "" : " WHERE status = :status") + " ORDER BY created_at DESC LIMIT 200")
                .params(status == null ? Map.of() : Map.of("status", status.toUpperCase(java.util.Locale.ROOT)))
                .query(AgentRegistryController::map).list();
    }

    @PostMapping("/{agentId}/approval")
    @Transactional
    public AgentView approveAgent(@PathVariable UUID agentId) {
        Actor actor = Actor.current();
        actor.require(Duty.ONBOARD);
        AgentView agent = lockedView(agentId);
        if (!"PENDING_VERIFICATION".equals(agent.status())) {
            throw ApiException.conflict("agent_not_pending", "Only agents waiting for verification can be approved");
        }
        if (actor.subject().equals(agent.registeredBy())) {
            throw ApiException.forbidden("four_eyes_required", "Someone other than the person who registered the agent must approve");
        }
        db.sql("UPDATE agent_profile SET status = 'ACTIVE', approved_by = ?, status_reason = NULL, updated_at = now() WHERE id = ?")
                .params(actor.subject(), agentId).update();
        audit.record(actor.subject(), "agent.approved", agentId.toString(), Map.of());
        return view(agentId);
    }

    record StatusReason(String reason) {}

    @PostMapping("/{agentId}/suspension")
    @Transactional
    public AgentView suspendAgent(@PathVariable UUID agentId, @RequestBody StatusReason body) {
        Actor actor = Actor.current();
        actor.require(Duty.RISK);
        String reason = required(body == null ? null : body.reason(), "reason", 500);
        AgentView agent = lockedView(agentId);
        if ("SUSPENDED".equals(agent.status())) return agent;
        db.sql("UPDATE agent_profile SET status = 'SUSPENDED', status_reason = ?, updated_at = now() WHERE id = ?")
                .params(reason, agentId).update();
        audit.record(actor.subject(), "agent.suspended", agentId.toString(), Map.of("reason", reason));
        return view(agentId);
    }

    private static final String SELECT = """
            SELECT id, agent_code, business_name, proprietor_name, phone, city, region, kyc_tier,
                   max_single_cash_in_pesewas, max_single_cash_out_pesewas, daily_volume_limit_pesewas, status,
                   status_reason, registered_by, approved_by, created_at
            FROM agent_profile""";

    private AgentView view(UUID id) {
        return db.sql(SELECT + " WHERE id = ?").param(id).query(AgentRegistryController::map).optional()
                .orElseThrow(() -> ApiException.notFound("Agent not found"));
    }

    private AgentView lockedView(UUID id) {
        return db.sql(SELECT + " WHERE id = ? FOR UPDATE").param(id).query(AgentRegistryController::map).optional()
                .orElseThrow(() -> ApiException.notFound("Agent not found"));
    }

    private static AgentView map(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new AgentView(rs.getObject("id", UUID.class), rs.getString("agent_code"), rs.getString("business_name"),
                rs.getString("proprietor_name"), rs.getString("phone"), rs.getString("city"), rs.getString("region"),
                rs.getString("kyc_tier"), rs.getLong("max_single_cash_in_pesewas"), rs.getLong("max_single_cash_out_pesewas"),
                rs.getLong("daily_volume_limit_pesewas"), rs.getString("status"), rs.getString("status_reason"),
                rs.getString("registered_by"), rs.getString("approved_by"), rs.getObject("created_at", OffsetDateTime.class));
    }

    private static String required(String v, String field, int max) {
        if (v == null || v.isBlank()) throw ApiException.badRequest("missing_" + field, field + " is required");
        if (v.strip().length() > max) throw ApiException.badRequest("invalid_" + field, field + " is too long");
        return v.strip();
    }

}
