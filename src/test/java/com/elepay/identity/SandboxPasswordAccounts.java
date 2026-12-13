package com.elepay.identity;

import com.elepay.common.ApiException;
import com.elepay.common.References;
import com.elepay.ledger.Ledger;
import java.util.List;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Test-image only. No outbound delivery and no caller-selected privileges. */
@RestController
@Profile("sandbox & !prod & !production & !pilot")
class SandboxPasswordAccounts {
    private static final Pattern USERNAME = Pattern.compile("[a-z0-9][a-z0-9_-]{2,31}");
    private final JdbcClient db;
    private final Environment env;
    private final NativeAuthService auth;
    private final Ledger ledger;
    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder();
    private final String absenceHash = bcrypt.encode(UUID.randomUUID().toString());

    SandboxPasswordAccounts(JdbcClient db, Environment env, NativeAuthService auth, Ledger ledger) {
        this.db = db;
        this.env = env;
        this.auth = auth;
        this.ledger = ledger;
    }

    record Request(String action, String username, String password) {}
    record Session(String username, String accessToken, String merchantCode) {}
    record Login(UUID id, String hash, int failures, OffsetDateTime lock) {}

    @PostMapping("/v1/auth/sandbox/access")
    @Transactional(noRollbackFor = ApiException.class)
    public ResponseEntity<Session> access(@RequestBody Request req) {
        if (!NativeAuthService.sandboxPasswordEnabled(env)) {
            throw ApiException.forbidden("Sandbox password access is not enabled");
        }
        String username = req.username() == null ? "" : req.username().strip().toLowerCase(Locale.ROOT);
        String password = req.password();
        if (!USERNAME.matcher(username).matches()) {
            throw ApiException.badRequest("invalid_username", "Use 3–32 letters, numbers, dashes or underscores");
        }
        if (password == null || password.length() < 12 || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw ApiException.badRequest("invalid_password", "Use a unique sandbox password with 12–72 bytes");
        }
        String internalAddress = username + "@tester.elepay.invalid";
        UUID id;
        if ("register".equals(req.action())) {
            if (db.sql("SELECT count(*) FROM auth_account WHERE phone LIKE 'sandbox:%'").query(Long.class).single() >= 1000) {
                throw ApiException.conflict("sandbox_capacity", "The public sandbox is at capacity; existing accounts can still sign in");
            }
            id = UUID.randomUUID();
            int inserted = db.sql("""
                    INSERT INTO auth_account (id,email,phone,full_name,password_hash,roles,status)
                    VALUES (:id,:email,:phone,:name,:hash,'user','active')
                    ON CONFLICT (email) DO NOTHING""")
                    .param("id",id).param("email",internalAddress).param("phone","sandbox:" + id)
                    .param("name",username).param("hash",bcrypt.encode(password)).update();
            if (inserted != 1) throw ApiException.conflict("unavailable_username", "That username is unavailable");
            provision(id, internalAddress);
        } else if ("login".equals(req.action())) {
            var found = db.sql("""
                    SELECT id,password_hash,failed_login_attempts,locked_until
                    FROM auth_account
                    WHERE email=:email AND phone LIKE 'sandbox:%' AND roles='user' AND status='active'
                    FOR UPDATE""")
                    .param("email", internalAddress).query((rs, row) -> new Login(
                            rs.getObject(1, UUID.class), rs.getString(2), rs.getInt(3),
                            rs.getObject(4, OffsetDateTime.class))).optional();
            if (found.isEmpty()) {
                bcrypt.matches(password, absenceHash);
                throw ApiException.unauthorized("Invalid username or password");
            }
            Login user = found.get();
            OffsetDateTime now = OffsetDateTime.now();
            if (user.lock() != null && user.lock().isAfter(now)) {
                throw ApiException.unauthorized("Invalid username or password");
            }
            id = user.id();
            boolean matched = bcrypt.matches(password, user.hash());
            int failures = matched ? 0 : (user.lock() != null ? 1 : user.failures() + 1);
            db.sql("""
                    UPDATE auth_account SET failed_login_attempts=:failures,locked_until=:locked,updated_at=now()
                    WHERE id=:id""").param("failures",failures)
                    .param("locked",failures >= 5 ? now.plusMinutes(15) : null).param("id",id).update();
            if (!matched) throw ApiException.unauthorized("Invalid username or password");
        } else {
            throw ApiException.badRequest("invalid_action", "Choose sign up or sign in");
        }
        String merchantCode = db.sql("SELECT merchant_code FROM merchant WHERE id=:id AND created_by=:subject")
                .param("id", id).param("subject", internalAddress).query(String.class).optional().orElse(null);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Session(username, auth.mintSandboxPasswordSession(id), merchantCode));
    }

    static final long TEST_CREDIT = 10_000;
    private static final String DEMO_FUNDING = "system:sandbox_demo_funding:GHS";

    @PostMapping("/v1/auth/sandbox/fund-wallet")
    @Transactional
    public java.util.Map<String, Object> fundWallet() {
        if (!NativeAuthService.sandboxPasswordEnabled(env)
                || !"sandbox".equals(env.getProperty("elepay.rails.default"))
                || !env.getProperty("elepay.rails.sandbox.enabled", Boolean.class, false)) {
            throw ApiException.forbidden("Test wallet funding is not enabled");
        }
        var actor = Actor.current();
        actor.requireUser();
        UUID wallet = db.sql("""
                SELECT c.id FROM customer c JOIN auth_account a ON a.id=c.id AND a.email=c.subject
                WHERE c.subject=:subject AND a.phone LIKE 'sandbox:%'
                  AND a.status='active' AND a.roles='user'
                FOR UPDATE OF c""")
                .param("subject", actor.subject()).query(UUID.class).optional()
                .orElseThrow(() -> ApiException.forbidden("Only a sandbox tester can request test credit"));
        String reference = "TEST-CREDIT-" + wallet;
        ledger.openSystem(DEMO_FUNDING, "sandbox_demo_funding", Ledger.GHS, true);
        var posting = ledger.post(Ledger.Posting.of("sandbox-demo-funding", wallet.toString(), "sandbox_demo_credit", List.of(
                Ledger.Leg.debit(DEMO_FUNDING, TEST_CREDIT),
                Ledger.Leg.credit(Ledger.code("customer", wallet, "available", Ledger.GHS), TEST_CREDIT)))
                .describedAs(reference));
        if (!posting.replay()) {
            db.sql("""
                    INSERT INTO wallet_operation(id, reference, customer_id, kind, amount, status, counterparty, journal_tx)
                    VALUES (:id, :reference, :customer, 'topup', :amount, 'completed', 'Sandbox test credit', :journal)
                    """)
                    .param("id", UUID.randomUUID()).param("reference", reference).param("customer", wallet)
                    .param("amount", TEST_CREDIT).param("journal", posting.transactionId()).update();
        }
        return java.util.Map.of("reference", reference, "amount", TEST_CREDIT, "replay", posting.replay());
    }

    record AssignWaiter(UUID merchantId, UUID branchId, String username) {}

    @PostMapping("/v1/auth/sandbox/waiter")
    @Transactional
    public java.util.Map<String, String> assignWaiter(@RequestBody AssignWaiter req) {
        if (!NativeAuthService.sandboxPasswordEnabled(env)) {
            throw ApiException.forbidden("Sandbox password access is not enabled");
        }
        var actor = Actor.current();
        actor.requireUser();
        String username = req.username() == null ? "" : req.username().strip().toLowerCase(Locale.ROOT);
        if (req.merchantId() == null || req.branchId() == null || !USERNAME.matcher(username).matches()) {
            throw ApiException.badRequest("invalid_assignment", "Choose a demo branch and a valid tester username");
        }
        if (java.util.Objects.equals(actor.subject(), username + "@tester.elepay.invalid")) {
            throw ApiException.badRequest("different_tester_required", "Use a different sandbox tester account");
        }
        boolean owned = db.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM merchant m JOIN auth_account a ON a.id=m.id AND a.email=m.created_by
                    JOIN merchant_member mm ON mm.merchant_id=m.id AND mm.subject=a.email AND mm.role='owner'
                    JOIN merchant_branch b ON b.merchant_id=m.id AND b.active
                    WHERE m.id=:merchant AND b.id=:branch AND a.email=:caller AND a.phone LIKE 'sandbox:%'
                )""")
                .param("merchant",req.merchantId()).param("branch",req.branchId()).param("caller",actor.subject())
                .query(Boolean.class).single();
        if (!owned) throw ApiException.forbidden("Only the demo shop owner may assign a waiter");
        String target = username + "@tester.elepay.invalid";
        int written = db.sql("""
                INSERT INTO merchant_member(merchant_id,subject,role,branch_id)
                SELECT :merchant,email,'waiter',:branch FROM auth_account
                 WHERE email=:tester AND phone LIKE 'sandbox:%' AND roles='user' AND status='active'
                ON CONFLICT (merchant_id,subject) DO UPDATE SET branch_id=EXCLUDED.branch_id
                 WHERE merchant_member.role='waiter'""")
                .param("merchant",req.merchantId()).param("branch",req.branchId()).param("tester",target).update();
        if (written != 1) throw ApiException.conflict("waiter_unavailable", "Create a separate sandbox tester before assigning a waiter");
        db.sql("""
                UPDATE restaurant_table SET branch_id=:branch, waiter_branch_id=:branch
                 WHERE merchant_id=:merchant AND table_number='Demo 1' AND current_order_id IS NULL
                   AND branch_id IS NULL AND waiter_branch_id IS NULL""")
                .param("merchant",req.merchantId()).param("branch",req.branchId()).update();
        return java.util.Map.of("status","assigned");
    }

    private void provision(UUID id, String subject) {
        // 000 is a non-routable placeholder in this test-only database, never sent to a real rail.
        boolean created = false;
        for (int i = 0; i < 8 && !created; i++) {
            created = db.sql("""
                    INSERT INTO customer (id,subject,phone,display_name)
                    VALUES (:id,:subject,:phone,'Demo customer') ON CONFLICT (phone) DO NOTHING""")
                    .param("id",id).param("subject",subject)
                    .param("phone","233000" + References.digits(6)).update() == 1;
        }
        if (!created) throw new IllegalStateException("Could not allocate a sandbox wallet");
        created = false;
        for (int i = 0; i < 8 && !created; i++) {
            created = db.sql("""
                    INSERT INTO merchant (id,legal_name,trading_name,kind,status,contact_phone,merchant_code,created_by)
                    VALUES (:id,'Sandbox Demo Shop','Sandbox Demo Shop','merchant','active',:phone,:code,:subject)
                    ON CONFLICT (merchant_code) DO NOTHING""")
                    .param("id",id).param("phone","sandbox:" + id).param("code",References.digits(6))
                    .param("subject",subject).update() == 1;
        }
        if (!created) throw new IllegalStateException("Could not allocate a sandbox shop");
        db.sql("INSERT INTO merchant_member (merchant_id,subject,role) VALUES (:id,:subject,'owner')")
                .param("id",id).param("subject",subject).update();
        var branch = UUID.randomUUID();
        db.sql("INSERT INTO merchant_branch (id,merchant_id,name) VALUES (:bid,:id,'Demo branch')")
                .param("bid",branch).param("id",id).update();
        db.sql("INSERT INTO restaurant_kitchen_station(id,merchant_id,branch_id,name,is_default) VALUES (:id,:m,:b,'Kitchen',true)")
                .param("id",UUID.randomUUID()).param("m",id).param("b",branch).update();
        var section = UUID.randomUUID();
        db.sql("INSERT INTO restaurant_floor_plan(id,merchant_id,name) VALUES (:sec,:id,'Demo dining room')")
                .param("sec",section).param("id",id).update();
        db.sql("""
                INSERT INTO restaurant_table(id,merchant_id,section_id,table_number,branch_id,waiter_branch_id)
                VALUES (:table,:id,:sec,'Demo 1',:branch,:branch)""")
                .param("table",UUID.randomUUID()).param("id",id).param("sec",section).param("branch",branch).update();
        for (int n = 0; n < 2; n++) {
            var product = UUID.randomUUID();
            String name = n == 0 ? "Demo jollof" : "Demo juice";
            db.sql("INSERT INTO inventory_product(id,merchant_id,name) VALUES (:product,:id,:name)")
                    .param("product",product).param("id",id).param("name",name).update();
            db.sql("""
                    INSERT INTO inventory_variant(id,product_id,merchant_id,sku,variant_name,retail_price_pesewas,track_inventory)
                    VALUES (:v,:product,:id,:sku,:name,:price,false)""")
                    .param("v",UUID.randomUUID()).param("product",product).param("id",id)
                    .param("sku","demo-" + n).param("name",name).param("price",n == 0 ? 2500L : 800L).update();
        }
        for (String bucket : List.of("pending", "available", "reserved")) {
            ledger.open("merchant", id, bucket, Ledger.GHS);
        }
        for (String bucket : List.of("available", "pending", "reserved")) ledger.open("customer", id, bucket, Ledger.GHS);
    }
}
