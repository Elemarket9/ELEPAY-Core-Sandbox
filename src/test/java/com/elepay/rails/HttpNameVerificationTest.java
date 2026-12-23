package com.elepay.rails;

import com.elepay.common.OutboundUrlGuard;
import java.net.URI;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class HttpNameVerificationTest {
    private static final URI ENDPOINT = URI.create("https://lookup.example.test/enquiry");
    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

    @Test
    void returnsAccountHolderFromConfiguredMomoService() {
        server.expect(requestTo(ENDPOINT)).andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                    {"rail":"momo","network":"test-momo","account":"233241234567"}
                    """))
                .andRespond(withSuccess("""
                    {"status":"verified","rail":"momo","network":"test-momo",
                     "account":"233241234567","registeredName":"Example Name"}
                    """, MediaType.APPLICATION_JSON));
        var result = verifier("momo").verify("test-momo", "233241234567");
        assertThat(result.outcome()).isEqualTo(NameVerification.Outcome.VERIFIED);
        assertThat(result.name()).isEqualTo("Example Name");
        server.verify();
    }

    @Test
    void preservesBankAccountLeadingZerosAndReturnsHolder() {
        server.expect(requestTo(ENDPOINT)).andExpect(content().json("""
                    {"rail":"bank","network":"test-bank","account":"00123456"}
                    """))
                .andRespond(withSuccess("""
                    {"status":"verified","rail":"bank","network":"test-bank",
                     "account":"00123456","registeredName":"Example Business"}
                    """, MediaType.APPLICATION_JSON));
        assertThat(verifier("bank").verify("test-bank", "00123456").name()).isEqualTo("Example Business");
        server.verify();
    }

    @Test
    void preservesNotFoundWithoutInventingAName() {
        server.expect(requestTo(ENDPOINT)).andRespond(withSuccess("""
                    {"status":"not_found","rail":"momo","network":"test-momo","account":"233241234567"}
                    """, MediaType.APPLICATION_JSON));
        var result = verifier("momo").verify("test-momo", "233241234567");
        assertThat(result.outcome()).isEqualTo(NameVerification.Outcome.NOT_FOUND);
        assertThat(result.name()).isNull();
        server.verify();
    }

    @Test
    void serviceOutageDoesNotProduceAVerifiedName() {
        server.expect(requestTo(ENDPOINT)).andRespond(withServiceUnavailable());
        var result = verifier("bank").verify("test-bank", "00123456");
        assertThat(result.outcome()).isEqualTo(NameVerification.Outcome.UNAVAILABLE);
        assertThat(result.name()).isNull();
        server.verify();
    }

    @Test
    void noExternalProviderIsEnabledByDefault() {
        new ApplicationContextRunner().withUserConfiguration(NameEnquiryConfiguration.class, JsonOnly.class)
                .run(context -> assertThat(context.getBeansOfType(NameVerification.class)).isEmpty());
    }

    @Test
    void installingOnlyTheBankAddressConnectsBankLookupsWithoutAnEnvironmentFlag() {
        new ApplicationContextRunner().withUserConfiguration(NameEnquiryConfiguration.class, JsonOnly.class)
                .withPropertyValues("elepay.name-enquiry.bank.url=" + ENDPOINT, "elepay.name-enquiry.bank.token=local-test-only")
                .run(context -> assertThat(context.getBeansOfType(NameVerification.class).values())
                        .extracting(NameVerification::rail).containsExactly("bank"));
    }

    @Test
    void momoRouteNetworksUseCoreSpellingSoTheyActuallyMatchPayerWallets() {
        // Core lower-cases elepay.momo.networks ("MTN" -> "mtn"); the lookup routes must match that spelling,
        // otherwise every preview silently reports "disabled" and no name ever appears.
        new ApplicationContextRunner().withUserConfiguration(NameEnquiryConfiguration.class, JsonOnly.class)
                .withPropertyValues("elepay.name-enquiry.momo.url=" + ENDPOINT, "elepay.name-enquiry.momo.token=local-test-only",
                        "elepay.name-enquiry.momo.networks= MTN , Telecel")
                .run(context -> assertThat(context.getBean(NameVerification.class).networks())
                        .containsExactlyInAnyOrder("mtn", "telecel"));
        // A value Core itself would refuse as a network code fails at startup instead of never matching.
        new ApplicationContextRunner().withUserConfiguration(NameEnquiryConfiguration.class, JsonOnly.class)
                .withPropertyValues("elepay.name-enquiry.momo.url=" + ENDPOINT, "elepay.name-enquiry.momo.token=local-test-only",
                        "elepay.name-enquiry.momo.networks=MTN MoMo")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void rejectsMismatchedAccountsAndCoercedNumericFields() {
        for (String body : java.util.List.of(
                "{\"status\":\"verified\",\"rail\":\"bank\",\"network\":\"code\",\"account\":\"654321\",\"registeredName\":\"Example Name\"}",
                "{\"status\":\"verified\",\"rail\":\"bank\",\"network\":\"code\",\"account\":123456,\"registeredName\":\"Example Name\"}",
                "{\"status\":\"verified\",\"rail\":\"bank\",\"network\":\"code\",\"account\":\"123456\",\"registeredName\":42}")) {
            server.reset();
            server.expect(requestTo(ENDPOINT)).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
            assertThat(verifier("bank").verify("code", "123456").outcome()).isEqualTo(NameVerification.Outcome.UNAVAILABLE);
            server.verify();
        }
    }

    @Test
    void rejectsAmbiguousMalformedAndOversizedReplies() {
        String valid = "{\"status\":\"verified\",\"rail\":\"bank\",\"network\":\"code\",\"account\":\"123456\",\"registeredName\":\"Name\"}";
        for (String body : java.util.List.of(valid + " {}", valid.replace("\"status\":\"verified\"", "\"status\":\"not_found\",\"status\":\"verified\"" ),
                "{", valid + " ".repeat(4096), valid.replace("\"verified\"", "\"not_found\""))) {
            server.reset();
            server.expect(requestTo(ENDPOINT)).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
            assertThat(verifier("bank").verify("code", "123456").outcome()).isEqualTo(NameVerification.Outcome.UNAVAILABLE);
            server.verify();
        }
    }

    @Test
    void rejectsIncorrectContentTypeAndInsecureEndpoints() {
        server.expect(requestTo(ENDPOINT)).andRespond(withSuccess("{}", MediaType.TEXT_HTML));
        assertThat(verifier("bank").verify("code", "123456").outcome()).isEqualTo(NameVerification.Outcome.UNAVAILABLE);
        server.verify();
        for (String url : java.util.List.of("http://lookup.example.test", "https://user@lookup.example.test",
                "https://lookup.example.test?token=secret", "https://lookup.example.test/#fragment")) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> NameEnquiryConfiguration.endpoint(url))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void providerThatStallsCannotHoldTheCallerPastTheLookupDeadline() {
        var started = new java.util.concurrent.CountDownLatch(1);
        var finished = new java.util.concurrent.CountDownLatch(1);
        server.expect(requestTo(ENDPOINT)).andRespond(request -> {
            started.countDown();
            try {
                Thread.sleep(5000);
                return withSuccess("{}", MediaType.APPLICATION_JSON).createResponse(request);
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
                throw new java.io.IOException("cancelled", cancelled);
            } finally {
                finished.countDown();
            }
        });
        long now = System.nanoTime();
        var result = verifier("bank", 1000).verify("code", "123456");
        assertThat(result.outcome()).isEqualTo(NameVerification.Outcome.UNAVAILABLE);
        assertThat(java.time.Duration.ofNanos(System.nanoTime() - now)).isLessThan(java.time.Duration.ofSeconds(4));
        assertThat(started.getCount()).isZero();
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() ->
                assertThat(finished.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue());
        server.verify();
    }

    @Configuration(proxyBeanMethods = false)
    static class JsonOnly {
        @Bean ObjectMapper objectMapper() { return new ObjectMapper(); }
        @Bean OutboundUrlGuard guard() { return new OutboundUrlGuard(false, false, false,
                java.util.Set.of("lookup.example.test"), java.util.Set.of()); }
    }

    private HttpNameVerification verifier(String rail) { return verifier(rail, 2500); }

    private HttpNameVerification verifier(String rail, long deadlineMs) {
        return new HttpNameVerification(rail, java.util.Set.of(), ENDPOINT, builder.build(), new ObjectMapper(),
                new OutboundUrlGuard(false, false) {
                    @Override public void validatePartnerEgress(String url) {
                        assertThat(url).isEqualTo(ENDPOINT.toString());
                    }
                }, deadlineMs);
    }
}
