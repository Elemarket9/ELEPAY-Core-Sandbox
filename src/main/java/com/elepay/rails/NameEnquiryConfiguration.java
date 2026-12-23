package com.elepay.rails;

import com.elepay.common.OutboundUrlGuard;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
class NameEnquiryConfiguration {
    /** A lookup connection exists once its address is installed as a deployment secret. Whether it is used is an
     * operations decision in the console (NameLookupSettings), not an environment flag. */
    static final class MomoConnectionInstalled implements org.springframework.context.annotation.Condition {
        @Override public boolean matches(org.springframework.context.annotation.ConditionContext c,
                                         org.springframework.core.type.AnnotatedTypeMetadata m) {
            return org.springframework.util.StringUtils.hasText(c.getEnvironment().getProperty("elepay.name-enquiry.momo.url"));
        }
    }

    static final class BankConnectionInstalled implements org.springframework.context.annotation.Condition {
        @Override public boolean matches(org.springframework.context.annotation.ConditionContext c,
                                         org.springframework.core.type.AnnotatedTypeMetadata m) {
            return org.springframework.util.StringUtils.hasText(c.getEnvironment().getProperty("elepay.name-enquiry.bank.url"));
        }
    }

    @Bean
    @org.springframework.context.annotation.Conditional(MomoConnectionInstalled.class)
    NameVerification configuredMomoNameVerification(Environment environment, ObjectMapper json, OutboundUrlGuard guard,
            @Value("${elepay.name-enquiry.timeout-ms:2500}") long timeoutMs) {
        return verifier("momo", environment, json, guard, timeoutMs);
    }

    @Bean
    @org.springframework.context.annotation.Conditional(BankConnectionInstalled.class)
    NameVerification configuredBankNameVerification(Environment environment, ObjectMapper json, OutboundUrlGuard guard,
            @Value("${elepay.name-enquiry.timeout-ms:2500}") long timeoutMs) {
        return verifier("bank", environment, json, guard, timeoutMs);
    }

    private static NameVerification verifier(String rail, Environment environment, ObjectMapper json, OutboundUrlGuard guard, long timeoutMs) {
        String prefix = "elepay.name-enquiry." + rail;
        URI endpoint = endpoint(environment.getRequiredProperty(prefix + ".url"));
        if (guard.partnerEgressProblem(endpoint.toString()) != null) {
            throw new IllegalArgumentException("Name enquiry endpoint is not on the partner egress allowlist");
        }
        String token = environment.getRequiredProperty(prefix + ".token").strip();
        if (!token.matches("[A-Za-z0-9._~+/-]+=*")) {
            throw new IllegalArgumentException("Name enquiry bearer token is missing or invalid");
        }
        if (timeoutMs <= 0 || timeoutMs > 10000) {
            throw new IllegalArgumentException("Name enquiry timeout must be between 1 and 10000 ms");
        }
        var factory = new SimpleClientHttpRequestFactory() {
            @Override protected void prepareConnection(HttpURLConnection connection, String method) throws IOException {
                super.prepareConnection(connection, method);
                connection.setInstanceFollowRedirects(false);
            }
        };
        factory.setConnectTimeout(Duration.ofMillis(timeoutMs));
        factory.setReadTimeout(Duration.ofMillis(timeoutMs));
        var client = RestClient.builder().requestFactory(factory)
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + token).build();
        String configured = environment.getProperty(prefix + ".networks", "");
        // Mobile money routes must use Core's spelling of network codes (elepay.momo.networks is lower-cased),
        // or a route for "Net-A" never matches a payer's "net-a" wallet and every preview silently reports "disabled".
        // MomoNetworks.parse also refuses a value Core could never send, so a bad setting fails at startup.
        Set<String> networks = "momo".equals(rail)
                ? Set.copyOf(com.elepay.common.MomoNetworks.parse(configured))
                : Arrays.stream(configured.split(",")).map(String::strip).filter(value -> !value.isEmpty())
                        .collect(Collectors.toUnmodifiableSet());
        return new HttpNameVerification(rail, networks, endpoint, client, json, guard, timeoutMs);
    }

    static URI endpoint(String value) {
        try {
            URI uri = URI.create(value);
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null
                    && uri.getQuery() == null && uri.getFragment() == null) return uri;
        } catch (IllegalArgumentException ignored) { /* never include configuration values in errors */ }
        throw new IllegalArgumentException("Name enquiry requires a fixed HTTPS endpoint without embedded credentials");
    }
}
