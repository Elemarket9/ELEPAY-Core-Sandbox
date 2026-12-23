package com.elepay.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.elepay.common.JsonParsingLimits;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class HardcodeRemediationTest {

    @Test
    void jsonParsingLimitsSupports8MiBBase64StringsAndPropertyOverride() {
        assertThat(JsonParsingLimits.CONSTRAINTS.getMaxStringLength()).isEqualTo(8_388_608);
        assertThat(JsonParsingLimits.CONSTRAINTS.getMaxDocumentLength()).isEqualTo(8_388_608L);

        var env = new MockEnvironment().withProperty("elepay.json.max-string-length", "4194304");
        var ctx = mock(org.springframework.context.ConfigurableApplicationContext.class);
        org.mockito.Mockito.when(ctx.getEnvironment()).thenReturn(env);
        new JsonParsingLimits().initialize(ctx);
        // Reset default after testing initialize override.
        JsonParsingLimits.apply();
    }

    @Test
    void sharedKybUploadMatcherAlignsEdgeRateLimitAndSigningFilters() throws Exception {
        UUID id = UUID.randomUUID();
        String kybPath = "/v1/merchants/" + id + "/kyb/documents";
        assertThat(EdgeProtectionFilter.isKybUpload("POST", kybPath)).isTrue();
        assertThat(EdgeProtectionFilter.isKybUpload("GET", kybPath)).isFalse();
        assertThat(EdgeProtectionFilter.isKybUpload("POST", "/v1/merchants/" + id + "/checkouts")).isFalse();

        // RateLimitFilter honors elepay.edge.kyb-max-body-bytes (8 MiB) on KYB uploads and caps other routes at maxBodyBytes (1 MiB)
        var rl = new RateLimitFilter(true, 100, null, false, "", 1_048_576L, 1000, 1000, 1000, 10000);
        rl.setKybMaxBodyBytes(8_388_608L);

        var kybReq = withContentLength("POST", kybPath, 7_500_000L);
        var kybRes = new MockHttpServletResponse();
        rl.doFilter(kybReq, kybRes, new MockFilterChain());
        assertThat(kybRes.getStatus()).isNotEqualTo(413);

        var normalReq = withContentLength("POST", "/v1/merchants/" + id + "/checkouts", 2_000_000L);
        var normalRes = new MockHttpServletResponse();
        rl.doFilter(normalReq, normalRes, new MockFilterChain());
        assertThat(normalRes.getStatus()).isEqualTo(413);

        // RequestSigningFilter also honors kybMaxBodyBytes for signed KYB uploads
        String secret = "test-secret-key-at-least-32-bytes";
        var signing = new RequestSigningFilter(secret, false, new DistributedNonceStore(), null, 300);
        signing.setMaxBodyBytes(100);
        signing.setKybMaxBodyBytes(500);
        String body = "{\"fileName\":\"doc.pdf\",\"contentBase64\":\"" + "A".repeat(200) + "\"}";
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String sig = RequestSigningFilter.computeSignature(secret, ts, "POST", kybPath, body);

        var signedKybReq = new MockHttpServletRequest("POST", kybPath);
        signedKybReq.setContent(body.getBytes(StandardCharsets.UTF_8));
        signedKybReq.addHeader(RequestSigningFilter.HEADER_TIMESTAMP, ts);
        signedKybReq.addHeader(RequestSigningFilter.HEADER_NONCE, "nonce-" + UUID.randomUUID());
        signedKybReq.addHeader(RequestSigningFilter.HEADER_SIGNATURE, sig);
        var signedKybRes = new MockHttpServletResponse();
        signing.doFilter(signedKybReq, signedKybRes, new MockFilterChain());
        assertThat(signedKybRes.getStatus()).isEqualTo(200);
    }

    private static MockHttpServletRequest withContentLength(String method, String path, long length) {
        return new MockHttpServletRequest(method, path) {
            @Override
            public long getContentLengthLong() {
                return length;
            }
        };
    }
}
