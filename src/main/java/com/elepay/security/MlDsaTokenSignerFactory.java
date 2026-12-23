package com.elepay.security;

import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Provider;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Security;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.jcajce.interfaces.MLDSAPrivateKey;
import org.bouncycastle.jcajce.spec.MLDSAParameterSpec;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Post-quantum FIPS 204 ML-DSA ({@code ML-DSA-44}, {@code ML-DSA-65}, {@code ML-DSA-87}) signers for
 * ELEPAY-native sign-in tokens.
 *
 * <p>Uses BouncyCastle ({@code bcprov-jdk18on}) so signatures and {@code kty=AKP} JWKs are byte-compatible with
 * {@link JwksService#verifyJwtSignature}. Each factory validates the exact NIST algorithm OID in PKCS#8 and X.509
 * encodings, refusing wrong parameter sets or non-ML-DSA keys.
 */
public final class MlDsaTokenSignerFactory implements TokenSignerFactory {

    public static final String ALG_ML_DSA_44 = "ML-DSA-44";
    public static final String ALG_ML_DSA_65 = "ML-DSA-65";
    public static final String ALG_ML_DSA_87 = "ML-DSA-87";

    private static final Provider BC = bouncyCastle();
    private static final SecureRandom RNG = new SecureRandom();

    private final String algorithm;
    private final ASN1ObjectIdentifier oid;
    private final MLDSAParameterSpec parameterSpec;

    public MlDsaTokenSignerFactory(String algorithm) {
        this.algorithm = Objects.requireNonNull(algorithm, "algorithm").trim();
        switch (this.algorithm) {
            case ALG_ML_DSA_44 -> {
                this.oid = NISTObjectIdentifiers.id_ml_dsa_44;
                this.parameterSpec = MLDSAParameterSpec.ml_dsa_44;
            }
            case ALG_ML_DSA_65 -> {
                this.oid = NISTObjectIdentifiers.id_ml_dsa_65;
                this.parameterSpec = MLDSAParameterSpec.ml_dsa_65;
            }
            case ALG_ML_DSA_87 -> {
                this.oid = NISTObjectIdentifiers.id_ml_dsa_87;
                this.parameterSpec = MLDSAParameterSpec.ml_dsa_87;
            }
            default -> throw new IllegalArgumentException(
                    "Unsupported ML-DSA algorithm: " + algorithm + " (expected ML-DSA-44, ML-DSA-65, or ML-DSA-87)");
        }
    }

    @Override
    public String algorithm() {
        return algorithm;
    }

    @Override
    public TokenSigner fromPkcs8(String keyId, byte[] pkcs8Der) {
        try {
            ASN1ObjectIdentifier actualOid = PrivateKeyInfo.getInstance(pkcs8Der).getPrivateKeyAlgorithm().getAlgorithm();
            if (!oid.equals(actualOid)) {
                throw new IllegalStateException(
                        algorithm + " requires a private key with OID " + oid.getId() + ", got " + actualOid.getId());
            }
            PrivateKey priv = KeyFactory.getInstance("ML-DSA", BC).generatePrivate(new PKCS8EncodedKeySpec(pkcs8Der));
            if (!(priv instanceof MLDSAPrivateKey mlPriv)) {
                throw new IllegalStateException(algorithm + " private key does not implement MLDSAPrivateKey");
            }
            PublicKey pub = mlPriv.getPublicKey();
            if (pub == null) {
                throw new IllegalStateException(algorithm + " private key does not contain its public key");
            }
            requirePublicOid(pub.getEncoded());
            return new MlDsaSigner(algorithm, keyId, mlPriv, pub);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(algorithm + " signing key is not a valid PKCS#8 ML-DSA private key", e);
        }
    }

    @Override
    public PublicKey publicKeyFromSpki(byte[] spkiDer) {
        try {
            requirePublicOid(spkiDer);
            return KeyFactory.getInstance("ML-DSA", BC).generatePublic(new X509EncodedKeySpec(spkiDer));
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(algorithm + " verification key is not a valid X.509 ML-DSA public key", e);
        }
    }

    @Override
    public TokenSigner generateEphemeral(String keyIdPrefix) {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("ML-DSA", BC);
            g.initialize(parameterSpec, RNG);
            KeyPair kp = g.generateKeyPair();
            String kid = keyIdPrefix + "-" + NativeTokenKeyRing.deriveKeyId(algorithm, kp.getPublic());
            return new MlDsaSigner(algorithm, kid, kp.getPrivate(), kp.getPublic());
        } catch (Exception e) {
            throw new IllegalStateException("Could not generate an " + algorithm + " key pair", e);
        }
    }

    private void requirePublicOid(byte[] spkiDer) {
        ASN1ObjectIdentifier actualOid = SubjectPublicKeyInfo.getInstance(spkiDer).getAlgorithm().getAlgorithm();
        if (!oid.equals(actualOid)) {
            throw new IllegalStateException(
                    algorithm + " requires a public key with OID " + oid.getId() + ", got " + actualOid.getId());
        }
    }

    private static Map<String, Object> akpJwk(PublicKey publicKey) {
        byte[] raw = SubjectPublicKeyInfo.getInstance(publicKey.getEncoded()).getPublicKeyData().getBytes();
        return Map.of("kty", "AKP", "pub", Base64.getUrlEncoder().withoutPadding().encodeToString(raw));
    }

    private static Provider bouncyCastle() {
        Provider existing = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME);
        if (existing != null) {
            return existing;
        }
        BouncyCastleProvider created = new BouncyCastleProvider();
        Security.addProvider(created);
        return created;
    }

    private record MlDsaSigner(String algorithm, String keyId, PrivateKey privateKey, PublicKey publicKey)
            implements TokenSigner {
        MlDsaSigner {
            Objects.requireNonNull(algorithm, "algorithm");
            Objects.requireNonNull(keyId, "keyId");
        }

        @Override
        public byte[] sign(byte[] signingInput) {
            try {
                Signature s = Signature.getInstance("ML-DSA", BC);
                s.initSign(privateKey, RNG);
                s.update(signingInput);
                return s.sign();
            } catch (Exception e) {
                throw new IllegalStateException(algorithm + " signing failed", e);
            }
        }

        @Override
        public Map<String, Object> publicJwk() {
            return akpJwk(publicKey);
        }

        @Override
        public String toString() {
            return "MlDsaSigner[alg=" + algorithm + ", kid=" + keyId + ", redacted]";
        }
    }

    /** Registers all three FIPS 204 ML-DSA factories for {@link NativeTokenKeyRing}. */
    @Configuration
    static class MlDsaTokenSignerConfig {
        @Bean
        TokenSignerFactory mlDsa44TokenSignerFactory() {
            return new MlDsaTokenSignerFactory(ALG_ML_DSA_44);
        }

        @Bean
        TokenSignerFactory mlDsa65TokenSignerFactory() {
            return new MlDsaTokenSignerFactory(ALG_ML_DSA_65);
        }

        @Bean
        TokenSignerFactory mlDsa87TokenSignerFactory() {
            return new MlDsaTokenSignerFactory(ALG_ML_DSA_87);
        }
    }
}
