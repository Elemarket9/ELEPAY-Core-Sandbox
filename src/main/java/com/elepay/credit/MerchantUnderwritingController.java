package com.elepay.credit;

import com.elepay.identity.Actor;
import com.elepay.identity.Duty;
import com.elepay.ledger.Ledger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

/**
 * Risk runs cash-flow underwriting on a merchant from its own settlement history on ELEPAY, not from figures
 * the applicant typed in. Up to the last 90 days of settlements count as sales and refunds as refunds. Days with
 * no sales count as zero, so gaps in trading show up as volatility. The result is evidence for a loan review;
 * it never approves a loan by itself.
 */
@RestController
@RequestMapping("/v1/ops/credit/merchants/{merchantId}/underwriting")
class MerchantUnderwritingController {
    private static final int WINDOW_DAYS = 90;

    private final CashFlowUnderwritingService underwriting;
    private final Ledger ledger;

    MerchantUnderwritingController(CashFlowUnderwritingService underwriting, Ledger ledger) {
        this.underwriting = underwriting;
        this.ledger = ledger;
    }

    record UnderwritingView(CashFlowUnderwritingService.UnderwritingDecision decision, int operatingDays,
                            int daysAssessed, long grossSalesPesewas, long refundsPesewas) {}

    @PostMapping
    public UnderwritingView underwriteMerchant(@PathVariable UUID merchantId) {
        Actor.current().require(Duty.RISK);
        String account = Ledger.code("merchant", merchantId, "available", Ledger.GHS);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        List<Ledger.Entry> year = ledger.account(account).isPresent()
                ? ledger.statement(account, today.minusDays(365).atStartOfDay().toInstant(ZoneOffset.UTC), Instant.now())
                : List.of();
        var first = year.stream().map(e -> e.postedAt().toLocalDate()).min(LocalDate::compareTo);
        int operatingDays = first.map(d -> (int) ChronoUnit.DAYS.between(d, today) + 1).orElse(0);

        LocalDate start = today.minusDays(Math.min(WINDOW_DAYS, Math.max(operatingDays, 1)) - 1L);
        TreeMap<LocalDate, long[]> days = new TreeMap<>();
        for (LocalDate d = start; !d.isAfter(today); d = d.plusDays(1)) days.put(d, new long[2]);
        long gross = 0, refunds = 0;
        for (Ledger.Entry e : year) {
            long[] day = days.get(e.postedAt().toLocalDate());
            if (day == null) continue;
            if ("settlement".equals(e.kind()) && e.amount() > 0) { day[0] += e.amount(); gross += e.amount(); }
            else if (e.kind() != null && e.kind().contains("refund") && e.amount() < 0) { day[1] -= e.amount(); refunds -= e.amount(); }
        }
        List<CashFlowUnderwritingService.DailyTradingVolume> history = new ArrayList<>();
        if (gross > 0) days.values().forEach(d -> history.add(new CashFlowUnderwritingService.DailyTradingVolume(d[0], d[1])));
        var decision = underwriting.evaluateMerchant(merchantId, history, operatingDays);
        return new UnderwritingView(decision, operatingDays, history.size(), gross, refunds);
    }
}
