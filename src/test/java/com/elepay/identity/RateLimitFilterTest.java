package com.elepay.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RateLimitFilterTest {
    int call(RateLimitFilter f, String method, String uri, String ip) throws Exception {
        var req = new MockHttpServletRequest(method, uri);
        req.setRemoteAddr(ip);
        var res = new MockHttpServletResponse();
        f.doFilter(req, res, new MockFilterChain());
        return res.getStatus();
    }

    @Test
    void cardTestingIsThrottledPerClient() throws Exception {
        var f = new RateLimitFilter(true, 1);
        for (int i = 0; i < 10; i++) assertThat(call(f, "POST", "/v1/rails/card/tokens", "41.66.1.1")).isEqualTo(200);
        assertThat(call(f, "POST", "/v1/rails/card/tokens", "41.66.1.1")).isEqualTo(429);
        // Another client is unaffected, and reading a token is not the throttled action.
        assertThat(call(f, "POST", "/v1/rails/card/tokens", "41.66.1.2")).isEqualTo(200);
        assertThat(call(f, "GET", "/v1/rails/card/tokens/tok_x", "41.66.1.1")).isEqualTo(200);
    }

    @Test
    void recipientLookupsAreThrottledAgainstEnumeration() throws Exception {
        var f = new RateLimitFilter(true, 1);
        for (int i = 0; i < 20; i++) call(f, "POST", "/v1/wallet/recipients/lookup", "41.66.2.2");
        assertThat(call(f, "POST", "/v1/wallet/recipients/lookup", "41.66.2.2")).isEqualTo(429);
    }

    @Test
    void previewsShareTheRecipientLookupBudgetAcrossRoutes() throws Exception {
        var f = new RateLimitFilter(true, 1);
        for (int i = 0; i < 10; i++) {
            assertThat(call(f, "POST", "/v1/checkouts/CHK-REF/momo-name-preview", "41.66.2.9")).isEqualTo(200);
            assertThat(call(f, "POST", "/v1/merchants/id/settlement-destinations/account-name-preview", "41.66.2.9")).isEqualTo(200);
        }
        assertThat(call(f, "POST", "/v1/wallet/recipients/lookup", "41.66.2.9")).isEqualTo(429);
    }

    @Test
    void signedRailCallbacksAreNotLimited() throws Exception {
        var f = new RateLimitFilter(true, 1);
        for (int i = 0; i < 500; i++) assertThat(call(f, "POST", "/v1/rails/mtn/callbacks", "10.0.0.1")).isEqualTo(200);
    }

    @Test
    void authAndUnauthIpBucketsUseDistinctRedisNamespaces() throws Exception {
        List<String> recordedKeys = new ArrayList<>();
        StringRedisTemplate recordingRedis = new StringRedisTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                recordedKeys.addAll(keys);
                return (T) Long.valueOf(1L);
            }
        };
        var f = new RateLimitFilter(true, 1, recordingRedis, false, "", 2097152, 300, 1200, 3000, 60000);

        // Authenticated request with plausible 3-segment JWT on non-public route uses ip:auth:<ip>
        var authReq = new MockHttpServletRequest("GET", "/v1/capabilities");
        authReq.setRemoteAddr("41.66.9.9");
        authReq.addHeader("Authorization", "Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1c2VyLTEifQ.signaturevalue123456");
        f.doFilter(authReq, new MockHttpServletResponse(), new MockFilterChain());

        // Unauthenticated request on public route uses ip:unauth:<ip> (cannot clamp ip:auth:<ip>)
        var unauthReq = new MockHttpServletRequest("GET", "/v1/public/integrity/keys");
        unauthReq.setRemoteAddr("41.66.9.9");
        f.doFilter(unauthReq, new MockHttpServletResponse(), new MockFilterChain());

        // Dummy/bogus Bearer header on public route stays on ip:unauth:<ip>
        recordedKeys.clear();
        var bogusReq = new MockHttpServletRequest("GET", "/v1/public/integrity/keys");
        bogusReq.setRemoteAddr("41.66.9.9");
        bogusReq.addHeader("Authorization", "Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJmYWtlIn0.fakesig1234567890");
        f.doFilter(bogusReq, new MockHttpServletResponse(), new MockFilterChain());
        assertThat(recordedKeys).contains("elepay:ratelimit:ip:unauth:41.66.9.9");
        assertThat(recordedKeys).doesNotContain("elepay:ratelimit:ip:auth:41.66.9.9");

        // Re-verify authentic request hits ip:auth:<ip>
        recordedKeys.clear();
        f.doFilter(authReq, new MockHttpServletResponse(), new MockFilterChain());
        assertThat(recordedKeys).contains("elepay:ratelimit:ip:auth:41.66.9.9");
        assertThat(recordedKeys).doesNotContain("elepay:ratelimit:ip:unauth:41.66.9.9");
    }

    @Test
    void ussdGatewayUsesDedicatedConfigurableBucketWithoutUnauthClamp() throws Exception {
        // unauthPerIp = 5/min, dedicated ussdPerIp = 60/min -> 40 USSD requests from one gateway IP must all succeed
        var f = new RateLimitFilter(true, 1, null, false, "", 2097152, 5, 1200, 3000, 60000, 1, 60);
        for (int i = 0; i < 40; i++) {
            assertThat(call(f, "POST", "/v1/ussd/merchant-bills", "196.201.1.10")).isEqualTo(200);
        }
        // Exhaust the remaining 20 of the 60/min USSD budget, then verify 429
        for (int i = 0; i < 20; i++) {
            assertThat(call(f, "POST", "/v1/ussd/merchant-bills", "196.201.1.10")).isEqualTo(200);
        }
        assertThat(call(f, "POST", "/v1/ussd/merchant-bills", "196.201.1.10")).isEqualTo(429);
    }

    @Test
    void healthProbesBypassRateLimitAndPublicFloodCannotStarveAuthGlobal() throws Exception {
        // globalPerMin = 2 -> unauthenticated flood exhausts global:unauth, but /actuator/health and auth succeed.
        var f = new RateLimitFilter(true, 1, null, false, "", 2097152, 300, 1200, 3000, 2, 1, 1800);
        for (int i = 0; i < 20; i++) {
            assertThat(call(f, "GET", "/actuator/health", "10.0.0.1")).isEqualTo(200);
            assertThat(call(f, "GET", "/actuator/health/readiness", "10.0.0.1")).isEqualTo(200);
        }
        assertThat(call(f, "GET", "/v1/public/integrity/keys", "198.51.100.1")).isEqualTo(200);
        assertThat(call(f, "GET", "/v1/public/integrity/keys", "198.51.100.2")).isEqualTo(200);
        assertThat(call(f, "GET", "/v1/public/integrity/keys", "198.51.100.3")).isEqualTo(429);

        var authReq = new MockHttpServletRequest("GET", "/v1/capabilities");
        authReq.setRemoteAddr("198.51.100.9");
        authReq.addHeader("Authorization", "Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1c2VyLTEifQ.signaturevalue123456");
        var authRes = new MockHttpServletResponse();
        f.doFilter(authReq, authRes, new MockFilterChain());
        assertThat(authRes.getStatus()).isEqualTo(200);
    }
}
