package com.elepay.risk;

import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Deterministic test evidence for the public sandbox's documented simulated checkout fixtures. */
@Component
@Profile("sandbox & !test & !prod & !production & !pilot")
class PublicSandboxCheckoutSimEvidence implements CheckoutSimEvidence {
    private final Environment env;

    PublicSandboxCheckoutSimEvidence(Environment env) {
        this.env = env;
    }

    @Override
    public boolean hasStableSignal(String phone, String network) {
        return "sandbox".equalsIgnoreCase(env.getProperty("elepay.environment", "").trim())
                && "sandbox".equals(env.getProperty("elepay.rails.default"))
                && env.getProperty("elepay.rails.sandbox.enabled", Boolean.class, false)
                && "mtn".equalsIgnoreCase(network)
                && ("233240000000".equals(phone) || "233240000001".equals(phone));
    }
}
