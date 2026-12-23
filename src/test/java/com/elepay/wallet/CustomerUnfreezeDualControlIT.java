package com.elepay.wallet;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;

/** Lifting a customer freeze needs a second person; freezing does not (audit 2026-12-20, finding C2). */
@TestPropertySource(properties = "elepay.security.dual-control.enforced=true")
class CustomerUnfreezeDualControlIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired JdbcClient db;

    @Test
    void oneRiskOfficerCanFreezeButNotUnfreezeACustomer() {
        var api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String ops = api.token("ops-" + s, "ops");
        String risk = api.token("risk-" + s, "ops");
        UUID customer = api.enroll(ops, "cust-" + s, TestApi.uniquePhone(), "Efua Frozen");
        String path = "/v1/ops/customers/" + customer + "/status";

        var frozen = api.call("PUT", path, risk, null, Map.of("status", "frozen", "reason", "Suspected fraud"));
        assertThat(frozen.status()).as(String.valueOf(frozen.body())).isEqualTo(200);

        var held = api.call("PUT", path, risk, null, Map.of("status", "active", "reason", "Cleared"));
        assertThat(held.status()).as(String.valueOf(held.body())).isEqualTo(202);
        assertThat(status(customer)).isEqualTo("frozen");
        String detail = held.body().get("detail").asString();
        UUID proposal = UUID.fromString(detail.substring(detail.lastIndexOf(' ') + 1));

        assertThat(api.call("POST", "/v1/ops/maker-checker/proposals", risk, null, Map.of(
                "actionType", "CUSTOMER_UNFREEZE", "resourceType", "customer", "resourceId", customer.toString(),
                "payload", Map.of("customerId", customer.toString(), "from", "frozen"), "reason", "x")).status())
                .as("only the status screen builds this request").isEqualTo(400);

        var approved = api.call("POST", "/v1/ops/maker-checker/proposals/" + proposal + "/approve",
                api.token("admin-" + s, "ops", "ops_admin"), null, Map.of());
        assertThat(approved.status()).as(String.valueOf(approved.body())).isEqualTo(200);
        assertThat(status(customer)).isEqualTo("active");
    }

    private String status(UUID customer) {
        return db.sql("SELECT status FROM customer WHERE id = :id").param("id", customer).query(String.class).single();
    }
}
