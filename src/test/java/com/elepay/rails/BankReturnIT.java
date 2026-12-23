package com.elepay.rails;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.elepay.PostgresTestBase;
import com.elepay.ledger.Ledger;
import com.elepay.rails.iso20022.BankMessages.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

class BankReturnIT extends PostgresTestBase {
    @Autowired JdbcClient db;
    @Autowired Ledger ledger;
    @Autowired ObjectMapper json;
    @Autowired PlatformTransactionManager tm;
    @Autowired ApplicationEventPublisher events;
    private static final String RAIL="test-native-bank", CONTRACT="ISO_20022:"+"a".repeat(64);
    private String ref;
    private UUID railId,payout,owner;
    private String available;
    private BankReturnService service;
    private PaymentRail rail;

    @BeforeEach void seed() {
        owner=UUID.randomUUID();railId=UUID.randomUUID();payout=UUID.randomUUID();ref=UUID.randomUUID().toString().replace("-","");
        available=ledger.open("customer",owner,"available",Ledger.GHS);
        var posting=ledger.post(Ledger.Posting.of("fixture-bank-return",ref,"payout_completion",List.of(
                Ledger.Leg.debit(Ledger.clearing("sandbox"),1000),Ledger.Leg.credit(available,1000))));
        db.sql("""
                INSERT INTO rail_transaction(id,rail,direction,reference,purpose,purpose_id,amount,channel,request,status,rail_reference,bank_contract)
                VALUES(:id,:rail,'payout',:ref,'payout',:purpose,1000,'bank','{"channel":"bank","network":"test-bank"}'::jsonb,'succeeded',:ref,:contract)
                """).param("id",railId).param("rail",RAIL).param("ref",ref).param("purpose",payout).param("contract",CONTRACT).update();
        db.sql("""
                INSERT INTO payout(id,reference,owner_type,owner_id,destination,amount,rail,status,reservation_tx,rail_tx,requested_by)
                VALUES(:id,:ref,'customer',:owner,'{}'::jsonb,1000,:rail,'succeeded',:tx,:rt,'test')
                """).param("id",payout).param("ref",ref).param("owner",owner).param("rail",RAIL)
                .param("tx",posting.transactionId()).param("rt",railId).update();
        RailRegistry registry=mock(RailRegistry.class);rail=mock(PaymentRail.class);
        when(registry.get(RAIL)).thenReturn(rail);when(rail.bankContract()).thenReturn(CONTRACT);
        @SuppressWarnings("unchecked") ObjectProvider<CustodianBankBackstopService> noBackstop=mock(ObjectProvider.class);
        service=new BankReturnService(db,registry,json,events,noBackstop,tm);
    }
    private void proof(String id,long amount,String hash) {
        // Return IDs and raw hashes are permanently unique per rail; derive them from this run's reference
        // so the test also passes against a reused database (ELEPAY_TEST_DB_URL), not only a fresh container.
        String returnId=id+ref.substring(0,30), rawHash=sha256(ref+hash);
        when(rail.verifySettledBankReturn(id)).thenReturn(new Pacs004(returnId,ref,ref,"test-bank",null,amount,"GHS","DUPL",rawHash));
    }
    private static String sha256(String s) {
        try { return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    @Test void partialReturnDuplicateConcurrentOverReturnAndFullReturn()throws Exception {
        proof("a",400,"a");proof("b",400,"b");proof("c",600,"c");
        assertThat(service.acceptSignedReturn(RAIL,"a")).isTrue();
        assertThat(service.acceptSignedReturn(RAIL,"a")).isFalse();
        assertThat(ledger.balance(available)).isEqualTo(1400);
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()){
            var one=pool.submit(()->service.acceptSignedReturn(RAIL,"b"));
            var two=pool.submit(()->service.acceptSignedReturn(RAIL,"c"));
            int successes=0;
            for(var f:List.of(one,two))try{if(f.get(10,TimeUnit.SECONDS))successes++;}catch(ExecutionException expected){assertThat(expected.getCause()).isInstanceOf(com.elepay.common.ApiException.class);}
            assertThat(successes).isEqualTo(1);
        }
        long returned=db.sql("SELECT bank_returned_amount FROM rail_transaction WHERE id=:id").param("id",railId).query(Long.class).single();
        assertThat(ledger.balance(available)).isEqualTo(1000+returned);
        if(returned<1000){proof("d",1000-returned,"d");assertThat(service.acceptSignedReturn(RAIL,"d")).isTrue();}
        assertThat(ledger.balance(available)).isEqualTo(2000);
        assertThat(db.sql("SELECT status FROM payout WHERE id=:id").param("id",payout).query(String.class).single()).isEqualTo("returned");
        assertThatThrownBy(()->db.sql("UPDATE rail_transaction SET rail='other-rail' WHERE id=:id").param("id",railId).update())
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(()->db.sql("UPDATE rail_transaction SET bank_returned_amount=0 WHERE id=:id").param("id",railId).update())
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
    }
    @Test void recallApprovalCannotCreditAndMakerCannotApproveOwnCase() {
        String id=service.requestRecall(ref,"DUPL",null,"maker");
        assertThatThrownBy(()->service.dispatchRecall(ref,id,"maker")).isInstanceOf(com.elepay.common.ApiException.class);
        when(rail.requestBankRecall(any())).thenReturn(new Camt029(id,ref,ref,"test-bank",RecallResolution.ACCEPTED,"e".repeat(64)));
        assertThat(service.dispatchRecall(ref,id,"checker")).isEqualTo("ACCEPTED");
        assertThat(ledger.balance(available)).isEqualTo(1000);
        assertThatThrownBy(()->service.dispatchRecall(ref,id,"checker")).isInstanceOf(com.elepay.common.ApiException.class);
    }
}
