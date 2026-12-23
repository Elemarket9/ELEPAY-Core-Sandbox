package com.elepay.rails.iso20022;

/** Canonical account-enquiry and credit-transfer semantics, independent of the bank wire protocol.
 * Amounts are integer minor units; these records are not ISO XSD documents. */
public final class BankMessages {
    private BankMessages() {}
    public record Acmt023(String messageId, String institution, String account) {}
    public record Acmt024(String messageId, Verification verification, String registeredName) {}
    public enum Verification { VERIFIED, NOT_FOUND, UNAVAILABLE }
    public record Pacs008(String endToEndId, String institution, String account, long amount,
                          String currency, String beneficiary, String remittance) {}
    public record Pacs028(String originalEndToEndId) {}
    /** ACSC/RJCT/PDNG are ISO pacs.002 codes. UNKNOWN needs reconciliation. NOT_SENT is not an ISO code:
     * nothing was transmitted or recorded under the reference (e.g. the bank link was at capacity),
     * so Core may safely resend the same reference later. It is never stored in a correlation row. */
    public enum TransactionStatus { ACSC, RJCT, PDNG, UNKNOWN, NOT_SENT }
    public record Pacs002(String originalEndToEndId, TransactionStatus status,
                          String networkReference, Long amount, String currency) {}

    /** A settled return credit, not a recall approval or technical reversal acknowledgment. */
    public record Pacs004(String returnId, String originalEndToEndId, String originalTxId,
                          String institution,String linkedCaseId,long amount,String currency,String reason,String rawHash) {}
    public record Camt056(String caseId,String originalEndToEndId,String originalTxId,String institution,
                          long amount,String currency,String reason,String narrative) {}
    public enum RecallResolution { ACCEPTED, REJECTED, PENDING }
    public record Camt029(String caseId,String originalEndToEndId,String originalTxId,String institution,
                          RecallResolution resolution,String rawHash) {}
    public interface Network {
        default String bankContract() { return null; }
        default Pacs004 verifySettledReturn(String signedMessage) { throw new UnsupportedOperationException("No certified return contract"); }
        default Camt029 recall(Camt056 request) { throw new UnsupportedOperationException("No certified recall contract"); }
        Acmt024 enquire(Acmt023 request);
        Pacs002 credit(Pacs008 request);
        Pacs002 status(Pacs028 request);
    }
}
