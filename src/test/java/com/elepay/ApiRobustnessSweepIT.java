package com.elepay;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.identity.KillSwitchService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Every operation in the API contract, called by someone allowed to call it, with hostile inputs: a plausible
 * body, negative numbers, huge numbers, oversized strings and no body. A server error (5xx) is an unhandled bug;
 * a success that took a negative money amount is a validation bug.
 */
class ApiRobustnessSweepIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired KillSwitchService switches;
    @Autowired ObjectMapper json;
    @Autowired com.elepay.common.PaymentCustody custody;
    private Boolean custodyBefore;

    private final Map<String, Boolean> saved = new LinkedHashMap<>();

    @AfterEach void restore() {
        // The sweep calls staff controls with plausible bodies, so it can really change platform-wide state.
        // Put it back: later tests read it from the database.
        if (custodyBefore != null && custody.platformCustody().enabled() != custodyBefore) {
            custody.setPlatformEnabled(custodyBefore, "robustness sweep restore", "test");
        }
        saved.forEach((m, v) -> switches.setModuleEnabled(m, v, "test", "test"));
        saved.clear();
        switches.resetForTesting();
    }

    /**
     * Platform-wide controls that the sweep's all-duties staff token would really flip (freeze everything, switch
     * custody or the fraud model off, place legal holds, change the custodian backstop), changing state for every
     * other test. Each has its own dedicated tests; the hostile inputs here are aimed at everything else.
     */
    private static final List<String> PLATFORM_CONTROLS = List.of(
            "/v1/ops/kill-switch", "/v1/ops/kill-switches", "/v1/ops/custody-mode", "/v1/ops/fraud/models",
            "/v1/ops/compliance/legal-holds", "/v1/ops/custodian/config", "/v1/ops/merchants/{merchantId}/custody-mode",
            // Platform-wide configuration: payout ceilings, payment routes, cell placement, revenue accounts, FX rate
            // sources and console settings.
            "/v1/ops/payouts/velocity-ceilings", "/v1/ops/payment-routes", "/v1/ops/cells", "/v1/ops/revenue-sweeps/operating-accounts",
            "/v1/ops/fx/rates/sources", "/v1/ops/fx/rates/synthesize", "/v1/ops/settings");

    @Test
    void noOperationCrashesOrAcceptsNegativeMoney() throws Exception {
        switches.resetForTesting();
        custodyBefore = custody.platformCustody().enabled();
        for (String m : List.of("lending", "credit", "growth", "rolling-reserves", "stored-value", "bill-payments",
                "agent-banking", "fx-trading", "pos", "merchanttools", "fx", "consumer-wallet", "consumer-w2w", "ussd",
                "mandates", "checkout", "restaurant", "pos-elepay-tenders", "pos-recorded-tenders")) {
            saved.putIfAbsent(m, switches.isModuleEnabled(m));
            switches.setModuleEnabled(m, true, "robustness sweep", "test");
        }
        var api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String owner = api.token("robust-owner-" + s);
        String merchant = api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Robust Ltd " + s,
                "tradingName", "Robust", "kind", "merchant", "contactPhone", TestApi.uniquePhone())).body().path("id").asString();
        api.call("POST", "/v1/ops/merchants/" + merchant + "/review", api.token("robust-rev-" + s, "ops"), null, Map.of("decision", "approve"));
        String orderId = api.call("POST", "/v1/pos/orders", owner, s, Map.of("merchantId", merchant, "discountPesewas", 0,
                "taxPesewas", 0, "tipPesewas", 0, "orderType", "TAKEAWAY", "items", List.of(Map.of("itemName", "Rice",
                        "quantity", 1, "unitPricePesewas", 1000, "discountPesewas", 0, "taxPesewas", 0)))).body().path("id").asString();
        String staff = api.token("robust-staff-" + s, "ops", "ops_admin", "finance_ops", "risk_compliance", "onboarding_officer",
                "support_supervisor", "technical_ops", "disputes_officer");

        JsonNode spec = json.readTree(Files.readString(Path.of("docs/openapi.json")));
        Map<String, String> ids = new HashMap<>(Map.of("merchants", merchant, "merchantId", merchant, "orders", orderId, "orderId", orderId));
        // Harvest real ids so the hostile calls reach the handlers, not a 404.
        for (var e : iterable(spec.path("paths").properties().iterator())) {
            if (!e.getValue().has("get") || e.getKey().startsWith("/v1/ops/")) continue;
            String path = fill(e.getKey(), ids);
            if (path != null) harvest(api.call("GET", path, owner, null, null).body(), lastSegment(e.getKey()), ids);
        }

        List<String> crashes = new ArrayList<>();
        List<String> negativeAccepted = new ArrayList<>();
        int calls = 0;
        for (var e : iterable(spec.path("paths").properties().iterator())) {
            String template = e.getKey();
            if (template.startsWith("/v1/public/") || template.startsWith("/v1/ussd/") || template.startsWith("/v1/rails/callbacks")
                    || template.startsWith("/v1/webhooks") || template.startsWith("/v1/auth/")) continue;
            if (PLATFORM_CONTROLS.stream().anyMatch(template::startsWith)) continue;
            String token = template.startsWith("/v1/ops/") ? staff : owner;
            for (String method : List.of("get", "post", "put", "patch", "delete")) {
                JsonNode op = e.getValue().path(method);
                if (op.isMissingNode()) continue;
                String path = fill(template, ids);
                if (path == null) path = fillRandom(template, ids);
                Map<String, Function<Object, Object>> variants = new LinkedHashMap<>();
                variants.put("plausible", v -> v);
                if (!method.equals("get") && !method.equals("delete")) {
                    variants.put("negative numbers", v -> mutateNumbers(v, -1));
                    variants.put("huge numbers", v -> mutateNumbers(v, Long.MAX_VALUE));
                    variants.put("10k strings", v -> mutateStrings(v, "x".repeat(10_000)));
                    variants.put("no body", v -> null);
                }
                Object base = method.equals("get") || method.equals("delete") ? null : sampleBody(spec, op, merchant, ids);
                for (var variant : variants.entrySet()) {
                    Object body = base == null ? null : variant.getValue().apply(deepCopy(base));
                    TestApi.Response r;
                    try {
                        r = api.call(method.toUpperCase(), path, token, "rb-" + UUID.randomUUID(), body);
                    } catch (RuntimeException ex) {
                        crashes.add(method.toUpperCase() + " " + template + " [" + variant.getKey() + "] -> transport " + ex.getClass().getSimpleName());
                        continue;
                    }
                    calls++;
                    String op1 = method.toUpperCase() + " " + template + " [" + variant.getKey() + "]";
                    if (r.status() >= 500) crashes.add(op1 + " -> " + r.status() + " " + abbreviate(r.body()));
                    if (variant.getKey().equals("negative numbers") && r.status() / 100 == 2 && hasMoneyField(base)) {
                        negativeAccepted.add(op1 + " -> " + r.status() + " " + abbreviate(r.body()));
                    }
                }
            }
        }
        System.out.println("ROBUSTNESS calls=" + calls);
        System.out.println("ROBUSTNESS 5xx:\n" + String.join("\n", crashes));
        System.out.println("ROBUSTNESS negative money accepted:\n" + String.join("\n", negativeAccepted));
        assertThat(crashes).as("operations that crash (5xx) on hostile input").isEmpty();
        assertThat(negativeAccepted).as("operations that accept a negative money amount").isEmpty();
    }

    // ---- helpers ------------------------------------------------------------------------------------

    private static <T> Iterable<T> iterable(Iterator<T> it) { return () -> it; }

    private static boolean hasMoneyField(Object body) {
        if (body instanceof Map<?, ?> m) {
            for (var e : m.entrySet()) {
                String k = String.valueOf(e.getKey()).toLowerCase();
                if (e.getValue() instanceof Number && (k.contains("pesewas") || k.contains("amount") || k.equals("total")
                        || k.contains("price") || k.contains("fee"))) return true;
                if (hasMoneyField(e.getValue())) return true;
            }
        } else if (body instanceof List<?> l) {
            for (Object o : l) if (hasMoneyField(o)) return true;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static Object deepCopy(Object v) {
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, x) -> out.put(String.valueOf(k), deepCopy(x)));
            return out;
        }
        if (v instanceof List<?> l) return new ArrayList<>(l.stream().map(ApiRobustnessSweepIT::deepCopy).toList());
        return v;
    }

    private static Object mutateNumbers(Object v, long n) {
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, x) -> out.put(String.valueOf(k), mutateNumbers(x, n)));
            return out;
        }
        if (v instanceof List<?> l) return l.stream().map(x -> mutateNumbers(x, n)).toList();
        if (v instanceof Number) return n;
        return v;
    }

    private static Object mutateStrings(Object v, String big) {
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, x) -> out.put(String.valueOf(k), mutateStrings(x, big)));
            return out;
        }
        if (v instanceof List<?> l) return l.stream().map(x -> mutateStrings(x, big)).toList();
        if (v instanceof String str && !str.matches("[0-9a-f-]{36}") && !str.matches("\\d{4}-\\d{2}-\\d{2}.*")) return big;
        return v;
    }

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
            if (value == null) value = m.group(1).toLowerCase().contains("code") || m.group(1).contains("ref") || m.group(1).equals("key")
                    ? "X" + UUID.randomUUID().toString().substring(0, 8) : UUID.randomUUID().toString();
            m.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String idFor(String name, String before, Map<String, String> ids) {
        if (ids.containsKey(name)) return ids.get(name);
        String segment = lastSegment(before);
        return segment != null ? ids.get(segment) : null;
    }

    private static String lastSegment(String path) {
        String[] parts = path.split("/");
        for (int i = parts.length - 1; i >= 0; i--) if (!parts[i].isEmpty() && !parts[i].startsWith("{")) return parts[i];
        return null;
    }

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
            } else if (v.isContainer()) {
                harvest(v, k, ids);
            }
        }
    }

    private Object sampleBody(JsonNode spec, JsonNode op, String merchant, Map<String, String> ids) {
        JsonNode schema = op.path("requestBody").path("content").path("application/json").path("schema");
        if (schema.isMissingNode()) return null;
        return sample(spec, schema, merchant, ids, 0, "");
    }

    private Object sample(JsonNode spec, JsonNode schema, String merchant, Map<String, String> ids, int depth, String name) {
        if (depth > 4 || schema == null || schema.isMissingNode()) return new LinkedHashMap<>();
        if (schema.has("$ref")) {
            String ref = schema.path("$ref").asString();
            return sample(spec, spec.path("components").path("schemas").path(ref.substring(ref.lastIndexOf('/') + 1)), merchant, ids, depth + 1, name);
        }
        if (schema.has("enum")) return schema.path("enum").get(0).asString();
        String type = schema.path("type").asString("object");
        String n = name.toLowerCase();
        switch (type) {
            case "integer": case "number": return n.contains("count") || n.contains("quantity") ? 1 : 1000;
            case "boolean": return false;
            case "array": return new ArrayList<>(List.of(sample(spec, schema.path("items"), merchant, ids, depth + 1, name)));
            case "string":
                String format = schema.path("format").asString("");
                if (format.equals("uuid")) return name.equals("merchantId") ? merchant : ids.getOrDefault(name, UUID.randomUUID().toString());
                if (format.equals("date")) return java.time.LocalDate.now().plusDays(10).toString();
                if (format.equals("date-time")) return java.time.OffsetDateTime.now().plusDays(10).toString();
                if (n.contains("phone") || n.contains("msisdn")) return TestApi.uniquePhone();
                if (n.contains("email")) return "robust" + UUID.randomUUID().toString().substring(0, 6) + "@example.org";
                if (n.contains("currency")) return "GHS";
                return "Robust " + name;
            default:
                Map<String, Object> out = new LinkedHashMap<>();
                for (var p : schema.path("properties").properties()) out.put(p.getKey(), sample(spec, p.getValue(), merchant, ids, depth + 1, p.getKey()));
                return out;
        }
    }

    private static String abbreviate(JsonNode body) {
        String b = String.valueOf(body);
        return b.length() > 160 ? b.substring(0, 160) + "…" : b;
    }
}
