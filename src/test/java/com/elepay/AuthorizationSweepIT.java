package com.elepay;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.identity.KillSwitchService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Calls every operation in the API contract as (1) nobody and (2) a signed-in stranger aimed at another
 * merchant's real resources, with every module switched on. Any success is an access-control finding unless the
 * operation is public by design (listed below with the reason).
 */
class AuthorizationSweepIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired KillSwitchService switches;
    @Autowired ObjectMapper json;

    /** Each switch's value before the test, restored exactly: other tests read these rows from the database. */
    private final java.util.Map<String, Boolean> saved = new java.util.LinkedHashMap<>();

    private void switchOn(String module) {
        saved.putIfAbsent(module, switches.isModuleEnabled(module));
        switches.setModuleEnabled(module, true, "test", "test");
    }

    @AfterEach void restore() {
        saved.forEach((m, v) -> switches.setModuleEnabled(m, v, "test", "test"));
        saved.clear();
        switches.resetForTesting();
    }

    /** Public by design: anyone may call these without signing in. */
    private static final List<String> PUBLIC = List.of(
            "/v1/public/", "/v1/auth/", "/v1/status", "/v1/help", "/v1/health", "/v1/ussd/", "/v1/rails/callbacks/",
            "/v1/webhooks/", "/v1/legal/", "/v1/config", "/v1/fx/rates");

    /** A signed-in person may call these for themselves (they act on the caller's own account, not a target). */
    private static final Set<String> SELF_SERVICE = Set.of(
            "POST /v1/merchants", "GET /v1/merchants", "GET /v1/me", "GET /v1/wallet", "POST /v1/wallet",
            // Catalogues and reference data any signed-in user's app reads.
            "GET /v1/bills/catalog/providers", "GET /v1/bills/catalog/providers/{providerCode}/products",
            "GET /v1/fx/corridors/{code}/routes", "GET /v1/developer/openapi-summary", "GET /v1/developer/snippets",
            // Which features are switched on; apps read this to hide unavailable buttons. No tenant data.
            "GET /v1/capabilities", "GET /v1/pos/tenders/available",
            // The caller's own identity check and own push devices (scoped to the caller's subject).
            "GET /v1/identity", "GET /v1/notifications/devices", "DELETE /v1/notifications/devices/{token}");

    /** Staff writes that are a support agent's job. */
    private static final Set<String> SUPPORT_MAY = Set.of();

    @Test
    void noOperationSucceedsForSomeoneWhoMayNotCallIt() throws Exception {
        switches.resetForTesting();
        for (String m : List.of("lending", "credit", "growth", "rolling-reserves", "stored-value", "virtual-cards",
                "bill-payments", "agent-banking", "fx-trading", "pos", "merchanttools", "fx", "consumer-wallet",
                "consumer-w2w", "ussd", "mandates", "card-payments", "mtn-collections", "mtn-payouts", "checkout",
                "restaurant", "pos-elepay-tenders", "pos-recorded-tenders")) {
            switchOn(m);
        }
        var api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String owner = api.token("sweep-owner-" + s);
        var created = api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Sweep Victim Ltd " + s,
                "tradingName", "Sweep Victim", "kind", "merchant", "contactPhone", TestApi.uniquePhone()));
        String merchant = created.body().path("id").asString();
        api.call("POST", "/v1/ops/merchants/" + merchant + "/review", api.token("sweep-ops-" + s, "ops"), null, Map.of("decision", "approve"));
        var order = api.call("POST", "/v1/pos/orders", owner, s, Map.of("merchantId", merchant, "discountPesewas", 0,
                "taxPesewas", 0, "tipPesewas", 0, "orderType", "TAKEAWAY", "items", List.of(Map.of("itemName", "Rice",
                        "quantity", 1, "unitPricePesewas", 1000, "discountPesewas", 0, "taxPesewas", 0))));
        String orderId = order.body().path("id").asString();
        String stranger = api.token("sweep-stranger-" + s);

        JsonNode spec = json.readTree(Files.readString(Path.of("docs/openapi.json")));
        // The victim's owner creates whatever the contract lets them create, then lists it; every id seen is
        // harvested so the stranger is aimed at real resources, not random ids that would only 404.
        Map<String, String> ids = new java.util.HashMap<>();
        ids.put("merchants", merchant);
        ids.put("merchantId", merchant);
        ids.put("orders", orderId);
        ids.put("orderId", orderId);
        for (int pass = 0; pass < 2; pass++) {
            Iterator<Map.Entry<String, JsonNode>> seed = spec.path("paths").properties().iterator();
            while (seed.hasNext()) {
                var e = seed.next();
                String template = e.getKey();
                if (!template.contains("{merchantId}") && !template.matches("/v1/merchants/\\{id}.*")
                        && !template.startsWith("/v1/pos/") && !template.startsWith("/v1/restaurant/")
                        && !template.startsWith("/v1/inventory/")) continue;
                if (template.startsWith("/v1/ops/")) continue;
                if (pass == 0 && e.getValue().has("post") && !template.endsWith("}")) {
                    String path = fill(template, ids);
                    if (path == null) continue;
                    Object body = sample(spec, e.getValue().path("post"), merchant, ids);
                    harvest(api.call("POST", path, owner, "seed-" + UUID.randomUUID(), body).body(), lastSegment(template), ids);
                }
                if (e.getValue().has("get")) {
                    String path = fill(template, ids);
                    if (path == null) continue;
                    harvest(api.call("GET", path, owner, null, null).body(), lastSegment(template), ids);
                }
            }
        }
        System.out.println("AUTHZ-SWEEP harvested ids for: " + new java.util.TreeSet<>(ids.keySet()));
        List<String> anonymous = new ArrayList<>();
        List<String> crossTenant = new ArrayList<>();
        int aimed = 0;
        Iterator<Map.Entry<String, JsonNode>> paths = spec.path("paths").properties().iterator();
        while (paths.hasNext()) {
            var entry = paths.next();
            String template = entry.getKey();
            for (String method : List.of("get", "post", "put", "patch", "delete")) {
                if (!entry.getValue().has(method)) continue;
                String path = fill(template, ids);
                if (path == null) path = fillRandom(template, ids);
                String op = method.toUpperCase() + " " + template;
                boolean isPublic = PUBLIC.stream().anyMatch(template::startsWith);
                Object body = method.equals("get") || method.equals("delete") ? null : Map.of();
                if (!isPublic) {
                    var r = api.call(method.toUpperCase(), path, null, "anon-" + UUID.randomUUID(), body);
                    if (r.status() / 100 == 2) anonymous.add(op + " -> " + r.status());
                }
                if (fill(template, ids) != null && template.contains("{")) aimed++;
                if (!isPublic && !SELF_SERVICE.contains(op)) {
                    var r = api.call(method.toUpperCase(), path, stranger, "str-" + UUID.randomUUID(), body);
                    if (r.status() / 100 == 2) crossTenant.add(op + " -> " + r.status() + " " + abbreviate(r.body()));
                }
            }
        }
        // Staff escalation: a support agent may read what support needs, but may not change money, risk, settings
        // or access. Every non-GET staff operation that succeeds for them is listed for review.
        String support = api.token("sweep-support-" + s, "support_agent");
        List<String> supportWrites = new ArrayList<>();
        Map<Integer, Integer> supportStatuses = new java.util.TreeMap<>();
        List<String> supportNot403 = new ArrayList<>();
        Iterator<Map.Entry<String, JsonNode>> opsPaths = spec.path("paths").properties().iterator();
        while (opsPaths.hasNext()) {
            var entry = opsPaths.next();
            String template = entry.getKey();
            if (!template.startsWith("/v1/ops/")) continue;
            for (String method : List.of("post", "put", "patch", "delete")) {
                if (!entry.getValue().has(method)) continue;
                String path = fill(template, ids);
                if (path == null) path = fillRandom(template, ids);
                var r = api.call(method.toUpperCase(), path, support, "sup-" + UUID.randomUUID(),
                        method.equals("delete") ? null : sample(spec, entry.getValue().path(method), merchant, ids));
                String op = method.toUpperCase() + " " + template;
                supportStatuses.merge(r.status(), 1, Integer::sum);
                if (r.status() != 403 && r.status() / 100 != 2) supportNot403.add(op + " -> " + r.status() + " " + abbreviate(r.body()));
                if (r.status() / 100 == 2 && !SUPPORT_MAY.contains(op)) supportWrites.add(op + " -> " + r.status() + " " + abbreviate(r.body()));
            }
        }
        System.out.println("AUTHZ-SWEEP support statuses " + supportStatuses + "\n" + String.join("\n", supportNot403));
        System.out.println("AUTHZ-SWEEP support-agent writes:\n" + String.join("\n", supportWrites));
        System.out.println("AUTHZ-SWEEP operations aimed at real victim resources: " + aimed);
        System.out.println("AUTHZ-SWEEP anonymous successes:\n" + String.join("\n", anonymous));
        System.out.println("AUTHZ-SWEEP stranger successes:\n" + String.join("\n", crossTenant));
        assertThat(anonymous).as("operations that succeed with no sign-in").isEmpty();
        assertThat(crossTenant).as("operations a signed-in stranger can use on another merchant").isEmpty();
        assertThat(supportWrites).as("staff changes a support agent should not be able to make").isEmpty();
    }

    /** Fills every path parameter from harvested ids, or returns null when one is unknown. */
    private static String fill(String template, Map<String, String> ids) {
        Matcher m = Pattern.compile("\\{(\\w+)}").matcher(template);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String value = idFor(m.group(1), template.substring(0, m.start()), ids);
            if (value == null) return null;
            m.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String fillRandom(String template, Map<String, String> ids) {
        Matcher m = Pattern.compile("\\{(\\w+)}").matcher(template);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String value = idFor(m.group(1), template.substring(0, m.start()), ids);
            if (value == null) value = m.group(1).toLowerCase().contains("code") || m.group(1).contains("ref")
                    ? "X" + UUID.randomUUID().toString().substring(0, 8) : UUID.randomUUID().toString();
            m.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String idFor(String name, String before, Map<String, String> ids) {
        if (ids.containsKey(name)) return ids.get(name);
        String segment = lastSegment(before);
        if (segment != null && ids.containsKey(segment)) return ids.get(segment);
        return null;
    }

    private static String lastSegment(String path) {
        String[] parts = path.split("/");
        for (int i = parts.length - 1; i >= 0; i--) if (!parts[i].isEmpty() && !parts[i].startsWith("{")) return parts[i];
        return null;
    }

    /** Records every id in a response: the resource's own id under its path segment, and any fooId field by name. */
    private static void harvest(JsonNode node, String segment, Map<String, String> ids) {
        if (node == null) return;
        if (node.isArray()) { for (JsonNode n : node) harvest(n, segment, ids); return; }
        if (!node.isObject()) return;
        for (var f : node.properties()) {
            String k = f.getKey();
            JsonNode v = f.getValue();
            if (v.isString() && v.asString().matches("[0-9a-f-]{36}")) {
                if (k.equals("id") && segment != null) ids.putIfAbsent(segment, v.asString());
                else if (k.endsWith("Id")) ids.putIfAbsent(k, v.asString());
            } else if (v.isString() && (k.equals("reference") || k.equals("code"))) {
                if (segment != null) ids.putIfAbsent(segment + ":" + k, v.asString());
            } else if (v.isContainer()) {
                harvest(v, k, ids);
            }
        }
    }

    /** A request body built from the contract's schema, filled with plausible values. */
    private Object sample(JsonNode spec, JsonNode op, String merchant, Map<String, String> ids) {
        JsonNode schema = op.path("requestBody").path("content").path("application/json").path("schema");
        return sampleSchema(spec, schema, merchant, ids, 0, "");
    }

    private Object sampleSchema(JsonNode spec, JsonNode schema, String merchant, Map<String, String> ids, int depth, String name) {
        if (depth > 4 || schema == null || schema.isMissingNode()) return Map.of();
        if (schema.has("$ref")) {
            String ref = schema.path("$ref").asString();
            return sampleSchema(spec, spec.path("components").path("schemas").path(ref.substring(ref.lastIndexOf('/') + 1)),
                    merchant, ids, depth + 1, name);
        }
        if (schema.has("enum")) return schema.path("enum").get(0).asString();
        String type = schema.path("type").asString("object");
        switch (type) {
            case "integer": case "number": return name.toLowerCase().contains("count") || name.toLowerCase().contains("quantity") ? 1 : 1000;
            case "boolean": return false;
            case "array": return List.of(sampleSchema(spec, schema.path("items"), merchant, ids, depth + 1, name));
            case "string":
                if ("uuid".equals(schema.path("format").asString(""))) {
                    if (name.equals("merchantId")) return merchant;
                    return ids.getOrDefault(name, UUID.randomUUID().toString());
                }
                if ("date".equals(schema.path("format").asString(""))) return java.time.LocalDate.now().plusDays(10).toString();
                if ("date-time".equals(schema.path("format").asString(""))) return java.time.OffsetDateTime.now().plusDays(10).toString();
                if (name.toLowerCase().contains("phone") || name.toLowerCase().contains("msisdn")) return TestApi.uniquePhone();
                if (name.toLowerCase().contains("email")) return "sweep" + UUID.randomUUID().toString().substring(0, 6) + "@example.org";
                if (name.toLowerCase().contains("currency")) return "GHS";
                return "Sweep " + name;
            default:
                Map<String, Object> out = new java.util.LinkedHashMap<>();
                for (var p : schema.path("properties").properties()) {
                    out.put(p.getKey(), sampleSchema(spec, p.getValue(), merchant, ids, depth + 1, p.getKey()));
                }
                return out;
        }
    }

    private static String abbreviate(JsonNode body) {
        String b = String.valueOf(body);
        return b.length() > 120 ? b.substring(0, 120) + "…" : b;
    }
}
