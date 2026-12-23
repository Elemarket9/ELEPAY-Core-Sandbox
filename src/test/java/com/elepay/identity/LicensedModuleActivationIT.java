package com.elepay.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.security.MakerCheckerService;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Licensed products are installed inert and go live only by the main administrator's decision, with dual control. */
class LicensedModuleActivationIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired KillSwitchService killSwitches;
    @Autowired ApplicationContext context;
    @Autowired JdbcClient db;
    TestApi api;
    String s;

    @BeforeEach void setUp() {
        api = new TestApi(port);
        s = UUID.randomUUID().toString().substring(0, 8);
        killSwitches.setModuleEnabled("lending", false, "test reset", "test");
        killSwitches.setModuleEnabled("stored-value", false, "test reset", "test");
    }

    @AfterEach void tearDown() {
        killSwitches.setModuleEnabled("lending", false, "test reset", "test");
        killSwitches.setModuleEnabled("stored-value", false, "test reset", "test");
    }

    String opsAdmin(String who) { return api.token(who + "-" + s + "@elepay.gh", "ops", "ops_admin"); }
    String mainAdmin() { return api.token("main-" + s + "@elepay.gh", "ops", "ops_admin", "main_admin"); }

    @Test void licensedCodeIsInstalledButOffWhileNettingAndEnterpriseNeverLoad() {
        assertThat(killSwitches.isOptionalModuleLoaded("lending")).isTrue();
        assertThat(killSwitches.isModuleEnabled("lending")).isFalse();
        assertThat(killSwitches.isModuleEnabled("stored-value")).isFalse();
        assertThat(context.getBeanNamesForType(com.elepay.settlement.RollingReserveScheduleService.class)).isNotEmpty();
        // The test profile loads every package; production excludes these (DormantModules, refused if enabled).
        assertThat(com.elepay.common.DormantModules.isDormant("com.elepay.settlement.SettlementNettingService")).isTrue();
        assertThat(com.elepay.common.DormantModules.isDormant("com.elepay.lending.LoanContractService")).isFalse();
        assertThat(killSwitches.resolveDisabledModuleForPath("POST", "/v1/lending/applications")).isEqualTo("lending");
        assertThat(killSwitches.resolveDisabledModuleForPath("POST", "/v1/gift-cards")).isEqualTo("stored-value");
        assertThat(api.call("POST", "/v1/lending/applications", api.token("u-" + s), null, Map.of()).status()).isIn(403, 404, 503);
    }

    @Test void anOpsAdminCannotTurnOnALicensedModuleByAnyRoute() {
        String ops = opsAdmin("ops");
        assertThat(api.call("POST", "/v1/ops/kill-switch/modules/lending", ops, null,
                Map.of("enabled", true, "reason", "go live")).status()).isEqualTo(403);
        // The generic proposal endpoint, with or without a forged marker...
        assertThat(api.call("POST", "/v1/ops/maker-checker/proposals", ops, null, Map.of(
                "actionType", "MODULE_ENABLE", "resourceType", "module", "resourceId", "lending",
                "payload", Map.of("module", "lending", MakerCheckerService.MAIN_ADMIN_MARKER, true),
                "reason", "go live")).status()).isEqualTo(403);
        // ...and the kill-switch change that would unfreeze the module.
        assertThat(api.call("POST", "/v1/ops/maker-checker/proposals", ops, null, Map.of(
                "actionType", "KILL_SWITCH_CHANGE", "resourceType", "kill_switch", "resourceId", "lending",
                "payload", Map.of("target", "module", "module", "lending", "frozen", false),
                "reason", "go live")).status()).isEqualTo(403);
        assertThat(killSwitches.isModuleEnabled("lending")).isFalse();
    }

    @Test void theMainAdminTurnsALicensedModuleOnAndAnyOpsAdminTurnsItOff() {
        // (Dual control is off in the test profile; the next test covers the maker-checker path.)
        var on = api.call("POST", "/v1/ops/kill-switch/modules/lending", mainAdmin(), null,
                Map.of("enabled", true, "reason", "licence granted"));
        assertThat(on.status()).as(on.body().toString()).isEqualTo(200);
        assertThat(killSwitches.isModuleEnabled("lending")).isTrue();
        assertThat(api.call("POST", "/v1/ops/kill-switch/modules/lending", opsAdmin("ops"), null,
                Map.of("enabled", false, "reason", "incident")).status()).isEqualTo(200);
        assertThat(killSwitches.isModuleEnabled("lending")).isFalse();
    }

    @Test void underDualControlTheMainAdminProposesAndADifferentOpsAdminApproves() {
        var proposed = api.call("POST", "/v1/ops/maker-checker/proposals", mainAdmin(), null, Map.of(
                "actionType", "MODULE_ENABLE", "resourceType", "module", "resourceId", "lending",
                "payload", Map.of("module", "lending"), "reason", "licence granted"));
        assertThat(proposed.status()).as(proposed.body().toString()).isEqualTo(200);
        String id = proposed.body().path("id").asString();
        assertThat(db.sql("SELECT payload->>'" + MakerCheckerService.MAIN_ADMIN_MARKER + "' FROM maker_checker_proposal WHERE id = :id")
                .param("id", UUID.fromString(id)).query(String.class).single()).isEqualTo("true");
        assertThat(killSwitches.isModuleEnabled("lending")).as("not before approval").isFalse();
        var approved = api.call("POST", "/v1/ops/maker-checker/proposals/" + id + "/approve", opsAdmin("checker"), null,
                Map.of("note", "licence checked"));
        assertThat(approved.status()).as(approved.body().toString()).isEqualTo(200);
        assertThat(killSwitches.isModuleEnabled("lending")).isTrue();
    }

    @Test void aProposalWithoutTheMainAdminMarkerIsRefusedAtApproval() {
        UUID id = UUID.randomUUID();
        db.sql("""
                INSERT INTO maker_checker_proposal (id, action_type, resource_type, resource_id, merchant_id, payload, reason,
                    status, proposed_by, proposed_at, expires_at)
                VALUES (:id, 'MODULE_ENABLE', 'module', 'stored-value', NULL, CAST('{"module":"stored-value"}' AS jsonb),
                    'queued elsewhere', 'PENDING', :by, now(), now() + interval '1 hour')""")
                .param("id", id).param("by", "someone-" + s + "@elepay.gh").update();
        var approved = api.call("POST", "/v1/ops/maker-checker/proposals/" + id + "/approve", opsAdmin("checker"), null,
                Map.of("note", "x"));
        assertThat(approved.status()).isEqualTo(403);
        assertThat(killSwitches.isModuleEnabled("stored-value")).isFalse();
    }
}
