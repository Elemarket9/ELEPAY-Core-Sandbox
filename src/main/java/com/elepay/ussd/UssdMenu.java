package com.elepay.ussd;

import com.elepay.checkout.CheckoutChannel;
import com.elepay.common.ApiException;
import com.elepay.common.References;
import com.elepay.payout.MerchantUssdChannel;
import com.elepay.wallet.WalletChannel;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Gateway-neutral USSD menu for basic phones. The caller is identified by the
 * MSISDN the gateway supplies (trusted only after gateway verification) and
 * every money action requires the customer's USSD PIN. Sending uses the same
 * recipient name confirmation as the apps: the registered name is shown
 * before the PIN is requested. Idempotency keys derive from a random id
 * for each run of a session, never from the gateway session id alone: some
 * gateways reuse session ids, and a reused one must not match an old payment.
 */
@Service
class UssdMenu {
    static final String ROOT = "ELEPAY\n1. Balance\n2. Send money\n3. Pay merchant\n0. Exit";
    static final String ROOT_MERCHANT = "ELEPAY\n1. Balance\n2. Send money\n3. Pay merchant\n4. My Business\n0. Exit";
    private static final long DEFAULT_SESSION_IDLE_SECONDS = 300;
    private static final String DEFAULT_CURRENCY = "GHS";
    private static final java.util.Set<String> NOT_PAID_OUT = java.util.Set.of("failed", "rejected", "returned");

    private final JdbcClient db;
    private final WalletChannel wallet;
    private final CheckoutChannel checkout;
    private final ObjectMapper json;
    private final UssdBillMenu billMenu;
    private final MerchantUssdChannel merchantUssd;
    private long sessionIdleSeconds = DEFAULT_SESSION_IDLE_SECONDS;
    private volatile String currencyCode = DEFAULT_CURRENCY;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSessionIdleSeconds(@org.springframework.beans.factory.annotation.Value("${elepay.ussd.session-idle-seconds:300}") long sessionIdleSeconds) {
        if (sessionIdleSeconds > 0) this.sessionIdleSeconds = sessionIdleSeconds;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCurrencyCode(@org.springframework.beans.factory.annotation.Value("${elepay.currency.default:" + DEFAULT_CURRENCY + "}") String currencyCode) {
        if (currencyCode != null && !currencyCode.isBlank()) {
            this.currencyCode = currencyCode.strip().toUpperCase(java.util.Locale.ROOT);
        }
    }

    UssdMenu(JdbcClient db, WalletChannel wallet, CheckoutChannel checkout, ObjectMapper json,
             UssdBillMenu billMenu, MerchantUssdChannel merchantUssd) {
        this.db = db;
        this.wallet = wallet;
        this.checkout = checkout;
        this.json = json;
        this.billMenu = billMenu;
        this.merchantUssd = merchantUssd;
    }

    record Request(String gateway, String sessionId, String msisdn, String input, boolean start) {}

    /** {@code receipt}: the outcome of a money step, repeated if the gateway asks for the final step again. */
    record Response(String message, boolean end, boolean receipt) {
        static Response more(String m) { return new Response(m, false, false); }
        static Response done(String m) { return new Response(UssdText.clamp(m), true, false); }
        static Response receipt(String m) { return new Response(UssdText.clamp(m), true, true); }
    }

    /**
     * Not transactional as a whole: lookups, PIN checks, transfers and
     * payments each commit or roll back on their own, so a declined step
     * never poisons the session update.
     */
    Response handle(Request request) {
        String msisdn = References.msisdn(request.msisdn());
        Map<String, String> state = load(request, msisdn);
        if (!request.start() && state.containsKey(DONE)) return Response.receipt(state.get(DONE));
        // Dialling again under the same live session id stays the same run, so a replayed session cannot pay twice.
        // Once a run has already completed (DONE), a fresh start rotates the payment/send run id (so repeat
        // same-amount purchases on gateways that reuse session ids really move money), while preserving the
        // merchant withdrawal run id (wdRun) for the idle window so a replayed withdrawal session never double-pays.
        boolean restartAfterDone = request.start() && state.containsKey(DONE);
        String wdRun = state.getOrDefault(WD_RUN, run(state, request));
        String run = restartAfterDone ? UUID.randomUUID().toString() : run(state, request);
        Optional<WalletChannel.Customer> customer = wallet.activeCustomerByPhone(msisdn);
        if (customer.isEmpty()) return finish(request, msisdn, Response.done("This number has no active ELEPAY wallet. Register in the ELEPAY app."));
        if (!customer.get().hasPin()) return finish(request, msisdn, Response.done("Set your USSD PIN in the ELEPAY app first."));
        String input = request.input() == null ? "" : request.input().trim();
        Response response;
        try {
            response = step(customer.get(), msisdn, state, request.start() || state.isEmpty() ? null : input, run, wdRun);
        } catch (ApiException e) {
            state.clear();
            response = Response.done("idempotency_conflict".equals(e.code())
                    ? "You just made this same payment. Check your balance before paying again." : e.getMessage());
        } catch (IllegalArgumentException | NullPointerException e) {
            state.clear();
            response = Response.done("Session expired. Please dial again.");
        }
        return conclude(request, msisdn, state, run, wdRun, response);
    }

    Response handleMerchant(Request request, String dialedExtension) {
        String msisdn = References.msisdn(request.msisdn());
        var state = load(request, msisdn);
        if (!request.start() && state.containsKey(DONE)) return Response.receipt(state.get(DONE));
        // The bill itself refuses a second payment, so every new dial is a new run and can retry a declined prompt.
        String run = request.start() ? UUID.randomUUID().toString() : run(state, request);
        Response response;
        try {
            boolean fresh = request.start() || state.isEmpty();
            response = fresh ? billMenu.start(state, nonBlank(dialedExtension), nonBlank(request.input()))
                    : billMenu.step(state, request.input() == null ? "" : request.input(), msisdn, "ussd:" + run);
        } catch (ApiException e) {
            response = Response.done(e.getMessage());
        } catch (IllegalArgumentException | NullPointerException e) {
            state.clear();
            response = Response.done("Session expired. Please dial again.");
        }
        return conclude(request, msisdn, state, run, null, response);
    }

    private static final String RUN = "run";
    private static final String WD_RUN = "wdRun";
    private static final String DONE = "done";

    /** Sessions already open when run ids were introduced have none; they keep their session id until they end. */
    private static String run(Map<String, String> state, Request request) {
        if (state.isEmpty()) return UUID.randomUUID().toString();
        return state.getOrDefault(RUN, request.sessionId());
    }

    private Response conclude(Request request, String msisdn, Map<String, String> state, String run, String wdRun, Response response) {
        if (response.end() && !response.receipt()) return finish(request, msisdn, response);
        if (response.receipt()) {
            // Keep only the receipt, until the session would have idled out, in case the reply was lost on the way.
            state.clear();
            state.put(DONE, response.message());
        }
        state.put(RUN, run);
        if (wdRun != null) state.put(WD_RUN, wdRun);
        if (save(request, msisdn, state) || response.end()) return response;
        return Response.done("Session conflict. Please dial again.");
    }

    private static String nonBlank(String v) { return v == null ? "" : v.strip(); }

    /** Deletes an active session on explicit gateway end notification, scoped to the caller MSISDN. */
    void end(String gateway, String sessionId, String rawMsisdn) {
        if (sessionId == null || sessionId.isBlank() || rawMsisdn == null || rawMsisdn.isBlank()) {
            return;
        }
        try {
            String msisdn = References.msisdn(rawMsisdn);
            db.sql("DELETE FROM ussd_session WHERE session_id = :id AND msisdn = :m")
                    .param("id", gateway + ":" + sessionId)
                    .param("m", msisdn)
                    .update();
        } catch (ApiException ignored) {
            // Invalid MSISDN format on end event; nothing to delete
        }
    }

    private Response step(WalletChannel.Customer c, String msisdn, Map<String, String> s, String input, String run, String wdRun) {
        String step = s.getOrDefault("step", "root");
        if (input == null) {
            s.clear();
            s.put("step", "root");
            return Response.more(rootMenu(c, msisdn));
        }
        switch (step) {
            case "root" -> {
                return switch (input) {
                    case "1" -> { s.put("step", "balance_pin"); yield Response.more("Enter PIN"); }
                    case "2" -> { s.put("step", "send_phone"); yield Response.more("Enter recipient number"); }
                    case "3" -> { s.put("step", "pay_code"); yield Response.more("Enter merchant code"); }
                    case "4" -> {
                        var bound = merchantUssd.listBoundMerchants(c.subject(), msisdn);
                        if (bound.isEmpty()) {
                            yield Response.more("Invalid choice\n" + ROOT);
                        }
                        if (bound.size() == 1) {
                            yield enterBusinessMenu(s, bound.get(0));
                        }
                        yield openStorePicker(s, bound);
                    }
                    case "0" -> Response.done("Thank you for using ELEPAY");
                    default -> Response.more("Invalid choice\n" + rootMenu(c, msisdn));
                };
            }
            case "balance_pin" -> {
                Response denied = pin(c, input);
                if (denied != null) return denied;
                return Response.done("Available balance: " + formatMoney(wallet.availableBalance(c.id())));
            }
            case "send_phone" -> {
                WalletChannel.Recipient r = wallet.lookupWallet(c, input);
                if (!"verified".equals(r.status())) return Response.done(r.message());
                s.put("confirmation", r.confirmationId().toString());
                s.put("name", UssdText.name(r.verifiedName()));
                s.put("destination", r.destination());
                s.put("step", "send_amount");
                return Response.more("Send to " + s.get("name") + " (" + r.destination() + ")\nEnter amount in " + currencyCode);
            }
            case "send_amount" -> {
                Long amount = parseAmount(input);
                if (amount == null) return Response.more(retryAmountMessage());
                long fee = wallet.transferFee(amount);
                long total = Math.addExact(amount, fee);
                s.put("amount", Long.toString(amount));
                s.put("step", "send_pin");
                return Response.more("Send " + formatMoney(amount) + " to " + s.get("name") + " " + s.get("destination")
                        + "\nFee " + formatMoney(fee) + ", total " + formatMoney(total) + "\nEnter PIN to confirm");
            }
            case "send_pin" -> {
                Response denied = pin(c, input);
                if (denied != null) return denied;
                var sent = wallet.send(c, UUID.fromString(s.get("confirmation")), Long.parseLong(s.get("amount")),
                        "ussd:" + run + ":send:" + s.get("destination") + ":" + s.get("amount"));
                return Response.receipt("Sent " + formatMoney(sent.amount()) + " to " + s.get("name") + ". Ref " + sent.reference());
            }
            case "pay_code" -> {
                if (!input.matches("[0-9]{6}")) return Response.more("Enter the 6-digit merchant code");
                String name = checkout.payableMerchantName(input).map(UssdText::name).orElse(null);
                if (name == null) return Response.done("No active merchant uses this code");
                s.put("code", input);
                s.put("name", name);
                s.put("step", "pay_amount");
                return Response.more("Pay " + name + "\nEnter amount in " + currencyCode);
            }
            case "pay_amount" -> {
                Long amount = parseAmount(input);
                if (amount == null) return Response.more(retryAmountMessage());
                long fee = checkout.walletFee(amount);
                s.put("amount", Long.toString(amount));
                s.put("approved", Long.toString(amount + fee));
                s.put("step", "pay_pin");
                return Response.more("Pay " + s.get("name") + " " + formatMoney(amount) + "\nFee " + formatMoney(fee) + ", total "
                        + formatMoney(amount + fee) + "\nEnter PIN to confirm");
            }
            case "pay_pin" -> {
                Response denied = pin(c, input);
                if (denied != null) return denied;
                var paid = checkout.payMerchantCode(c.id(), "ussd:" + c.subject(), s.get("code"),
                        Long.parseLong(s.get("amount")), Long.parseLong(s.get("approved")),
                        "ussd:" + run + ":pay:" + s.get("code") + ":" + s.get("amount"));
                return Response.receipt("Paid " + formatMoney(paid.total()) + " to " + UssdText.name(paid.merchant()) + ". Ref " + paid.reference());
            }
            case "biz_pick" -> {
                if ("0".equals(input)) {
                    s.clear();
                    s.put("step", "root");
                    return Response.more(rootMenu(c, msisdn));
                }
                var bound = merchantUssd.listBoundMerchants(c.subject(), msisdn);
                if (bound.isEmpty()) {
                    return Response.done("This phone is not authorized for this business.");
                }
                List<String> storeIds = splitIds(s.get("storeIds"));
                if (storeIds.isEmpty()) {
                    storeIds = bound.stream().map(m -> m.id().toString()).toList();
                    s.put("storeIds", String.join(",", storeIds));
                }
                Integer idx = parseChoice(input, storeIds.size());
                if (idx == null) {
                    s.put("storeIds", joinIds(bound));
                    boolean more = turnPage(s, input, bound.size());
                    return Response.more((more ? "" : "Invalid choice\n") + formatStorePicker(bound, page(s)));
                }
                UUID chosenId = UUID.fromString(storeIds.get(idx - 1));
                var chosen = bound.stream().filter(m -> m.id().equals(chosenId)).findFirst().orElse(null);
                if (chosen == null) {
                    return Response.done("Selected business is no longer available. Dial again.");
                }
                return enterBusinessMenu(s, chosen);
            }
            case "biz_menu" -> {
                UUID merchantId = UUID.fromString(s.get("merchantId"));
                var boundList = merchantUssd.listBoundMerchants(c.subject(), msisdn);
                var currentBound = boundList.stream()
                        .filter(m -> m.id().equals(merchantId))
                        .findFirst()
                        .orElse(null);
                if (currentBound == null) {
                    return Response.done("This phone is not authorized for this business.");
                }
                return switch (input) {
                    case "1" -> {
                        s.put("step", "biz_earnings_pin");
                        yield Response.more("Enter PIN");
                    }
                    case "2" -> {
                        if (currentBound.isNonCustodial()) {
                            yield Response.done(MerchantUssdChannel.NON_CUSTODIAL_NOTICE);
                        }
                        if (currentBound.isCoolingOff(OffsetDateTime.now())) {
                            yield Response.done("USSD withdrawals are locked during SIM change cooling-off until "
                                    + merchantUssd.formatBusinessTime(currentBound.coolingOffUntil()) + ".");
                        }
                        s.put("step", "biz_wd_auth_pin");
                        yield Response.more("Enter PIN");
                    }
                    case "3" -> {
                        s.put("step", "biz_history_pin");
                        yield Response.more("Enter PIN");
                    }
                    case "0" -> {
                        s.clear();
                        if (boundList.size() > 1) {
                            yield openStorePicker(s, boundList);
                        }
                        s.put("step", "root");
                        yield Response.more(rootMenu(c, msisdn));
                    }
                    default -> Response.more("Invalid choice\n" + businessMenu(currentBound.tradingName()));
                };
            }
            case "biz_earnings_pin" -> {
                Response denied = pin(c, input);
                if (denied != null) return denied;
                var summary = merchantUssd.earningsSummary(UUID.fromString(s.get("merchantId")), c.subject(), msisdn);
                if (summary.nonCustodial()) {
                    return Response.done(UssdText.name(summary.tradingName())
                            + "\nToday's sales: " + formatMoney(summary.todaySalesPesewas())
                            + " (" + summary.todaySalesCount() + ")"
                            + "\n" + MerchantUssdChannel.NON_CUSTODIAL_NOTICE);
                }
                return Response.done(UssdText.name(summary.tradingName())
                        + "\nAvailable: " + formatMoney(summary.availablePesewas())
                        + "\nPending: " + formatMoney(summary.pendingPesewas())
                        + "\nToday's sales: " + formatMoney(summary.todaySalesPesewas())
                        + " (" + summary.todaySalesCount() + ")");
            }
            case "biz_wd_auth_pin" -> {
                Response denied = pin(c, input);
                if (denied != null) return denied;
                s.put("pinVerified", "true");
                return startMerchantWithdrawal(c, msisdn, s, UUID.fromString(s.get("merchantId")));
            }
            case "biz_wd_dest" -> {
                if (!"true".equals(s.get("pinVerified"))) {
                    return Response.done("Session expired. Please dial again.");
                }
                UUID merchantId = UUID.fromString(s.get("merchantId"));
                var currentBound = findBoundMerchant(c, msisdn, merchantId);
                if (currentBound == null) {
                    return Response.done("This phone is not authorized for this business.");
                }
                if ("0".equals(input)) {
                    s.remove("destIds");
                    s.remove("pinVerified");
                    s.put("step", "biz_menu");
                    return Response.more(businessMenu(currentBound.tradingName()));
                }
                List<String> destIds = splitIds(s.get("destIds"));
                var dests = merchantUssd.verifiedDestinations(merchantId, c.subject(), msisdn);
                if (dests.isEmpty()) {
                    return Response.done("No verified settlement account ready. Add and verify one in ELEPAY first.");
                }
                Integer idx = parseChoice(input, destIds.size());
                if (idx == null) {
                    s.put("destIds", joinDestIds(dests));
                    boolean more = turnPage(s, input, dests.size());
                    return Response.more((more ? "" : "Invalid choice\n") + formatDestinationPicker(dests, page(s)));
                }
                UUID chosenId = UUID.fromString(destIds.get(idx - 1));
                var chosen = dests.stream().filter(d -> d.id().equals(chosenId)).findFirst().orElse(null);
                if (chosen == null) {
                    return Response.done("Selected settlement account is no longer ready. Dial again.");
                }
                var summary = merchantUssd.earningsSummary(merchantId, c.subject(), msisdn);
                if (summary.availablePesewas() <= 0) {
                    return Response.done("Available balance is " + formatMoney(0) + ". Nothing to withdraw.");
                }
                s.put("destId", chosen.id().toString());
                s.put("destName", UssdText.name(chosen.accountName()));
                s.put("destLabel", UssdText.account(chosen.displayLabel()));
                s.put("step", "biz_wd_amount");
                return Response.more("Available: " + formatMoney(summary.availablePesewas()) + "\nEnter amount in " + currencyCode);
            }
            case "biz_wd_amount" -> {
                if (!"true".equals(s.get("pinVerified"))) {
                    return Response.done("Session expired. Please dial again.");
                }
                UUID merchantId = UUID.fromString(s.get("merchantId"));
                if (findBoundMerchant(c, msisdn, merchantId) == null) {
                    return Response.done("This phone is not authorized for this business.");
                }
                Long amount = parseAmount(input);
                if (amount == null) return Response.more(retryAmountMessage());
                var summary = merchantUssd.earningsSummary(merchantId, c.subject(), msisdn);
                if (amount > summary.availablePesewas()) {
                    return Response.done("Insufficient available balance. Available: " + formatMoney(summary.availablePesewas()));
                }
                long largePayout = merchantUssd.largePayoutThresholdPesewas();
                if (amount >= largePayout) {
                    return Response.done("Withdrawals of " + formatMoney(largePayout)
                            + " or more require approval in the ELEPAY app or web dashboard.");
                }
                long usedToday = merchantUssd.ussdDailyUsedPesewas(merchantId);
                if (usedToday >= largePayout || amount > largePayout - usedToday) {
                    long remaining = Math.max(0L, largePayout - usedToday);
                    return Response.done("Daily USSD withdrawal limit reached. Remaining: "
                            + formatMoney(remaining) + ". Use the ELEPAY app or web dashboard.");
                }
                s.put("amount", Long.toString(amount));
                s.put("step", "biz_wd_confirm");
                return Response.more(formatWithdrawalConfirm(amount, s));
            }
            case "biz_wd_confirm" -> {
                if (!"true".equals(s.get("pinVerified"))) {
                    return Response.done("Session expired. Please dial again.");
                }
                UUID merchantId = UUID.fromString(s.get("merchantId"));
                if (findBoundMerchant(c, msisdn, merchantId) == null) {
                    return Response.done("This phone is not authorized for this business.");
                }
                if ("0".equals(input)) {
                    return Response.done("Withdrawal cancelled.");
                }
                if (!"1".equals(input)) {
                    return Response.more("Invalid choice\n" + formatWithdrawalConfirm(Long.parseLong(s.get("amount")), s));
                }
                var result = merchantUssd.withdraw(
                        merchantId,
                        c.subject(),
                        msisdn,
                        UUID.fromString(s.get("destId")),
                        Long.parseLong(s.get("amount")),
                        "ussd:" + wdRun + ":merchant-withdraw:" + s.get("destId") + ":" + s.get("amount"));
                if (NOT_PAID_OUT.contains(result.status())) {
                    return Response.receipt("Withdrawal of " + formatMoney(result.amountPesewas()) + " to "
                            + UssdText.account(result.maskedDestination()) + " was not completed. Ref " + result.reference()
                            + " (" + result.status() + ")");
                }
                return Response.receipt("Withdrew " + formatMoney(result.amountPesewas()) + " to "
                        + result.maskedDestination() + ". Ref " + result.reference() + " (" + result.status() + ")");
            }
            case "biz_history_pin" -> {
                Response denied = pin(c, input);
                if (denied != null) return denied;
                var items = merchantUssd.recentWithdrawals(UUID.fromString(s.get("merchantId")), c.subject(), msisdn, 3);
                if (items.isEmpty()) {
                    return Response.done("No withdrawals yet.");
                }
                StringBuilder out = new StringBuilder("Last withdrawals:");
                for (int i = 0; i < items.size(); i++) {
                    var item = items.get(i);
                    out.append('\n').append(i + 1).append(". ")
                            .append(formatMoney(item.amountPesewas())).append(' ')
                            .append(item.maskedDestination())
                            .append(" (").append(item.status()).append(')');
                }
                return Response.done(out.toString());
            }
            default -> {
                s.clear();
                s.put("step", "root");
                return Response.more(rootMenu(c, msisdn));
            }
        }
    }

    private String rootMenu(WalletChannel.Customer c, String msisdn) {
        return merchantUssd.listBoundMerchants(c.subject(), msisdn).isEmpty() ? ROOT : ROOT_MERCHANT;
    }

    private MerchantUssdChannel.BoundMerchant findBoundMerchant(WalletChannel.Customer c, String msisdn, UUID merchantId) {
        return merchantUssd.listBoundMerchants(c.subject(), msisdn).stream()
                .filter(m -> m.id().equals(merchantId))
                .findFirst()
                .orElse(null);
    }

    private Response enterBusinessMenu(Map<String, String> s, MerchantUssdChannel.BoundMerchant m) {
        s.put("merchantId", m.id().toString());
        s.put("step", "biz_menu");
        return Response.more(businessMenu(m.tradingName()));
    }

    private static String businessMenu(String tradingName) {
        return UssdText.name(tradingName) + "\n1. Earnings & balance\n2. Withdraw funds\n3. Last 3 withdrawals\n0. Back";
    }

    private String formatWithdrawalConfirm(long amount, Map<String, String> s) {
        return "Withdraw " + formatMoney(amount) + " to " + s.get("destName")
                + " (" + s.get("destLabel") + ")\nFee " + formatMoney(0) + "\n1. Confirm\n0. Cancel";
    }

    private static String formatStorePicker(List<MerchantUssdChannel.BoundMerchant> stores, int page) {
        return UssdText.page("My Business", stores.size(), page, i -> UssdText.option(stores.get(i).tradingName()));
    }

    private static String formatDestinationPicker(List<MerchantUssdChannel.VerifiedDestination> dests, int page) {
        return UssdText.page("Select account", dests.size(), page, i -> UssdText.account(dests.get(i).displayLabel()));
    }

    private static String joinIds(List<MerchantUssdChannel.BoundMerchant> stores) {
        return stores.stream().map(m -> m.id().toString()).collect(Collectors.joining(","));
    }

    private static String joinDestIds(List<MerchantUssdChannel.VerifiedDestination> dests) {
        return dests.stream().map(d -> d.id().toString()).collect(Collectors.joining(","));
    }

    private static List<String> splitIds(String csv) {
        return csv == null || csv.isBlank() ? List.of() : Arrays.asList(csv.split(","));
    }

    private Response startMerchantWithdrawal(WalletChannel.Customer c, String msisdn, Map<String, String> s, UUID merchantId) {
        var bound = merchantUssd.listBoundMerchants(c.subject(), msisdn).stream()
                .filter(m -> m.id().equals(merchantId))
                .findFirst()
                .orElse(null);
        if (bound == null) {
            return Response.done("This phone is not authorized for this business.");
        }
        if (bound.isNonCustodial()) {
            return Response.done(MerchantUssdChannel.NON_CUSTODIAL_NOTICE);
        }
        if (bound.isCoolingOff(OffsetDateTime.now())) {
            return Response.done("USSD withdrawals are locked during SIM change cooling-off until "
                    + merchantUssd.formatBusinessTime(bound.coolingOffUntil()) + ".");
        }
        var dests = merchantUssd.verifiedDestinations(merchantId, c.subject(), msisdn);
        if (dests.isEmpty()) {
            return Response.done("No verified settlement account ready. Add and verify one in ELEPAY first.");
        }
        s.put("destIds", joinDestIds(dests));
        s.remove("page");
        s.put("step", "biz_wd_dest");
        return Response.more(formatDestinationPicker(dests, 0));
    }

    private static Integer parseChoice(String input, int max) {
        if (input == null || !input.matches("[0-9]{1,2}")) return null;
        int n = Integer.parseInt(input);
        return (n >= 1 && n <= Math.min(max, UssdText.MAX_CHOICES)) ? n : null;
    }

    private static int page(Map<String, String> s) { return Integer.parseInt(s.getOrDefault("page", "0")); }

    private static boolean turnPage(Map<String, String> s, String input, int size) {
        if (!UssdText.MORE.equals(input) || size <= UssdText.PAGE_SIZE) return false;
        s.put("page", Integer.toString(UssdText.pageIndex(size, page(s) + 1)));
        return true;
    }

    private static Response openStorePicker(Map<String, String> s, List<MerchantUssdChannel.BoundMerchant> stores) {
        s.put("storeIds", joinIds(stores));
        s.remove("page");
        s.put("step", "biz_pick");
        return Response.more(formatStorePicker(stores, 0));
    }

    @org.springframework.beans.factory.annotation.Value("${elepay.wallet.ussd-pin.temp-lock-minutes:30}")
    private int tempLockMinutes = 30;

    private Response pin(WalletChannel.Customer c, String input) {
        return switch (wallet.checkPin(c.id(), input)) {
            case OK -> null;
            case WRONG -> Response.done("Wrong PIN. Dial again to retry.");
            case LOCKED -> Response.done("Too many wrong PINs. USSD is locked for " + tempLockMinutes + " minutes (or until unlocked by support).");
            case NOT_SET -> Response.done("Set your USSD PIN in the ELEPAY app first.");
        };
    }

    private static Long parseAmount(String input) {
        if (!input.matches("[0-9]{1,7}(\\.[0-9]{1,2})?")) return null;
        String[] parts = input.split("\\.");
        long pesewas = Long.parseLong(parts[0]) * 100 + (parts.length > 1 ? Long.parseLong((parts[1] + "0").substring(0, 2)) : 0);
        return pesewas > 0 ? pesewas : null;
    }

    private String retryAmountMessage() {
        return "Invalid amount. Enter a positive amount in " + currencyCode + ", e.g. 12.50.";
    }

    private String formatMoney(long pesewas) {
        return money(pesewas, currencyCode);
    }

    static String money(long pesewas) {
        return money(pesewas, DEFAULT_CURRENCY);
    }

    static String money(long pesewas, String currency) {
        if (pesewas < 0) {
            long abs = Math.abs(pesewas);
            return "-%s %d.%02d".formatted(currency, abs / 100, abs % 100);
        }
        return "%s %d.%02d".formatted(currency, pesewas / 100, pesewas % 100);
    }

    private com.elepay.common.ScheduledJobLock jobLock;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setJobLock(com.elepay.common.ScheduledJobLock jobLock) {
        this.jobLock = jobLock;
    }

    @org.springframework.scheduling.annotation.Scheduled(
            fixedDelayString = "${elepay.ussd.session-cleanup-ms:300000}",
            initialDelayString = "${elepay.ussd.session-cleanup-ms:300000}")
    void purgeExpiredSessions() {
        if (jobLock != null) {
            jobLock.runIfLeader("ussd-session-cleanup", this::purgeExpiredSessionsNow);
        } else {
            purgeExpiredSessionsNow();
        }
    }

    int purgeExpiredSessionsNow() {
        int total = 0;
        for (int batch = 0; batch < 20; batch++) {
            int deleted = db.sql("""
                    DELETE FROM ussd_session
                    WHERE ctid IN (
                        SELECT ctid FROM ussd_session
                        WHERE updated_at < now() - make_interval(secs => :idleSeconds)
                        LIMIT 10000
                    )""")
                    .param("idleSeconds", sessionIdleSeconds)
                    .update();
            total += deleted;
            if (deleted < 10_000) break;
        }
        return total;
    }

    private Map<String, String> load(Request request, String msisdn) {
        return db.sql("SELECT msisdn, state::text, updated_at FROM ussd_session WHERE session_id = :id")
                .param("id", request.gateway() + ":" + request.sessionId())
                .query((rs, i) -> {
                    boolean fresh = rs.getObject(3, OffsetDateTime.class).isAfter(OffsetDateTime.now().minusSeconds(sessionIdleSeconds));
                    if (!rs.getString(1).equals(msisdn) || !fresh) return new HashMap<String, String>();
                    String raw = rs.getString(2);
                    if (raw == null || raw.isBlank()) return new HashMap<String, String>();
                    try {
                        Map<String, String> parsed = json.readValue(raw, new TypeReference<Map<String, String>>() {});
                        return parsed == null ? new HashMap<String, String>() : new HashMap<>(parsed);
                    } catch (RuntimeException ignored) {
                        return new HashMap<String, String>();
                    }
                }).optional().orElseGet(HashMap::new);
    }

    /**
     * Persists session state while enforcing strict MSISDN ownership:
     * only overwrites an existing session row if it belongs to the same MSISDN
     * or has expired past {@link #DEFAULT_SESSION_IDLE_SECONDS}.
     */
    private boolean save(Request request, String msisdn, Map<String, String> state) {
        int updated = db.sql("""
                INSERT INTO ussd_session (session_id, msisdn, state, gateway, updated_at)
                VALUES (:id, :m, CAST(:s AS jsonb), :g, now())
                ON CONFLICT (session_id) DO UPDATE
                SET msisdn = EXCLUDED.msisdn,
                    state = EXCLUDED.state,
                    updated_at = now()
                WHERE ussd_session.msisdn = EXCLUDED.msisdn
                   OR ussd_session.updated_at < now() - make_interval(secs => :idleSeconds)""")
                .param("id", request.gateway() + ":" + request.sessionId())
                .param("m", msisdn)
                .param("s", json.writeValueAsString(state))
                .param("g", request.gateway())
                .param("idleSeconds", sessionIdleSeconds)
                .update();
        return updated > 0;
    }

    private Response finish(Request request, String msisdn, Response response) {
        db.sql("DELETE FROM ussd_session WHERE session_id = :id AND msisdn = :m")
                .param("id", request.gateway() + ":" + request.sessionId())
                .param("m", msisdn)
                .update();
        return response;
    }
}
