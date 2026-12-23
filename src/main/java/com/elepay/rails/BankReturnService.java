package com.elepay.rails;

import com.elepay.common.ApiException;
import com.elepay.rails.iso20022.BankMessages.*;
import java.time.LocalDate;
import java.util.*;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/** Only a rail's authenticated settled-credit parser may create a return receipt; no generic callback can do so.
 * Returns on other purposes and outbound money-moving returns need their own ledger authorization workflows. */
@Service
public class BankReturnService {
    private static final Set<String> RETURN_REASONS=Set.of("AC01","AC04","AC06","AM04","DUPL","FRAD","TECH","CUST","FOCR");
    private static final Set<String> RECALL_REASONS=Set.of("DUPL","FRAD","TECH","CUST","AM09","FOCR");
    private final JdbcClient db;
    private final RailRegistry registry;
    private final ObjectMapper json;
    private final ApplicationEventPublisher events;
    private final CustodianBankBackstopService backstop;
    private final TransactionTemplate tx;
    private volatile String defaultCurrency = "GHS";
    BankReturnService(JdbcClient db,RailRegistry registry,ObjectMapper json,ApplicationEventPublisher events,
                      org.springframework.beans.factory.ObjectProvider<CustodianBankBackstopService> backstop,
                      PlatformTransactionManager manager) {
        this.db=db; this.registry=registry; this.json=json; this.events=events; this.backstop=backstop.getIfAvailable();
        this.tx=new TransactionTemplate(manager);
    }
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDefaultCurrency(@org.springframework.beans.factory.annotation.Value("${elepay.currency.default:GHS}") String currency) {
        if (currency != null && !currency.isBlank()) {
            this.defaultCurrency = currency.strip().toUpperCase(Locale.ROOT);
        }
    }
    private record Original(UUID id,UUID purposeId,String rail,String contract,String reference,String networkRef,
                            String network,String currency,String status,long amount,long returned,LocalDate date) {}
    private Original original(String ref) {
        return db.sql("""
            SELECT id,purpose_id,rail,bank_contract,reference,rail_reference,request,currency,status,amount,
                    bank_returned_amount,created_at::date AS date
            FROM rail_transaction WHERE reference=:ref AND direction='payout' AND purpose='payout' FOR UPDATE
            """).param("ref",ref).query((rs,i)->new Original(rs.getObject("id",UUID.class),rs.getObject("purpose_id",UUID.class),
                rs.getString("rail"),rs.getString("bank_contract"),rs.getString("reference"),rs.getString("rail_reference"),
                json.readValue(rs.getString("request"),RailTransactions.Request.class).network(),rs.getString("currency"),
                rs.getString("status"),rs.getLong("amount"),rs.getLong("bank_returned_amount"),rs.getObject("date",LocalDate.class)))
                .optional().orElseThrow(()->invalid("Original bank payout not found"));
    }
    public boolean acceptSignedReturn(String railId,String signedMessage) {
        PaymentRail rail=registry.get(railId);
        String contract=rail.bankContract();
        if (contract==null || !contract.startsWith("ISO_20022:")) throw invalid("No enabled signed settled return contract");
        Pacs004 r=rail.verifySettledBankReturn(signedMessage);
        if (r==null || !validId(r.returnId(),35) || !validId(r.originalEndToEndId(),128) ||
                !validId(r.originalTxId(),128) || !validId(r.institution(),32) || r.amount()<=0 || !defaultCurrency.equals(r.currency())
                || r.reason()==null || !RETURN_REASONS.contains(r.reason()) ||
                r.rawHash()==null || !r.rawHash().matches("[0-9a-f]{64}") ||
                (r.linkedCaseId()!=null && !validId(r.linkedCaseId(),35))) throw invalid("Invalid return evidence");
        return Boolean.TRUE.equals(tx.execute(s->{
            Original o=original(r.originalEndToEndId());
            if (!railId.equals(o.rail()) || !contract.equals(o.contract()) || !r.originalTxId().equals(o.networkRef())
                    || !r.institution().equalsIgnoreCase(o.network()) || !r.currency().equals(o.currency())) throw invalid("Return does not identify original payout");
            // A duplicate identical economic message may be re-signed; compare all immutable economic fields.
            var previous=db.sql("""
                SELECT rail_tx_id,original_reference,original_network_ref,amount,currency,reason,case_id,bank_contract
                FROM bank_return_receipt WHERE rail_id=:rail AND return_id=:id
                """).param("rail",railId).param("id",r.returnId()).query((rs,i)->new Object[]{
                    rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),rs.getLong(4),rs.getString(5),
                    rs.getString(6),rs.getString(7),rs.getString(8)}).optional();
            if (previous.isPresent()) {
                if (!Arrays.equals(previous.get(),new Object[]{o.id(),o.reference(),o.networkRef(),r.amount(),r.currency(),
                        r.reason(),r.linkedCaseId(),contract})) throw invalid("Return ID reused for different evidence");
                return false;
            }
            if (!"succeeded".equals(o.status()) || r.amount()>o.amount()-o.returned()) throw invalid("Return exceeds unsettled return ceiling");
            db.sql("""
                INSERT INTO bank_return_receipt(rail_id,return_id,rail_tx_id,original_reference,original_network_ref,
                  bank_contract,amount,currency,reason,raw_hash,case_id)
                VALUES(:rail,:id,:tx,:ref,:network,:contract,:amount,:currency,:reason,:hash,:case)
                """).param("rail",railId).param("id",r.returnId()).param("tx",o.id()).param("ref",o.reference())
                .param("network",o.networkRef()).param("contract",contract).param("amount",r.amount()).param("currency",r.currency())
                .param("reason",r.reason()).param("hash",r.rawHash()).param("case",r.linkedCaseId()).update();
            events.publishEvent(new RailEvents.BankReturned(o.id(),railId,o.purposeId(),r.returnId(),r.amount(),o.returned()+r.amount(),r.reason()));
            if (backstop!=null) backstop.onOutboundReturned(o.id(),r.amount(),r.currency(),o.date());
            return true;
        }));
    }
    /** Request a recall of a settled outbound payout. No ledger effect; caller must already be authorized. */
    String requestRecall(String originalRef,String reason,String narrative,String actor) {
        if (!validId(originalRef,128) || reason==null || !RECALL_REASONS.contains(reason) || actor==null || actor.isBlank()
                || actor.length()>128 || (narrative!=null && narrative.length()>140)) throw invalid("Invalid recall request");
        return tx.execute(s->{
            Original o=original(originalRef);
            if (!"succeeded".equals(o.status()) || o.contract()==null || o.networkRef()==null || o.returned()==o.amount())
                throw invalid("Recall requires settled bank payout");
            var rail=registry.get(o.rail());
            if (!o.contract().equals(rail.bankContract())) throw invalid("Original protocol contract unavailable");
            String id=UUID.randomUUID().toString().replace("-","");
            db.sql("""
                INSERT INTO bank_recall_case(case_id,rail_tx_id,bank_contract,reason,narrative,requested_by)
                VALUES(:id,:tx,:contract,:reason,:text,:actor)
                """).param("id",id).param("tx",o.id()).param("contract",o.contract()).param("reason",reason)
                .param("text",narrative).param("actor",actor).update();
            return id;
        });
    }
    private record RecallDispatch(String rail,String contract,Camt056 command) {}
    /** An independently authorized recall is committed before sending. Ambiguous sends remain SENT;
     * no blind retry, no balance change, and an affirmative camt.029 is not settlement evidence. */
    String dispatchRecall(String originalRef,String caseId,String checker) {
        if(!validId(caseId,35)||!validId(checker,128))throw invalid("Invalid recall approval");
        RecallDispatch work=tx.execute(s->{
            Original o=original(originalRef);
            if(!"succeeded".equals(o.status())||o.contract()==null||!o.contract().startsWith("ISO_20022:")
                    ||o.networkRef()==null||o.returned()==o.amount())throw invalid("Native recall requires settled payout");
            if(!o.contract().equals(registry.get(o.rail()).bankContract()))throw invalid("Pinned recall contract unavailable");
            var details=db.sql("""
                    UPDATE bank_recall_case SET status='SENT',dispatch_by=:checker,requested_amount=:amount
                    WHERE case_id=:id AND rail_tx_id=:tx AND bank_contract=:contract
                      AND status='REQUESTED' AND requested_by<>:checker RETURNING reason,narrative
                    """).param("checker",checker).param("amount",o.amount()-o.returned()).param("id",caseId)
                    .param("tx",o.id()).param("contract",o.contract())
                    .query((rs,i)->new String[]{rs.getString(1),rs.getString(2)}).optional()
                    .orElseThrow(()->invalid("Recall is not pending independent approval"));
            return new RecallDispatch(o.rail(),o.contract(),new Camt056(caseId,o.reference(),o.networkRef(),o.network(),
                    o.amount()-o.returned(),o.currency(),details[0],details[1]));
        });
        Camt029 resolution;
        try {
            var rail=registry.get(work.rail());
            if(!work.contract().equals(rail.bankContract()))return "SENT";
            resolution=rail.requestBankRecall(work.command());
        }catch(RuntimeException e){return "SENT";}
        var cmd=work.command();
        if(resolution==null||resolution.resolution()==null||resolution.resolution()==RecallResolution.PENDING||
                !cmd.caseId().equals(resolution.caseId())||!cmd.originalEndToEndId().equals(resolution.originalEndToEndId())||
                !cmd.originalTxId().equals(resolution.originalTxId())||!cmd.institution().equalsIgnoreCase(resolution.institution())||
                resolution.rawHash()==null||!resolution.rawHash().matches("[0-9a-f]{64}"))return "SENT";
        String result=resolution.resolution().name();
        tx.executeWithoutResult(s->db.sql("""
                UPDATE bank_recall_case SET status=:status,resolution_hash=:hash,resolved_at=now()
                WHERE case_id=:id AND status='SENT' AND bank_contract=:contract
                """).param("status",result).param("hash",resolution.rawHash()).param("id",caseId)
                .param("contract",work.contract()).update());
        return result;
    }
    /** Queue a review, not a wire reversal. The request must refer to the exact unfinalized ISO 8583 leg. */
    void requestTechnicalReversalReview(String originalRef) {
        tx.executeWithoutResult(s->{
            Original o=original(originalRef);
            if (o.contract()==null || !o.contract().startsWith("ISO_8583:") || !Set.of("unknown","pending").contains(o.status()))
                throw invalid("Technical reversal review requires an unfinalized legacy credit");
            int inserted=db.sql("""
                INSERT INTO bank_technical_reversal(rail_tx_id,bank_contract,original_reference,original_rrn,amount)
                SELECT :tx,:contract,:ref,rrn,amount FROM iso8583_edge_credit
                WHERE canonical_ref=:ref AND rail_id=:rail AND route_mac=substring(:contract from 10)
                  AND status IN ('UNKNOWN','PDNG') AND NOT local_rejected
                ON CONFLICT (rail_tx_id) DO NOTHING
                """).param("tx",o.id()).param("contract",o.contract()).param("ref",o.reference()).param("rail",o.rail()).update();
            if(inserted==0 && !db.sql("SELECT EXISTS(SELECT 1 FROM bank_technical_reversal WHERE rail_tx_id=:id)")
                    .param("id",o.id()).query(Boolean.class).single()) throw invalid("No correlated unfinalized credit");
        });
    }
    private static boolean validId(String s,int max) { return s!=null && !s.isBlank() && s.length()<=max && s.chars().noneMatch(Character::isISOControl); }
    private static ApiException invalid(String message) { return ApiException.conflict("bank_return_invalid",message); }
}
