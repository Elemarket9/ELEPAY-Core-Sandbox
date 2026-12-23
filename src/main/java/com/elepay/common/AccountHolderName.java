package com.elepay.common;

import java.util.Optional;

/**
 * The full name a person gave when their sign-in account was created. It cannot be changed afterwards,
 * so it can be compared with the name a payment network has on record for an account they control.
 * Asked in bean order; the first answer is used.
 */
public interface AccountHolderName {
    /** Empty when the subject has no active account here (e.g. it signs in with another identity provider). */
    Optional<String> accountHolderName(String subject);
}
