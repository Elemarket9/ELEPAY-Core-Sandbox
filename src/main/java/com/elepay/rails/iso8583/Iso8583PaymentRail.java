package com.elepay.rails.iso8583;

import com.elepay.rails.PaymentRail;
import com.elepay.rails.NameVerification;
import com.elepay.rails.iso20022.BankMessages.*;
import java.util.*;

/** Core sees only canonical messages and its existing rail contract. Legacy fields never escape this package. */
public final class Iso8583PaymentRail implements PaymentRail {
    private final BankProfile profile;
    private final Network network;
    public Iso8583PaymentRail(BankProfile profile, Network network) { this.profile=profile; this.network=network; }
    @Override public String bankContract() { return network.bankContract(); }
    @Override public Set<String> bankInstitutions() { return networks(); }
    @Override public NameVerification.Result verifyBankName(String institution,String account) { return verify(institution,account); }
    @Override public boolean requiresCommittedSubmission() { return true; }
    @Override public String name() { return profile.railId(); }
    public String rail() { return "bank"; }
    public Set<String> networks() { return profile.institutions().keySet(); }
    @Override public boolean supports(String direction,String channel,String institution) {
        return "payout".equals(direction) && "bank".equals(channel) && (institution != null && networks().stream().anyMatch(i -> i.equalsIgnoreCase(institution)));
    }
    @Override public PaymentRail.Result payout(Payout p) {
        if (!supports("payout",p.type(),p.network())) return PaymentRail.Result.unavailable("Unsupported bank destination");
        return result(network.credit(new Pacs008(p.reference(),p.network(),p.accountNumber(),p.amount(),p.currency(),p.accountName(),p.description())));
    }
    @Override public PaymentRail.Result query(String direction,String reference,String railReference) {
        if (!"payout".equals(direction)) return PaymentRail.Result.unknown("Unsupported status query");
        return result(network.status(new Pacs028(reference)));
    }
    private PaymentRail.Result result(Pacs002 p) {
        return switch (p.status()) {
            case ACSC -> new PaymentRail.Result(Status.SUCCEEDED,p.networkReference(),p.amount(),p.currency(),null,null,null);
            case RJCT -> new PaymentRail.Result(Status.FAILED,p.networkReference(),p.amount(),p.currency(),null,null,p.networkReference() == null ? "Credit rejected before transmission" : "Definitive bank rejection");
            case PDNG -> new PaymentRail.Result(Status.PENDING,p.networkReference(),null,null,null,null,null);
            case UNKNOWN -> PaymentRail.Result.unknown("Bank outcome requires reconciliation");
            // Nothing reached the bank or the correlation table: Core resets the payout and resends the same reference.
            case NOT_SENT -> new PaymentRail.Result(Status.NOT_FOUND,null,null,null,null,null,"Bank link busy; payout not sent and queued to resend");
        };
    }
    public NameVerification.Result verify(String institution,String account) {
        var r = network.enquire(new Acmt023(UUID.randomUUID().toString(),institution,account));
        return switch (r.verification()) {
            case VERIFIED -> new NameVerification.Result(NameVerification.Outcome.VERIFIED,r.registeredName(),name());
            case NOT_FOUND -> new NameVerification.Result(NameVerification.Outcome.NOT_FOUND,null,name());
            case UNAVAILABLE -> NameVerification.Result.unavailable(name());
        };
    }
    @Override public PaymentRail.Result charge(Charge c) { return PaymentRail.Result.unavailable("Unsupported operation"); }
    @Override public PaymentRail.Result refund(Refund r) { return PaymentRail.Result.unavailable("Unsupported operation"); }
    @Override public Callback verifyCallback(Map<String,String> headers,String body) { throw new InvalidCallbackException("No callback endpoint on ISO edge"); }
    @Override public boolean callbacksAreAuthoritative() { return false; }
}
