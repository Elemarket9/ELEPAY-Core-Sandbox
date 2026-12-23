package com.elepay.security.pqc;

import java.io.PrintStream;

/**
 * Prints fresh post-quantum key pairs for operators, as base64 PKCS#8 (private) and X.509 (public):
 * {@code java -Dloader.main=com.elepay.security.pqc.PqcKeyGenerator -cp app.jar
 * org.springframework.boot.loader.launch.PropertiesLauncher}.
 *
 * <ul>
 *   <li>a hybrid ML-DSA-65 + Ed25519 signing identity (the integrity checkpoint keys), with its key id and the
 *       fingerprint to pin in {@code ELEPAY_INTEGRITY_TRUSTED_CHECKPOINT_KEYS};</li>
 *   <li>a hybrid X25519 + ML-KEM-768 recipient key pair for sealed envelopes;</li>
 *   <li>a post-quantum ML-DSA-65 native auth token signing key pair.</li>
 * </ul>
 * Private keys go into the secrets manager only; public keys and fingerprints may be published. Nothing is written
 * to disk.
 */
public final class PqcKeyGenerator {
    private PqcKeyGenerator() {}

    public static void main(String[] args) {
        print(System.out);
    }

    static void print(PrintStream out) {
        HybridSignature.KeyPair sig = HybridSignature.KeyPair.generate();
        out.println("# Hybrid signature identity (" + SignatureSuite.HYBRID_MLDSA65_ED25519.id() + ")");
        out.println("ELEPAY_INTEGRITY_ED25519_KEY=" + PqcKeys.base64(sig.ed25519()));
        out.println("ELEPAY_INTEGRITY_MLDSA65_KEY=" + PqcKeys.base64(sig.mldsa65()));
        out.println("# public, safe to publish");
        out.println("ED25519_PUBLIC=" + PqcKeys.base64(sig.publicKeys().ed25519()));
        out.println("MLDSA65_PUBLIC=" + PqcKeys.base64(sig.publicKeys().mldsa65()));
        out.println("SIGNATURE_KEY_ID=" + sig.keyId());
        out.println("SIGNATURE_KEY_FINGERPRINT=" + sig.publicKeys().fingerprint());
        out.println();
        HybridKem.KeyPair kem = HybridKem.KeyPair.generate();
        out.println("# Hybrid KEM recipient (" + KemSuite.HYBRID_X25519_MLKEM768.id() + ")");
        out.println("KEM_X25519_PRIVATE=" + PqcKeys.base64(kem.x25519()));
        out.println("KEM_MLKEM768_PRIVATE=" + PqcKeys.base64(kem.mlkem768()));
        out.println("# public, safe to publish");
        out.println("KEM_X25519_PUBLIC=" + PqcKeys.base64(kem.publicKeys().x25519()));
        out.println("KEM_MLKEM768_PUBLIC=" + PqcKeys.base64(kem.publicKeys().mlkem768()));
        out.println("KEM_KEY_ID=" + kem.keyId());
        out.println("KEM_KEY_FINGERPRINT=" + kem.publicKeys().fingerprint());
        out.println();
        java.security.KeyPair tokenKey = PqcKeys.generate(PqcKeys.Component.MLDSA65);
        out.println("# Post-quantum native auth token signing key (ML-DSA-65, FIPS 204)");
        out.println("ELEPAY_AUTH_TOKEN_ALGORITHM=ML-DSA-65");
        out.println("ELEPAY_AUTH_TOKEN_SIGNING_KEY=" + PqcKeys.base64(tokenKey.getPrivate()));
        out.println("# public, safe to publish");
        out.println("NATIVE_TOKEN_MLDSA65_PUBLIC=" + PqcKeys.base64(tokenKey.getPublic()));
        out.println("NATIVE_TOKEN_KEY_ID=" + PqcKeys.keyId(tokenKey.getPublic().getEncoded()));
        out.println("NATIVE_TOKEN_KEY_FINGERPRINT=" + PqcKeys.fingerprint(tokenKey.getPublic().getEncoded()));
    }
}
