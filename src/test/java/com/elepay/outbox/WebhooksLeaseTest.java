package com.elepay.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.elepay.common.OutboundUrlGuard;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

class WebhooksLeaseTest {

    @Test
    void claimLeaseSecondsScalesWithConfiguredConnectAndReadTimeouts() {
        var defaultHook = new Webhooks(mock(JdbcClient.class), false, mock(OutboundUrlGuard.class), null, 12, 5, 10);
        // 60 + (5*2 + 10 + 1) * 50 = 1110s (comfortably above 50 * 15s)
        assertThat(defaultHook.claimLeaseSeconds(50)).isEqualTo(1110L);

        var slowHook = new Webhooks(mock(JdbcClient.class), false, mock(OutboundUrlGuard.class), null, 12, 15, 30);
        // 60 + (15*2 + 30 + 1) * 50 = 3110s (no mid-batch lease expiry when timeouts are raised!)
        assertThat(slowHook.claimLeaseSeconds(50)).isEqualTo(3110L);
        assertThat(slowHook.claimLeaseSeconds(50)).isGreaterThan(defaultHook.claimLeaseSeconds(50));
    }
}
