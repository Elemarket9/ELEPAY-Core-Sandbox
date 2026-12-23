package com.elepay.common;

import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.core.StreamReadConstraints;

/**
 * Tight JSON parser limits, applied before any Jackson factory is created (registered in
 * {@code META-INF/spring.factories}). Jackson's defaults (1,000 nesting levels, 20 MB strings, unlimited
 * document size) let one crafted request burn CPU and memory; ELEPAY's API never needs anything close.
 *
 * <ul>
 *   <li>nesting depth 64: rejects "billion brackets" stack and CPU attacks,</li>
 *   <li>document 8 MiB and 1,000,000 tokens: generous enough for partner responses parsed by outbound
 *       clients; inbound requests are already capped at 1 MiB by {@code EdgeProtectionFilter},</li>
 *   <li>strings 8 MiB (configurable via {@code elepay.json.max-string-length}) to match the 5 MB base64 KYB upload
 *       cap; all other routes are already capped at 1 MiB by {@code EdgeProtectionFilter},</li>
 *   <li>field names 1 KiB, numbers 100 digits: rejects giant-number and giant-name DoS.</li>
 * </ul>
 */
public final class JsonParsingLimits implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    public static final int DEFAULT_MAX_STRING_LENGTH = 8_388_608;

    public static final StreamReadConstraints CONSTRAINTS = build(DEFAULT_MAX_STRING_LENGTH);

    static {
        StreamReadConstraints.overrideDefaultStreamReadConstraints(CONSTRAINTS);
    }

    static StreamReadConstraints build(int maxStringLength) {
        return StreamReadConstraints.builder()
                .maxNestingDepth(64)
                .maxDocumentLength(8_388_608L)
                .maxTokenCount(1_000_000L)
                .maxStringLength(Math.max(1_048_576, maxStringLength))
                .maxNameLength(1_024)
                .maxNumberLength(100)
                .build();
    }

    /** Applies the limits; safe to call repeatedly. */
    public static void apply() {
        StreamReadConstraints.overrideDefaultStreamReadConstraints(CONSTRAINTS);
    }

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        int configured = context.getEnvironment()
                .getProperty("elepay.json.max-string-length", Integer.class, DEFAULT_MAX_STRING_LENGTH);
        StreamReadConstraints.overrideDefaultStreamReadConstraints(build(configured));
    }
}
