package com.elepay.rails;

/**
 * Beneficiary name verification offered by a connected network (mobile-money
 * operator account lookup, bank account name enquiry). Implementations must
 * return the name supplied by the account system itself, never a guess.
 */
public interface NameVerification {

    enum Outcome { VERIFIED, NOT_FOUND, UNAVAILABLE }

    record Result(Outcome outcome, String name, String source) {
        public static Result unavailable(String source) {
            return new Result(Outcome.UNAVAILABLE, null, source);
        }
    }

    /** Rail served: {@code momo} or {@code bank}. */
    String rail();

    /**
     * Exact network/bank codes served by this adapter (from deployment configuration).
     * An empty set means rail-wide routing through a single provider-neutral bridge.
     * Direct network adapters must claim only the networks they actually serve.
     */
    default java.util.Set<String> networks() { return java.util.Set.of(); }

    /**
     * @param network mobile money network or bank code
     * @param account normalized MSISDN or bank account number
     */
    Result verify(String network, String account);
}
