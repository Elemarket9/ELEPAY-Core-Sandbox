package com.elepay.rails;

import com.elepay.identity.Actor;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Operations' read-only view of the installed settlement-bank links: what each serves, whether it is paused or
 * connected, and how many payouts on it still await a final bank answer. Pausing is a console setting
 * (BankLinkSettings, maker-checker); going live is a bank route approval (/v1/ops/payment-routes).
 */
@RestController
@RequestMapping("/v1/ops/bank-links")
class BankLinkController {
    private final ObjectProvider<InstalledBankLink> links;
    private final JdbcClient db;

    BankLinkController(ObjectProvider<InstalledBankLink> links, JdbcClient db) {
        this.links = links;
        this.db = db;
    }

    record LinkView(String protocol, String slot, String railId, List<String> institutions, String contract,
                    boolean paused, Boolean connected, long awaitingBankAnswer, OffsetDateTime oldestAwaitingSince,
                    String pauseSetting) {}

    private record Awaiting(long count, OffsetDateTime oldest) {}

    @GetMapping
    public List<LinkView> bankLinks() {
        Actor.current().require(com.elepay.identity.Duty.VIEW_TECHNICAL);
        return links.orderedStream()
                .sorted(Comparator.comparing(InstalledBankLink::protocol).thenComparing(InstalledBankLink::slot))
                .map(l -> {
                    var awaiting = awaiting(l);
                    return new LinkView(l.protocol(), l.slot(), l.railId(), l.institutions().stream().sorted().toList(),
                            l.contract().get(), l.paused().getAsBoolean(), l.connected().get(), awaiting.count(),
                            awaiting.oldest(), BankLinkSettings.pausedFor(l.protocol(), l.slot()).key());
                }).toList();
    }

    /** Credits on this link with no final bank answer yet (status UNKNOWN or PDNG in its correlation table). */
    private Awaiting awaiting(InstalledBankLink link) {
        String table = "iso8583".equals(link.protocol()) ? "iso8583_edge_credit" : "iso20022_edge_credit";
        return db.sql("SELECT count(*), min(created_at) FROM " + table
                        + " WHERE rail_id = :rail AND status IN ('UNKNOWN','PDNG')")
                .param("rail", link.railId())
                .query((rs, n) -> new Awaiting(rs.getLong(1), rs.getObject(2, OffsetDateTime.class))).single();
    }
}
