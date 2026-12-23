package com.elepay.rails;

import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * An installed settlement-bank link as operations see it. Read-only: it names no secret, address or key.
 *
 * @param protocol    "iso8583" or "iso20022"
 * @param slot        "primary" or "secondary"
 * @param railId      the immutable rail ID that bank routes point at
 * @param institutions Core bank codes this link serves
 * @param contract    the approved protocol fingerprint routes must match
 * @param paused      whether operations have paused new sends on this link
 * @param connected   whether a session to the bank is open now, or null where the protocol has no session (HTTP)
 */
public record InstalledBankLink(String protocol, String slot, String railId, Set<String> institutions,
                                Supplier<String> contract, BooleanSupplier paused, Supplier<Boolean> connected) {
    public InstalledBankLink {
        institutions = Set.copyOf(institutions);
    }
}
