package com.elepay.rails.iso20022.nativewire;

import com.elepay.rails.iso20022.BankMessages.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.w3c.dom.Element;
import tools.jackson.databind.ObjectMapper;

/** ISO 20022 native translation transport. Only signed, schema-valid and exactly bound replies are authoritative. */
final class NativeIso20022BankNetwork implements Network {
    interface Wire { Reply send(String operation,String signedXml); }
    record Reply(int status,String body) {}
    record ReturnBundle(String paymentReturn,String statusReport) {}
    private final NativeBankProfile profile;
    private final NativeBankProfile.Loaded header;
    private final Map<String,NativeBankProfile.Loaded> messages;
    private final SignedIsoEnvelope envelope;
    private final Wire wire;
    private final NativeCorrelations correlations;
    private final ObjectMapper json;
    private final SecretKeySpec key;
    private final String contract;
    private final java.util.concurrent.Semaphore slots=new java.util.concurrent.Semaphore(2);
    NativeIso20022BankNetwork(NativeBankProfile profile,NativeBankProfile.Loaded header,
                              Map<String,NativeBankProfile.Loaded> messages,SignedIsoEnvelope envelope,Wire wire,
                              NativeCorrelations correlations,ObjectMapper json,byte[] key) {
        this.profile=profile;this.header=header;this.messages=Map.copyOf(messages);this.envelope=envelope;this.wire=wire;
        this.correlations=correlations;this.json=json;
        if(key.length<32)throw new IllegalArgumentException("Native correlation key too short");
        this.key=new SecretKeySpec(key,"HmacSHA256");
        List<String> identity=new ArrayList<>(List.of(profile.railId(),profile.institution(),profile.localMember(),profile.partnerMember(),
                profile.wrapperNamespace(),profile.wrapperName(),header.xsd(),Objects.toString(header.template(),"")));
        new TreeMap<>(profile.endpoints()).forEach((k,v)->{identity.add(k);identity.add(v);});
        new TreeMap<>(header.spec().fields()).forEach((k,v)->{identity.add(k);identity.add(v);});
        new TreeMap<>(messages).forEach((k,v)->{
            identity.add(k);identity.add(v.spec().version());identity.add(v.xsd());identity.add(Objects.toString(v.template(),""));
            new TreeMap<>(v.spec().fields()).forEach((f,path)->{identity.add(f);identity.add(path);});
        });
        identity.add(new TreeSet<>(profile.definitiveNameRejections()).toString());
        identity.add(new TreeSet<>(profile.definitiveCreditRejections()).toString());
        identity.add(new TreeSet<>(profile.recallAccepted()).toString());identity.add(new TreeSet<>(profile.recallRejected()).toString());
        this.contract="ISO_20022:"+mac(identity.toArray(String[]::new));
    }
    // Operations' console pause (BankLinkSettings): no new credit or enquiry leaves; status, returns and recalls continue.
    private volatile java.util.function.BooleanSupplier paused=()->false;
    void setPaused(java.util.function.BooleanSupplier paused){this.paused=Objects.requireNonNull(paused);}
    @Override public String bankContract(){return contract;}
    private boolean institution(String s){return profile.institution().equalsIgnoreCase(s);}
    @Override public Acmt024 enquire(Acmt023 q) {
        if(paused.getAsBoolean())return new Acmt024(q.messageId(),Verification.UNAVAILABLE,null);
        try {
            if(!institution(q.institution()))throw invalid();
            var response=exchange("acmt023","acmt024",q.messageId(),Map.of("messageId",q.messageId(),
                    "institution",profile.institution(),"account",q.account()));
            var spec=messages.get("acmt024");
            if(!q.messageId().equals(spec.read(response,"originalMessageId"))||!institution(spec.read(response,"institution"))
                    || !q.account().equals(spec.read(response,"account")))throw invalid();
            if("true".equals(spec.read(response,"verified")))return new Acmt024(q.messageId(),Verification.VERIFIED,spec.read(response,"name"));
            if("false".equals(spec.read(response,"verified"))&&profile.definitiveNameRejections().contains(spec.read(response,"reason")))
                return new Acmt024(q.messageId(),Verification.NOT_FOUND,null);
        }catch(RuntimeException ignored){}
        return new Acmt024(q.messageId(),Verification.UNAVAILABLE,null);
    }
    @Override public Pacs002 credit(Pacs008 p) {
        if(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            return unknown(p.endToEndId());
        // A reference the table cannot hold, or that is not a valid ISO EndToEndId, can never have been sent.
        if(p.endToEndId()==null||p.endToEndId().isBlank()||p.endToEndId().length()>128)return notTransmitted(p);
        // Paused by operations: send and record nothing, so Core keeps the payout queued and resends it on resume.
        if(paused.getAsBoolean())return correlations.exists(p.endToEndId())?unknown(p.endToEndId())
                :new Pacs002(p.endToEndId(),TransactionStatus.NOT_SENT,null,null,null);
        boolean acquired=false;
        try {
            // Never leave an impossible request UNKNOWN with no row: no status query could ever settle it.
            // Reject before transmission unless something was already recorded under this reference.
            if(!institution(p.institution())||!"GHS".equals(p.currency())||p.amount()<=0||!validRef(p.endToEndId()))
                return correlations.exists(p.endToEndId())?unknown(p.endToEndId()):notTransmitted(p);
            // A short wait absorbs bursts; a link that stays full sends and records nothing, so Core resends later.
            acquired=slots.tryAcquire(2,java.util.concurrent.TimeUnit.SECONDS);
            if(!acquired)return correlations.exists(p.endToEndId())?unknown(p.endToEndId())
                    :new Pacs002(p.endToEndId(),TransactionStatus.NOT_SENT,null,null,null);
            String payload=null;
            try {
                String requestId=UUID.randomUUID().toString().replace("-","");
                payload=prepare("pacs008",requestId,Map.of("messageId",requestId,"endToEndId",p.endToEndId(),"txId",p.endToEndId(),
                        "institution",profile.institution(),"account",p.account(),"amount",major(p.amount()),"currency",p.currency(),
                        "beneficiary",Objects.toString(p.beneficiary(),""),"narration",Objects.toString(p.remittance(),"")));
            } catch(RuntimeException ignored) { /* No bytes sent; persist the rejection. */ }
            boolean localRejected=payload==null;
            var c=new NativeCorrelations.Credit(p.endToEndId(),profile.railId(),contract,mac("destination",profile.institution(),p.account()),
                    p.amount(),p.currency(),localRejected?TransactionStatus.RJCT:TransactionStatus.UNKNOWN,localRejected);
            if(!correlations.claim(c))return unknown(p.endToEndId());
            if(localRejected)return report(c,TransactionStatus.RJCT);
            final String signedPayload=payload;
            return correlations.locked(c.ref(),found->{
                if(found.isEmpty()||!found.get().equals(c)||!correlations.canSend(c))return unknown(c.ref());
                try{return interpret(c,reply("pacs008","pacs002",signedPayload));}catch(RuntimeException e){return unknown(c.ref());}
            });
        } catch(InterruptedException e){Thread.currentThread().interrupt();return unknown(p.endToEndId());}
        catch(RuntimeException e){return unknown(p.endToEndId());}
        finally{if(acquired)slots.release();}
    }
    private static Pacs002 notTransmitted(Pacs008 p){return new Pacs002(p.endToEndId(),TransactionStatus.RJCT,null,p.amount(),p.currency());}
    @Override public Pacs002 status(Pacs028 q) {
        if(!slots.tryAcquire())return unknown(q.originalEndToEndId());
        try{return correlations.locked(q.originalEndToEndId(),found->{
            if(found.isEmpty())return unknown(q.originalEndToEndId());
            var c=found.get();
            if(!contract.equals(c.contract())||!profile.railId().equals(c.rail()))return unknown(c.ref());
            if(c.status()==TransactionStatus.ACSC||c.status()==TransactionStatus.RJCT)return report(c,c.status());
            if(!correlations.queryPermitted(c))return unknown(c.ref());
            String id=UUID.randomUUID().toString().replace("-","");
            try{return interpret(c,exchange("pacs028","pacs002",id,Map.of("messageId",id,"originalEndToEndId",c.ref(),
                    "originalTxId",c.ref(),"institution",profile.institution(),"amount",major(c.amount()),"currency",c.currency())));}
            catch(RuntimeException e){return unknown(c.ref());}
        });}catch(RuntimeException e){return unknown(q.originalEndToEndId());}finally{slots.release();}
    }
    private Pacs002 interpret(NativeCorrelations.Credit c,Element response) {
        if(response==null)return unknown(c.ref());
        var spec=messages.get("pacs002");
        if(!c.ref().equals(spec.read(response,"originalEndToEndId"))||!c.ref().equals(spec.read(response,"originalTxId"))
                || !institution(spec.read(response,"institution"))||c.amount()!=minor(spec.read(response,"amount"))
                || !c.currency().equals(spec.read(response,"currency")) ||
                !c.destinationMac().equals(mac("destination",profile.institution(),spec.read(response,"account"))))return unknown(c.ref());
        TransactionStatus status=switch(spec.read(response,"status")) {
            case "ACSC"->TransactionStatus.ACSC;
            case "RJCT"->profile.definitiveCreditRejections().contains(spec.read(response,"reason"))?TransactionStatus.RJCT:TransactionStatus.PDNG;
            // Other negative/unknown codes are not final.
            default->TransactionStatus.PDNG;
        };
        correlations.record(c,status);
        return report(c,status);
    }
    private Pacs002 report(NativeCorrelations.Credit c,TransactionStatus status) {
        return new Pacs002(c.ref(),status,c.localRejected()?null:c.ref(),c.amount(),c.currency());
    }
    private Pacs002 unknown(String ref){return new Pacs002(ref,TransactionStatus.UNKNOWN,null,null,null);}
    @Override public Camt029 recall(Camt056 request) {
        if(!institution(request.institution()))throw invalid();
        String id=UUID.randomUUID().toString().replace("-","");
        var wireReply=wire.send("camt056",prepare("camt056",id,Map.of("messageId",id,"caseId",request.caseId(),
                "originalEndToEndId",request.originalEndToEndId(),"originalTxId",request.originalTxId(),
                "institution",profile.institution(),"amount",major(request.amount()),"currency",request.currency(),
                "reason",request.reason(),"narrative",Objects.toString(request.narrative(),""))));
        if(wireReply.status()==202)return new Camt029(request.caseId(),request.originalEndToEndId(),request.originalTxId(),
                profile.institution(),RecallResolution.PENDING,null);
        if(wireReply.status()!=200||wireReply.body()==null)throw invalid();
        var response=verified("camt029",wireReply.body());
        var spec=messages.get("camt029");
        if(!request.caseId().equals(spec.read(response,"caseId"))||
                !request.originalEndToEndId().equals(spec.read(response,"originalEndToEndId"))||
                !request.originalTxId().equals(spec.read(response,"originalTxId"))||!institution(spec.read(response,"institution")))throw invalid();
        String code=spec.read(response,"status");
        var status=profile.recallAccepted().contains(code)?RecallResolution.ACCEPTED:
                profile.recallRejected().contains(code)?RecallResolution.REJECTED:RecallResolution.PENDING;
        return new Camt029(request.caseId(),request.originalEndToEndId(),request.originalTxId(),profile.institution(),status,sha(wireReply.body()));
    }
    @Override public Pacs004 verifySettledReturn(String signedMessage) {
        // A pacs.004 instruction is not sufficient. Require a separate signed ACSC status for that exact return.
        if(signedMessage==null || signedMessage.length()>2*SignedIsoEnvelope.MAX_BYTES)throw invalid();
        var b=json.readValue(signedMessage,ReturnBundle.class);
        var r=verified("pacs004",b.paymentReturn());
        var s=verified("returnStatus",b.statusReport());
        var rs=messages.get("pacs004");var ss=messages.get("returnStatus");
        String returnId=rs.read(r,"returnId"), currency=rs.read(r,"currency");
        long amount=minor(rs.read(r,"amount"));
        if(!"ACSC".equals(ss.read(s,"status"))||!returnId.equals(ss.read(s,"originalEndToEndId"))||
                !returnId.equals(ss.read(s,"originalTxId"))||!institution(rs.read(r,"institution"))||
                !institution(ss.read(s,"institution"))||amount!=minor(ss.read(s,"amount"))||
                !currency.equals(ss.read(s,"currency"))||!"GHS".equals(currency))throw invalid();
        return new Pacs004(returnId,rs.read(r,"originalEndToEndId"),rs.read(r,"originalTxId"),
                profile.institution(),rs.optional(r,"caseId"),amount,currency,rs.read(r,"reason"),sha(signedMessage));
    }
    private Element exchange(String outgoing,String incoming,String id,Map<String,String> values) {
        return reply(outgoing,incoming,prepare(outgoing,id,values));
    }
    private String prepare(String outgoing,String id,Map<String,String> values) {
        var spec=messages.get(outgoing);
        var h=header.document(Map.of("sender",profile.localMember(),"recipient",profile.partnerMember(),"messageId",id,
                "messageType",spec.spec().version(),"createdAt",Instant.now().toString()));
        return envelope.sign(h,spec.document(values),spec.schema());
    }
    private Element reply(String outgoing,String incoming,String payload) {
        var reply=wire.send(outgoing,payload);
        if(reply.status()==202)return null;
        if(reply.status()!=200||reply.body()==null)throw invalid();
        return verified(incoming,reply.body());
    }
    private Element verified(String incoming,String xml) {
        var spec=messages.get(incoming);
        var result=envelope.verify(xml,spec.schema(),spec.spec().namespace());
        if(!profile.partnerMember().equals(header.read(result.header(),"sender"))||
                !profile.localMember().equals(header.read(result.header(),"recipient"))||
                !spec.spec().version().equals(header.read(result.header(),"messageType"))||
                !validRef(header.read(result.header(),"messageId")))throw invalid();
        // Time is verified structurally, and request/return identities provide durable replay protection.
        Instant.parse(header.read(result.header(),"createdAt"));
        return result.document();
    }
    private static boolean validRef(String r){return r!=null&&r.matches("[A-Za-z0-9_-]{1,35}");}
    private static String major(long amount){return BigDecimal.valueOf(amount,2).toPlainString();}
    private static long minor(String amount){if(!amount.matches("[0-9]{1,18}(\\.[0-9]{1,2})?"))throw invalid();return new BigDecimal(amount).movePointRight(2).longValueExact();}
    private String mac(String... values) {
        try{Mac m=Mac.getInstance("HmacSHA256");m.init(key);for(String v:values){byte[] b=Objects.requireNonNull(v).getBytes(StandardCharsets.UTF_8);
            m.update(java.nio.ByteBuffer.allocate(4).putInt(b.length).array());m.update(b);}return HexFormat.of().formatHex(m.doFinal());}
        catch(GeneralSecurityException e){throw new IllegalStateException("Native binding unavailable");}
    }
    private static String sha(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(GeneralSecurityException e){throw invalid();}}
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("Bank XML response does not bind to canonical transaction");}
}
