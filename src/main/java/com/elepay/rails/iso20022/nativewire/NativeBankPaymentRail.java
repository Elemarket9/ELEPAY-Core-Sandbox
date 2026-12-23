package com.elepay.rails.iso20022.nativewire;

import com.elepay.rails.*;
import com.elepay.rails.iso20022.BankMessages.*;
import java.util.*;

final class NativeBankPaymentRail implements PaymentRail {
    private final NativeBankProfile profile;
    private final Network network;
    NativeBankPaymentRail(NativeBankProfile profile,Network network){this.profile=profile;this.network=network;}
    @Override public String name(){return profile.railId();}
    @Override public String bankContract(){return network.bankContract();}
    @Override public Set<String> bankInstitutions(){return Set.of(profile.institution());}
    @Override public boolean requiresCommittedSubmission(){return true;}
    @Override public boolean supports(String direction,String channel,String institution){
        return "payout".equals(direction)&&"bank".equals(channel)&&profile.institution().equalsIgnoreCase(institution);
    }
    @Override public Result payout(Payout p){
        // Nothing is sent for an unsupported destination, so this is a pre-transmission refusal, not an
        // unknown outcome. (send() already refuses a row whose pinned bank contract no longer matches.)
        if(!supports("payout",p.type(),p.network()))return Result.unavailable("Native bank destination not approved");
        return result(network.credit(new Pacs008(p.reference(),p.network(),p.accountNumber(),p.amount(),p.currency(),p.accountName(),p.description())));
    }
    @Override public Result query(String direction,String reference,String railReference){
        return "payout".equals(direction)?result(network.status(new Pacs028(reference))):Result.unknown("Unsupported native status request");
    }
    private static Result result(Pacs002 p){
        return switch(p.status()){
            case ACSC->new Result(Status.SUCCEEDED,p.networkReference(),p.amount(),p.currency(),null,null,null);
            case RJCT->new Result(Status.FAILED,p.networkReference(),p.amount(),p.currency(),null,null,
                    p.networkReference()==null?"Credit rejected before transmission":"Definitive bank rejection");
            case PDNG->new Result(Status.PENDING,p.networkReference(),null,null,null,null,null);
            case UNKNOWN->Result.unknown("Native bank result requires reconciliation");
            case NOT_SENT->new Result(Status.NOT_FOUND,null,null,null,null,null,"Bank link busy; payout not sent and queued to resend");
        };
    }
    @Override public NameVerification.Result verifyBankName(String institution,String account) {
        var r=network.enquire(new Acmt023(UUID.randomUUID().toString().replace("-",""),institution,account));
        return switch(r.verification()){
            case VERIFIED->new NameVerification.Result(NameVerification.Outcome.VERIFIED,r.registeredName(),name());
            case NOT_FOUND->new NameVerification.Result(NameVerification.Outcome.NOT_FOUND,null,name());
            case UNAVAILABLE->NameVerification.Result.unavailable(name());
        };
    }
    @Override public Pacs004 verifySettledBankReturn(String signedMessage) {
        try{return network.verifySettledReturn(signedMessage);}
        catch(RuntimeException e){throw new InvalidCallbackException("Invalid signed return settlement evidence");}
    }
    @Override public Camt029 requestBankRecall(Camt056 request){return network.recall(request);}
    @Override public Result charge(Charge c){return Result.unavailable("Native bank credits only");}
    @Override public Result refund(Refund r){return Result.unavailable("Use approved refund and reservation workflow");}
    @Override public Callback verifyCallback(Map<String,String> headers,String body){throw new InvalidCallbackException("Use bound status query or dedicated signed return evidence");}
    @Override public boolean callbacksAreAuthoritative(){return false;}
}
