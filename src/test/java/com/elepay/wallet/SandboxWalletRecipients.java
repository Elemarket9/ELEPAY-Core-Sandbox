package com.elepay.wallet;

import com.elepay.common.ApiException;
import com.elepay.identity.Actor;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Sandbox-image only. A username resolves only an existing synthetic wallet, never a live rail. */
@RestController
@Profile("sandbox & !prod & !production & !pilot")
class SandboxWalletRecipients {
    private static final Pattern ALIAS = Pattern.compile("@?([a-z0-9][a-z0-9_-]{2,31})");
    private final Environment env;
    private final JdbcClient db;
    private final RecipientConfirmations recipients;

    SandboxWalletRecipients(Environment env, JdbcClient db, RecipientConfirmations recipients) {
        this.env = env;
        this.db = db;
        this.recipients = recipients;
    }

    record Request(String username) {}

    @PostMapping("/v1/auth/sandbox/wallet-recipient")
    @Transactional(noRollbackFor = ApiException.class)
    public RecipientConfirmations.LookupResult lookup(@RequestBody Request request) {
        String mode = env.getProperty("elepay.environment", "").trim();
        if ((!mode.isEmpty() && !mode.equalsIgnoreCase("sandbox"))
                || !env.getProperty("elepay.sandbox.password-accounts-enabled", Boolean.class, false)
                || !env.getProperty("elepay.rails.sandbox.enabled", Boolean.class, false)
                || !"sandbox".equals(env.getProperty("elepay.rails.default"))) {
            throw ApiException.forbidden("Sandbox wallet aliases are not enabled");
        }
        Actor actor = Actor.current();
        actor.requireUser();
        actor.requireCustomer();
        if (!(SecurityContextHolder.getContext().getAuthentication() instanceof JwtAuthenticationToken jwt)
                || !java.util.Optional.ofNullable(jwt.getToken().getClaimAsStringList("amr"))
                        .orElseGet(java.util.List::of).contains("sandbox_pwd")) {
            throw ApiException.forbidden("Sign in with a sandbox account");
        }
        var matcher = ALIAS.matcher(request.username() == null ? "" : request.username().strip().toLowerCase(Locale.ROOT));
        if (!matcher.matches()) {
            throw ApiException.badRequest("invalid_sandbox_username", "Enter a sandbox username, not a phone number");
        }
        String alias = matcher.group(1);
        UUID sender = db.sql("""
                SELECT c.id FROM customer c JOIN auth_account a ON a.id=c.id AND a.email=c.subject
                WHERE c.subject=:subject AND c.status='active' AND c.phone ~ '^233000[0-9]{6}$'
                  AND a.phone='sandbox:'||a.id AND a.email LIKE '%@tester.elepay.invalid'
                  AND a.status='active' AND a.roles='user'
                """).param("subject", actor.subject()).query(UUID.class).optional()
                .orElseThrow(() -> ApiException.forbidden("Only a signed-in sandbox tester can look up a test wallet"));
        String destination = db.sql("""
                SELECT c.phone FROM customer c JOIN auth_account a ON a.id=c.id AND a.email=c.subject
                WHERE a.email=:subject AND a.phone='sandbox:'||a.id AND c.phone ~ '^233000[0-9]{6}$'
                  AND a.status='active' AND a.roles='user'
                """).param("subject", alias + "@tester.elepay.invalid").query(String.class).optional().orElse(null);
        return recipients.lookupSandboxAlias(actor.subject(), sender, alias, destination);
    }
}
