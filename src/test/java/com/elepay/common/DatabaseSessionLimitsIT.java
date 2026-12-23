package com.elepay.common;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Every pooled connection carries lock, statement and idle-transaction limits, so one stuck transaction cannot hold
 * a connection (and the rows it locked) forever (audit 2026-12-20, finding DB-3).
 */
class DatabaseSessionLimitsIT extends PostgresTestBase {
    @Autowired JdbcClient db;

    @Test
    void pooledConnectionsHaveSessionLimits() {
        assertThat(db.sql("SHOW lock_timeout").query(String.class).single()).isEqualTo("15s");
        assertThat(db.sql("SHOW idle_in_transaction_session_timeout").query(String.class).single()).isEqualTo("2min");
        assertThat(db.sql("SHOW statement_timeout").query(String.class).single()).isEqualTo("5min");
    }
}
