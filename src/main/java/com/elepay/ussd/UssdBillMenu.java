package com.elepay.ussd;

import com.elepay.checkout.UssdBillPayments;
import com.elepay.ussd.UssdMenu.Response;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
class UssdBillMenu {
    private final UssdBillPayments payments;
    private volatile String currencyCode = "GHS";

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCurrencyCode(@org.springframework.beans.factory.annotation.Value("${elepay.currency.default:GHS}") String currencyCode) {
        if (currencyCode != null && !currencyCode.isBlank()) {
            this.currencyCode = currencyCode.strip().toUpperCase(java.util.Locale.ROOT);
        }
    }

    UssdBillMenu(UssdBillPayments payments) { this.payments = payments; }

    /** A new dial. The gateway may carry the codes in the extension field, in the start input, or in both. */
    Response start(Map<String, String> state, String dialedExtension, String dialedInput) {
        if (!payments.enabled()) return Response.done("ELEPAY bill payments are not available.");
        state.clear();
        List<String> codes = UssdText.bestCodes(dialedExtension, dialedInput, payments.shortCode());
        int known = score(codes);
        if (known > 0) {
            state.put("extension", codes.get(0));
            state.put("step", "bill");
            // A direct dial such as *short*merchant*bill# goes straight to the bill.
            if (known == 2) return billEntered(state, codes.get(1));
            return Response.more("ELEPAY: Enter the bill code on your receipt");
        }
        state.put("step", "extension");
        return Response.more("ELEPAY: Enter the 6-digit merchant number");
    }

    /** How many of the two codes were understood: merchant then bill. */
    static int score(List<String> codes) {
        if (codes.isEmpty() || !validExtension(codes.get(0))) return 0;
        return codes.size() > 1 && validBillCode(codes.get(1)) ? 2 : 1;
    }

    Response step(Map<String, String> state, String input, String caller, String key) {
        if (!payments.enabled()) return Response.done("ELEPAY bill payments are not available.");
        input = input.trim();
        if ("0".equals(input)) return Response.done("Thank you for using ELEPAY");
        return switch (state.getOrDefault("step", "")) {
            case "extension" -> {
                if (!validExtension(input)) yield Response.more("Enter the 6-digit merchant number");
                state.put("extension", input);
                state.put("step", "bill");
                yield Response.more("Enter the bill code on your receipt");
            }
            case "bill" -> {
                String code = input.replace(" ", "").replace("-", "");
                if (!validBillCode(code)) yield Response.more("Enter the 12-digit bill code");
                yield billEntered(state, code);
            }
            case "network" -> {
                String rawOptions = state.get("options");
                List<String> networks = (rawOptions == null || rawOptions.isBlank())
                        ? List.of()
                        : List.of(rawOptions.split(","));
                var liveNetworks = payments.availableNetworks();
                if (liveNetworks.isEmpty()) yield Response.done("No mobile money network is available right now.");
                int chosen = input.matches("[1-9][0-9]?") ? Integer.parseInt(input) : 0;
                if (chosen < 1 || chosen > networks.size()) {
                    state.put("options", String.join(",", liveNetworks));
                    yield Response.more(networkOptions(liveNetworks));
                }
                String network = networks.get(chosen - 1);
                if (!liveNetworks.contains(network)) {
                    state.put("options", String.join(",", liveNetworks));
                    yield Response.more("That network is unavailable.\n" + networkOptions(liveNetworks));
                }
                var bill = payments.lookup(state.get("extension"), state.get("bill"));
                if (!"open".equals(bill.status())) yield status(bill);
                state.put("network", network);
                state.put("approved", Long.toString(bill.total()));
                state.put("step", "confirm");
                yield Response.more(quote(bill) + "\n1. Request mobile money approval\n0. Cancel");
            }
            case "confirm" -> {
                if (!"1".equals(input)) yield Response.more("1. Request mobile money approval\n0. Cancel");
                String extension = state.get("extension");
                String billCode = state.get("bill");
                String network = state.get("network");
                String approved = state.get("approved");
                if (extension == null || billCode == null || network == null || approved == null) {
                    yield Response.done("Session expired. Please dial again.");
                }
                var bill = payments.pay(extension, billCode, caller, network, Long.parseLong(approved), key);
                yield "processing".equals(bill.status())
                        ? Response.receipt("Check your mobile money approval prompt. Dial again with this bill code to check status. Do not pay again.")
                        : Response.receipt(status(bill).message());
            }
            default -> Response.done("Session ended. Dial again to continue.");
        };
    }

    private Response billEntered(Map<String, String> state, String code) {
        var bill = payments.lookup(state.get("extension"), code);
        if (!"open".equals(bill.status())) return status(bill);
        if (!payments.offeredAtTill()) {
            return Response.done("Mobile money bill payments are currently unavailable.");
        }
        var networks = payments.availableNetworks();
        if (networks.isEmpty()) return Response.done("No mobile money network is available right now.");
        state.put("bill", code);
        state.put("options", String.join(",", networks));
        state.put("step", "network");
        return Response.more(quote(bill) + "\n" + networkOptions(networks));
    }

    /**
     * The merchant and bill codes in whatever the gateway passed at the start: an extension field, the full dial
     * string ({@code *short*merchant*bill#}) or {@code merchant*bill}. The shortcode itself is dropped.
     */
    static List<String> dialedCodes(String dialed, String shortCode) {
        if (dialed == null || dialed.isBlank()) return List.of();
        var groups = new java.util.ArrayList<String>();
        var m = java.util.regex.Pattern.compile("[0-9]+").matcher(dialed);
        while (m.find()) groups.add(m.group());
        if (!groups.isEmpty() && shortCode != null && !shortCode.isBlank() && groups.get(0).equals(shortCode)
                && (groups.size() > 1 || !validExtension(groups.get(0)))) {
            groups.remove(0);
        }
        return groups.size() > 2 ? List.copyOf(groups.subList(0, 2)) : List.copyOf(groups);
    }

    private static boolean validBillCode(String value) { return value != null && value.matches("[1-9][0-9]{11}"); }

    private static boolean validExtension(String value) { return value != null && value.matches("[0-9]{6}"); }

    private String quote(UssdBillPayments.Bill bill) {
        return UssdText.name(bill.merchant()) + "\nTotal " + UssdMenu.money(bill.total(), currencyCode)
                + "\nFee included: " + UssdMenu.money(bill.fee(), currencyCode);
    }

    private static String networkOptions(List<String> networks) {
        var result = new StringBuilder("Choose mobile money network");
        for (int i = 0; i < networks.size(); i++) result.append('\n').append(i + 1).append(". ").append(networks.get(i));
        return result.toString();
    }

    private static Response status(UssdBillPayments.Bill bill) {
        return Response.done(switch (bill.status()) {
            case "paid" -> "Payment confirmed. This bill is paid.";
            case "processing" -> "Payment pending. Check your mobile money prompt or dial again for status. Do not pay again.";
            case "open" -> "Payment not confirmed. Check your mobile money balance before trying again.";
            default -> "This bill is no longer payable. Ask the merchant for a current bill.";
        });
    }
}
