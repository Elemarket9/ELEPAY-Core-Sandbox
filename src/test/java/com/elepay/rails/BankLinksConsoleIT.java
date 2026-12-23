package com.elepay.rails;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.common.PlatformSettings;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;

@Import(BankLinksConsoleIT.Links.class)
class BankLinksConsoleIT extends PostgresTestBase {
    static final String RAIL = "test-console-edge";

    @TestConfiguration
    static class Links {
        @Bean InstalledBankLink testIso8583PrimaryLink(@Lazy PlatformSettings settings) {
            var pause = BankLinkSettings.pausedFor("iso8583", "primary");
            return new InstalledBankLink("iso8583", "primary", RAIL, Set.of("TESTBANK"), () -> "ISO_8583:" + "c".repeat(64),
                    () -> Boolean.parseBoolean(settings.get(pause)), () -> true);
        }
    }

    @LocalServerPort int port;
    @Autowired JdbcClient db;
    @Autowired PlatformSettings settings;

    private void awaiting(String status) {
        long n = db.sql("SELECT nextval('iso8583_edge_trace_seq')").query(Long.class).single();
        String rrn = String.format("%12s", Long.toString(n, 36).toUpperCase()).replace(' ', '0');
        db.sql("""
                INSERT INTO iso8583_edge_credit(canonical_ref,rail_id,rrn,stan,route_mac,request_mac,destination_mac,amount,currency,status)
                VALUES (:ref,:rail,:rrn,'000001',:mac,:mac,:mac,100,'GHS',:status)""")
                .param("ref", "PO-" + UUID.randomUUID()).param("rail", RAIL).param("rrn", rrn)
                .param("mac", "a".repeat(64)).param("status", status).update();
    }

    @Test void operationsSeeEachLinkAndItsPauseAndWhatStillAwaitsTheBank() {
        var api = new TestApi(port);
        String ops = api.token("links-ops-" + UUID.randomUUID(), "ops");
        long before = api.call("GET", "/v1/ops/bank-links", ops, null, null).body().get(0).path("awaitingBankAnswer").asLong();
        awaiting("UNKNOWN");
        awaiting("PDNG");
        awaiting("ACSC");
        var key = BankLinkSettings.pausedFor("iso8583", "primary").key();
        try {
            var listed = api.call("GET", "/v1/ops/bank-links", ops, null, null);
            assertThat(listed.status()).as(listed.body().toString()).isEqualTo(200);
            var link = listed.body().get(0);
            assertThat(link.path("railId").asString()).isEqualTo(RAIL);
            assertThat(link.path("institutions").get(0).asString()).isEqualTo("TESTBANK");
            assertThat(link.path("paused").asBoolean()).isFalse();
            assertThat(link.path("connected").asBoolean()).isTrue();
            assertThat(link.path("awaitingBankAnswer").asLong()).isEqualTo(before + 2);
            assertThat(link.path("pauseSetting").asString()).isEqualTo(key);
            assertThat(listed.body().toString()).doesNotContain("password").doesNotContain("keystore");

            settings.apply(key, "true", settings.version(key), "test-checker", "test-maker", null, "test");
            assertThat(api.call("GET", "/v1/ops/bank-links", ops, null, null).body().get(0).path("paused").asBoolean()).isTrue();
        } finally {
            settings.apply(key, "false", settings.version(key), "test-checker", "test-maker", null, "test");
        }
        String merchantUser = api.token("links-user-" + UUID.randomUUID());
        assertThat(api.call("GET", "/v1/ops/bank-links", merchantUser, null, null).status()).isEqualTo(403);
    }
}
