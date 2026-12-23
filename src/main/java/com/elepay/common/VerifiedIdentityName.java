package com.elepay.common;

import java.util.Optional;

/**
 * The full name a national identity registry returned for a person's sign-in account, once a live (not
 * simulated) identity check has tied that registry record to the account. Empty when the person has no such
 * check. The first verified identity is the account's; changing it is a support matter, not self-service.
 */
public interface VerifiedIdentityName {
    Optional<String> verifiedIdentityName(String subject);
}
