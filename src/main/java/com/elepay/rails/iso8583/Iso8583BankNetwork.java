package com.elepay.rails.iso8583;

import com.elepay.rails.iso20022.BankMessages.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import static com.elepay.rails.iso8583.Iso8583Codec.*;

/** The sole translation boundary. No account changes or ledger writes occur here. */
public final class Iso8583BankNetwork implements Network {
    private final BankProfile profile;
    private final Iso8583Transport transport;
    private final EdgeCorrelations correlations;
    private final SecretKeySpec macKey;
    private final String routeBinding;
    private final Duration enquiryTimeout, paymentTimeout;
    private final Clock clock;
    // Bound database locks/connections, leaving capacity for Core settlement and checkout.
    private final java.util.concurrent.Semaphore financialSlots = new java.util.concurrent.Semaphore(2);
    private static final DateTimeFormatter DE7 = DateTimeFormatter.ofPattern("MMddHHmmss",Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DE12 = DateTimeFormatter.ofPattern("yyMMddHHmmss",Locale.ROOT).withZone(ZoneOffset.UTC);
    public Iso8583BankNetwork(BankProfile profile, Iso8583Transport transport, EdgeCorrelations correlations,
                              byte[] macKey, Duration enquiryTimeout, Duration paymentTimeout, Clock clock) {
        this(profile,transport,correlations,macKey,enquiryTimeout,paymentTimeout,clock,profile.railId());
    }
    Iso8583BankNetwork(BankProfile profile, Iso8583Transport transport, EdgeCorrelations correlations,
                       byte[] macKey, Duration enquiryTimeout, Duration paymentTimeout, Clock clock, String endpointIdentity) {
        this.profile = profile; this.transport = transport; this.correlations = correlations;
        if (macKey.length < 32 || enquiryTimeout.toMillis() < 1 || enquiryTimeout.toSeconds() > 10
                || paymentTimeout.toMillis() < 1 || paymentTimeout.toSeconds() > 45) throw new IllegalArgumentException("Invalid edge security or timeout");
        this.macKey = new SecretKeySpec(macKey.clone(),"HmacSHA256");
        this.routeBinding = mac("profile",endpointIdentity,profile.contractIdentity());
        this.enquiryTimeout = enquiryTimeout; this.paymentTimeout = paymentTimeout; this.clock = clock;
    }
    // Operations' console pause (BankLinkSettings): no new credit or enquiry leaves; status queries continue.
    private volatile java.util.function.BooleanSupplier paused = () -> false;
    void setPaused(java.util.function.BooleanSupplier paused) { this.paused = java.util.Objects.requireNonNull(paused); }
    @Override public String bankContract() { return "ISO_8583:"+routeBinding; }
    @Override public Acmt024 enquire(Acmt023 q) {
        if (paused.getAsBoolean()) return unavailable(q);
        try {
            String bank = institution(q.institution());
            var t = correlations.next();
            var req = business(profile.enquiry(),t.stan(),t.rrn(),0,bank,q.account(),null,null);
            var reply = exchange(req,profile.enquiry(),enquiryTimeout);
            if (!bank.equals(reply.get(33)) || !q.account().equals(reply.get(103))) return unavailable(q);
            if (profile.enquiry().rejected().contains(reply.get(39))) return new Acmt024(q.messageId(),Verification.NOT_FOUND,null);
            if (!profile.enquiry().approved().contains(reply.get(39))) return unavailable(q);
            String name = parseTlv(reply.get(48)).get(profile.nameTag());
            if (name == null || name.isBlank() || name.length() > 160) return unavailable(q);
            return new Acmt024(q.messageId(),Verification.VERIFIED,name.strip());
        } catch (IOException | RuntimeException e) { return unavailable(q); }
    }
    private Acmt024 unavailable(Acmt023 q) { return new Acmt024(q.messageId(),Verification.UNAVAILABLE,null); }
    @Override public Pacs002 credit(Pacs008 p) {
        // The reservation and Core rail record must already be durable before leaving the system.
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            return unknown(p.endToEndId());
        // A reference the correlation table cannot hold can never have been sent: reject before transmission.
        if (p.endToEndId() == null || p.endToEndId().isBlank() || p.endToEndId().length() > 128) return notTransmitted(p);
        // Paused by operations: send and record nothing, so Core keeps the payout queued and resends it on resume.
        if (paused.getAsBoolean()) return correlations.exists(p.endToEndId()) ? unknown(p.endToEndId()) : notSent(p.endToEndId());
        boolean slot = false;
        try {
            // The correlation table only holds positive GHS credits, so these cannot be tombstoned. Reject
            // locally unless a credit was already recorded under this reference (then reconcile it instead).
            if (!profile.currency().equals(p.currency()) || p.amount() <= 0)
                return correlations.exists(p.endToEndId()) ? unknown(p.endToEndId()) : notTransmitted(p);
            // A short wait absorbs bursts. A link that stays full is not a rejection: nothing is recorded or
            // sent, and Core puts the payout back in its queue to resend with the same reference.
            slot = financialSlots.tryAcquire(CAPACITY_WAIT.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!slot) return correlations.exists(p.endToEndId()) ? unknown(p.endToEndId()) : notSent(p.endToEndId());
            var t = correlations.next();
            String bank = profile.institutions().entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase(p.institution())).map(Map.Entry::getValue).findFirst().orElse(null);
            var c = new EdgeCorrelations.Credit(p.endToEndId(),profile.railId(),t.rrn(),t.stan(),routeBinding,
                    mac("credit",p.endToEndId(),bank,p.account(),Long.toString(p.amount()),p.currency(),p.beneficiary(),p.remittance()),
                    mac("destination",bank,p.account()),p.amount(),p.currency(),TransactionStatus.UNKNOWN,false,false);
            Message req;
            try {
                if (bank == null) throw new IllegalArgumentException("Destination unsupported");
                req = business(profile.credit(),t.stan(),t.rrn(),p.amount(),bank,p.account(),p.beneficiary(),p.remittance());
                profile.codec().encode(req);
            } catch (IllegalArgumentException e) {
                // Persist a no-send tombstone before returning a definitive rejection. A concurrent or
                // previous credit using this reference wins the unique claim; in that case stay UNKNOWN.
                var rejected = new EdgeCorrelations.Credit(c.reference(),c.route(),c.rrn(),c.stan(),
                        c.routeMac(),c.requestMac(),c.destinationMac(),c.amount(),c.currency(),TransactionStatus.RJCT,false,true);
                return correlations.claim(rejected) ? report(rejected,TransactionStatus.RJCT) : unknown(p.endToEndId());
            }
            if (!correlations.claim(c)) return unknown(p.endToEndId());
            return correlations.locked(p.endToEndId(), found -> {
                var row = found.orElseThrow();
                if (!row.equals(c) || row.queryStarted()) return unknown(p.endToEndId());
                try { return interpret(row,exchange(req,profile.credit(),paymentTimeout),profile.credit()); }
                catch (IOException | RuntimeException e) { return unknown(p.endToEndId()); }
            });
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return unknown(p.endToEndId());
        } catch (RuntimeException e) { return unknown(p.endToEndId()); }
        finally { if (slot) financialSlots.release(); }
    }
    private static final Duration CAPACITY_WAIT = Duration.ofSeconds(2);
    private static Pacs002 notTransmitted(Pacs008 p) {
        return new Pacs002(p.endToEndId(),TransactionStatus.RJCT,null,p.amount(),p.currency());
    }
    private static Pacs002 notSent(String ref) { return new Pacs002(ref,TransactionStatus.NOT_SENT,null,null,null); }
    @Override public Pacs002 status(Pacs028 q) {
        if (!financialSlots.tryAcquire()) return unknown(q.originalEndToEndId());
        try {
            return correlations.locked(q.originalEndToEndId(), found -> {
                var row = found.orElse(null);
                if (row == null || !profile.railId().equals(row.route()) || !routeBinding.equals(row.routeMac())) return unknown(q.originalEndToEndId());
                if (row.status() == TransactionStatus.ACSC || row.status() == TransactionStatus.RJCT) return report(row,row.status());
                if (!correlations.beginQuery(row)) return unknown(row.reference());
                try {
                    var trace = correlations.next();
                    var req = business(profile.status(),trace.stan(),row.rrn(),row.amount(),null,null,null,null);
                    return interpret(row,exchange(req,profile.status(),enquiryTimeout),profile.status());
                } catch (IOException | RuntimeException e) { return unknown(row.reference()); }
            });
        } catch (RuntimeException e) { return unknown(q.originalEndToEndId()); }
        finally { financialSlots.release(); }
    }
    private Pacs002 interpret(EdgeCorrelations.Credit row, Message reply, BankProfile.Operation operation) {
        // A matching STAN/RRN alone is insufficient to settle or release reserved funds.
        if (!decimal(row.amount(),12).equals(reply.get(4)) || !profile.numericCurrency().equals(reply.get(49))
                || reply.get(33) == null || reply.get(103) == null
                || !MessageDigest.isEqual(row.destinationMac().getBytes(StandardCharsets.US_ASCII),
                    mac("destination",reply.get(33),reply.get(103)).getBytes(StandardCharsets.US_ASCII))) return unknown(row.reference());
        TransactionStatus status = operation.approved().contains(reply.get(39)) ? TransactionStatus.ACSC
                : operation.rejected().contains(reply.get(39)) ? TransactionStatus.RJCT : TransactionStatus.PDNG;
        if (!correlations.record(row,status)) return unknown(row.reference());
        return report(row,status);
    }
    private Pacs002 report(EdgeCorrelations.Credit c, TransactionStatus status) {
        return new Pacs002(c.reference(),status,c.localRejected() ? null : c.rrn(),c.amount(),c.currency());
    }
    private Pacs002 unknown(String ref) { return new Pacs002(ref,TransactionStatus.UNKNOWN,null,null,null); }
    private Message exchange(Message req, BankProfile.Operation op, Duration timeout) throws IOException {
        var reply = transport.exchange(req,op,timeout);
        if (reply == null || !op.matches(req,reply)) throw new IOException("Bank reply correlation failed");
        return reply;
    }
    private Message business(BankProfile.Operation op, String stan, String rrn, long amount, String bank,
                             String account, String name, String narration) {
        var fields = new HashMap<>(op.constants());
        // One clock read so DE7 and DE12 can never straddle a second boundary.
        Instant now = clock.instant();
        fields.put(4,decimal(amount,12)); fields.put(7,DE7.format(now)); fields.put(12,DE12.format(now));
        fields.put(11,stan); fields.put(24,op.function()); fields.put(37,rrn); fields.put(49,profile.numericCurrency());
        if (bank != null) fields.put(33,bank);
        if (account != null) {
            if (!account.matches("[0-9]{1,34}")) throw new IllegalArgumentException("Invalid destination");
            fields.put(103,account);
        }
        var tags = new HashMap<>(profile.requestTags());
        if (name != null && !name.isBlank()) tags.put(profile.nameTag(),name);
        if (narration != null && !narration.isBlank()) tags.put(profile.narrationTag(),narration);
        if (!tags.isEmpty()) fields.put(48,tlv(tags));
        return new Message(op.requestMti(),fields);
    }
    private String institution(String network) {
        String code = profile.institutions().entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase(network)).map(Map.Entry::getValue).findFirst().orElse(null);
        if (code == null) throw new IllegalArgumentException("Unknown institution");
        return code;
    }
    private String mac(String... values) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(macKey);
            for (String value : values) {
                byte[] b = value == null ? null : value.getBytes(StandardCharsets.UTF_8);
                mac.update(ByteBuffer.allocate(4).putInt(b == null ? -1 : b.length).array());
                if (b != null) mac.update(b);
            }
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException("Correlation MAC unavailable",e); }
    }
}
