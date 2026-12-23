package com.elepay.rails.iso8583;

import com.elepay.PostgresTestBase;
import com.elepay.rails.iso20022.BankMessages.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import java.io.IOException;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.assertj.core.api.Assertions.*;
import static com.elepay.rails.iso8583.Iso8583Codec.*;

class Iso8583BankNetworkIT extends PostgresTestBase {
    @Autowired JdbcClient db;
    @Autowired PlatformTransactionManager tx;
    private final BankProfile profile = BankFixture.profile(true,Framing.ASCII_4);
    private Iso8583BankNetwork network(Iso8583Transport wire) {
        return network(wire,90);
    }
    private Iso8583BankNetwork network(Iso8583Transport wire,int delay) {
        return new Iso8583BankNetwork(profile,wire,new EdgeCorrelations(db,tx,delay),new byte[32],
                Duration.ofSeconds(1),Duration.ofSeconds(1),Clock.systemUTC());
    }
    private Pacs008 payment() {
        return new Pacs008(UUID.randomUUID().toString(),"TESTBANK","1234567890",1050,"GHS","TEST USER","TEST");
    }
    @Test void timeoutThenStatusQueryNeverResendsAndUsesOriginalRrn() {
        var p=payment(); var rrn=new AtomicReference<String>(); var creditCount=new AtomicInteger(); var statusCount=new AtomicInteger();
        Iso8583Transport wire=(r,op,t)->{
            if(op==profile.credit()) {
                creditCount.incrementAndGet(); rrn.set(r.get(37)); throw new IOException("timeout");
            }
            statusCount.incrementAndGet();
            assertThat(r.get(37)).isEqualTo(rrn.get());
            var f=new HashMap<>(r.fields()); f.put(39,"000"); f.put(33,"123456"); f.put(103,p.account());
            return new Message(op.responseMti(),f);
        };
        assertThat(network(wire).credit(p).status()).isEqualTo(TransactionStatus.UNKNOWN);
        assertThat(network(wire).credit(p).status()).isEqualTo(TransactionStatus.UNKNOWN);
        assertThat(creditCount.get()).isEqualTo(1);
        assertThat(network(wire).status(new Pacs028(p.endToEndId())).status()).isEqualTo(TransactionStatus.UNKNOWN);
        assertThat(statusCount.get()).isZero();
        // Production has a quarantine window; the test uses a zero-delay repository to exercise recovery.
        var report=network(wire,0).status(new Pacs028(p.endToEndId()));
        assertThat(report.status()).isEqualTo(TransactionStatus.ACSC);
        assertThat(report.amount()).isEqualTo(1050L);
        assertThat(network(wire).status(new Pacs028(p.endToEndId())).status()).isEqualTo(TransactionStatus.ACSC);
        assertThat(statusCount.get()).isEqualTo(1);
    }
    @Test void mismatchedAmountAccountOrStatusCannotSettle() {
        for(int field:List.of(4,103,49,24,37)) {
            var p=payment();
            var result=network((r,op,t)->{
                var f=new HashMap<>(r.fields()); f.put(39,"000");
                f.put(field,switch(field){case 4->"000000001051";case 103->"1234567891";case 49->"840";case 24->"111";default->"000000000AAA";});
                return new Message(op.responseMti(),f);
            }).credit(p);
            assertThat(result.status()).isEqualTo(TransactionStatus.UNKNOWN);
        }
    }
    @Test void concurrentCreditClaimsOnlyOneSend() throws Exception {
        var p=payment(); var count=new AtomicInteger();
        var n=network((r,op,t)->{count.incrementAndGet();return BankFixture.response(r,op,"000");});
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var a=executor.submit(()->n.credit(p)); var b=executor.submit(()->n.credit(p));
            assertThat(List.of(a.get(10,TimeUnit.SECONDS).status(),b.get(10,TimeUnit.SECONDS).status()))
                    .containsExactlyInAnyOrder(TransactionStatus.ACSC,TransactionStatus.UNKNOWN);
            assertThat(count.get()).isEqualTo(1);
        }
    }
    @Test void nameLookupRejectsWrongBeneficiaryAndMalformedPrivateData() {
        for(String account:List.of("1234567890","1234567891")) {
            var n=network((r,op,t)->{
                var f=new HashMap<>(r.fields()); f.put(39,"000"); f.put(103,account); f.put(48,tlv(Map.of("P10","TEST USER")));
                return new Message(op.responseMti(),f);
            });
            assertThat(n.enquire(new Acmt023("test","TESTBANK","1234567890")).verification())
                .isEqualTo(account.endsWith("0")?Verification.VERIFIED:Verification.UNAVAILABLE);
        }
    }

    @Test void changedRouteContractCannotInterpretOriginalCreditAndTerminalCannotBeMutated() {
        var p=payment();
        var original=network((r,op,t)->BankFixture.response(r,op,"000"));
        assertThat(original.credit(p).status()).isEqualTo(TransactionStatus.ACSC);
        var changed=new Iso8583BankNetwork(profile,(r,op,t)->{throw new AssertionError("must not send");},
                new EdgeCorrelations(db,tx,0),new byte[32],Duration.ofSeconds(1),Duration.ofSeconds(1),
                Clock.systemUTC(),"different-bank-endpoint");
        assertThat(changed.status(new Pacs028(p.endToEndId())).status()).isEqualTo(TransactionStatus.UNKNOWN);
        assertThatThrownBy(()->db.sql("UPDATE iso8583_edge_credit SET status='RJCT' WHERE canonical_ref=:ref")
                .param("ref",p.endToEndId()).update()).isInstanceOf(org.springframework.dao.DataAccessException.class);
    }
    @Test void timeoutCodeIsNotARejection() {
        var p=payment();
        var n=network((r,op,t)->BankFixture.response(r,op,"911"));
        assertThat(n.credit(p).status()).isEqualTo(TransactionStatus.PDNG);
        assertThat(network((r,op,t)->BankFixture.response(r,op,"119")).credit(payment()).status())
                .isEqualTo(TransactionStatus.RJCT);
    }

    @Test void preflightRejectionIsDurableAndCannotBeReplayedAsACredit() {
        var p=payment();
        var invalid=new Pacs008(p.endToEndId(),p.institution(),p.account(),p.amount(),p.currency(),"Non-ASCII \u00e9",p.remittance());
        var n=network((request,op,t)->{throw new AssertionError("must not send");});
        var rejected=n.credit(invalid);
        assertThat(rejected.status()).isEqualTo(TransactionStatus.RJCT);
        assertThat(rejected.networkReference()).isNull();
        assertThat(n.status(new Pacs028(p.endToEndId())).status()).isEqualTo(TransactionStatus.RJCT);
        assertThat(n.credit(p).status()).isEqualTo(TransactionStatus.UNKNOWN);
    }

    private long rows(String ref) {
        return db.sql("SELECT count(*) FROM iso8583_edge_credit WHERE canonical_ref=:ref").param("ref",ref).query(Long.class).single();
    }
    @Test void busyLinkSendsAndRecordsNothingThenResendSettlesOnce() throws Exception {
        var release=new CountDownLatch(1); var busy=new CountDownLatch(2);
        var sends=new ConcurrentHashMap<String,AtomicInteger>();
        var n=network((r,op,t)->{
            if(op==profile.credit()) {
                String account=r.get(103);
                sends.computeIfAbsent(r.get(37),k->new AtomicInteger()).incrementAndGet();
                if("1111111111".equals(account)) { busy.countDown(); try { release.await(10,TimeUnit.SECONDS); } catch(InterruptedException e) { throw new IOException(e); } }
            }
            return BankFixture.response(r,op,"000");
        });
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            // Two slow credits occupy both financial slots.
            var a=executor.submit(()->n.credit(new Pacs008(UUID.randomUUID().toString(),"TESTBANK","1111111111",100,"GHS","A","T")));
            var b=executor.submit(()->n.credit(new Pacs008(UUID.randomUUID().toString(),"TESTBANK","1111111111",100,"GHS","B","T")));
            assertThat(busy.await(5,TimeUnit.SECONDS)).isTrue();
            var third=payment();
            var deferred=n.credit(third);
            assertThat(deferred.status()).isEqualTo(TransactionStatus.NOT_SENT);
            assertThat(rows(third.endToEndId())).as("nothing recorded, so a resend is not blocked").isZero();
            release.countDown();
            a.get(10,TimeUnit.SECONDS); b.get(10,TimeUnit.SECONDS);
            // Core resends the same reference once the link frees up.
            assertThat(n.credit(third).status()).isEqualTo(TransactionStatus.ACSC);
            assertThat(rows(third.endToEndId())).isOne();
            assertThat(n.credit(third).status()).as("never sent twice").isEqualTo(TransactionStatus.UNKNOWN);
            assertThat(sends.values().stream().mapToInt(AtomicInteger::get).sum()).isEqualTo(3);
        }
    }
    @Test void impossibleCreditsAreRejectedBeforeTransmissionNotLeftUnknown() {
        var n=network((r,op,t)->{throw new AssertionError("must not send");});
        var p=payment();
        for(var bad:List.of(
                new Pacs008(p.endToEndId(),"TESTBANK",p.account(),p.amount(),"USD","X","T"),
                new Pacs008(p.endToEndId(),"TESTBANK",p.account(),0,"GHS","X","T"),
                new Pacs008("R".repeat(129),"TESTBANK",p.account(),p.amount(),"GHS","X","T"))) {
            var r=n.credit(bad);
            assertThat(r.status()).isEqualTo(TransactionStatus.RJCT);
            assertThat(r.networkReference()).isNull();
        }
        assertThat(rows(p.endToEndId())).isZero();
        // Once a credit exists under the reference, a conflicting request reconciles instead of rejecting.
        var sent=network((r,op,t)->BankFixture.response(r,op,"000"));
        assertThat(sent.credit(p).status()).isEqualTo(TransactionStatus.ACSC);
        assertThat(n.credit(new Pacs008(p.endToEndId(),"TESTBANK",p.account(),p.amount(),"USD","X","T")).status())
                .isEqualTo(TransactionStatus.UNKNOWN);
    }
    @Test void railMapsNotSentToCoreResend() {
        var network=new Network() {
            public Acmt024 enquire(Acmt023 q){throw new AssertionError();}
            public Pacs002 credit(Pacs008 p){return new Pacs002(p.endToEndId(),TransactionStatus.NOT_SENT,null,null,null);}
            public Pacs002 status(Pacs028 q){throw new AssertionError();}
        };
        var result=new Iso8583PaymentRail(profile,network).payout(new com.elepay.rails.PaymentRail.Payout(
                "PO-TEST",100,"GHS","bank","TESTBANK","1234567890","A","T"));
        assertThat(result.status()).isEqualTo(com.elepay.rails.PaymentRail.Status.NOT_FOUND);
    }

    @Test void pausedLinkSendsNoNewCreditOrEnquiryButKeepsReconciling() {
        var paused=new AtomicBoolean(false); var sends=new AtomicInteger();
        Iso8583Transport wire=(r,op,t)->{
            sends.incrementAndGet();
            var f=new HashMap<>(r.fields()); f.put(39,"000"); f.put(33,"123456"); f.put(103,"1234567890");
            if(op==profile.enquiry()) f.put(48,tlv(Map.of("P10","TEST USER")));
            return new Message(op.responseMti(),f);
        };
        var n=network(wire,0); n.setPaused(paused::get);
        // A credit already on the wire before the pause...
        var earlier=payment();
        Iso8583Transport timeout=(r,op,t)->{throw new IOException("timeout");};
        var first=network(timeout,0); first.setPaused(paused::get);
        assertThat(first.credit(earlier).status()).isEqualTo(TransactionStatus.UNKNOWN);

        paused.set(true);
        var fresh=payment();
        assertThat(n.credit(fresh).status()).isEqualTo(TransactionStatus.NOT_SENT);
        assertThat(rows(fresh.endToEndId())).as("nothing recorded, so it resends on resume").isZero();
        assertThat(n.credit(earlier).status()).as("already recorded: reconcile, never NOT_SENT").isEqualTo(TransactionStatus.UNKNOWN);
        assertThat(n.enquire(new Acmt023("q","TESTBANK","1234567890")).verification()).isEqualTo(Verification.UNAVAILABLE);
        assertThat(sends.get()).isZero();
        // ...still reconciles while paused.
        assertThat(n.status(new Pacs028(earlier.endToEndId())).status()).isEqualTo(TransactionStatus.ACSC);
        assertThat(sends.get()).isOne();

        paused.set(false);
        assertThat(n.credit(fresh).status()).isEqualTo(TransactionStatus.ACSC);
        assertThat(n.enquire(new Acmt023("q","TESTBANK","1234567890")).verification()).isEqualTo(Verification.VERIFIED);
    }

    @Test void linkIsInstalledByItsProfileNotByAnEnvironmentFlag() {
        var runner=new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withUserConfiguration(Iso8583Configuration.class);
        runner.withPropertyValues("elepay.iso8583.enabled=true")
                .run(c->assertThat(c).hasNotFailed().doesNotHaveBean(Iso8583PaymentRail.class));
        // With a profile deployed the link is installed (and here fails fast on the missing reviewed files and secrets).
        runner.withPropertyValues("elepay.iso8583.primary.profile=/nonexistent/profile.json")
                .run(c->assertThat(c).hasFailed());
    }

    @Test void openCoreTransactionDoesNotReachWire() {
        var p=payment();
        var n=network((r,op,t)->{throw new AssertionError("must not send");});
        var template=new org.springframework.transaction.support.TransactionTemplate(tx);
        TransactionStatus outcome=template.execute(s->n.credit(p).status());
        assertThat(outcome).isEqualTo(TransactionStatus.UNKNOWN);
        assertThat(db.sql("SELECT count(*) FROM iso8583_edge_credit WHERE canonical_ref=:ref")
                .param("ref",p.endToEndId()).query(Long.class).single()).isZero();
    }
}
