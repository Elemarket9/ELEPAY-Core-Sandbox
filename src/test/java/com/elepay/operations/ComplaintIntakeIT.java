package com.elepay.operations;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;

class ComplaintIntakeIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired JdbcClient db;

    @Test
    void retryingTheSameComplaintReturnsTheOriginalCase() {
        var api = new TestApi(port);
        String suffix = UUID.randomUUID().toString();
        String staff = api.token("complaint-staff-" + suffix, "ops");
        UUID customer = api.enroll(staff, "complaint-customer-" + suffix, TestApi.uniquePhone(), "Test customer");
        var request = Map.of("customerId", customer, "type", "SERVICE_ERROR", "description", "Receipt did not arrive");
        String key = UUID.randomUUID().toString();

        var first = api.call("POST", "/v1/complaints", staff, key, request);
        assertThat(first.status()).isEqualTo(200);
        var retry = api.call("POST", "/v1/complaints", staff, key, request);
        assertThat(retry.status()).isEqualTo(200);
        assertThat(retry.body().get("id").asString()).isEqualTo(first.body().get("id").asString());
        assertThat(db.sql("SELECT count(*) FROM consumer_complaint WHERE customer_id = :id")
                .param("id", customer).query(Long.class).single()).isEqualTo(1L);
    }
}
