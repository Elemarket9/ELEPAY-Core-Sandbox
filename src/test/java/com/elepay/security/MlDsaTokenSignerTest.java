package com.elepay.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nimbusds.jwt.JWTClaimsSet;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MlDsaTokenSignerTest {

    private static final List<TokenSignerFactory> FACTORIES = List.of(
            new Es256TokenSignerFactory(),
            new MlDsaTokenSignerFactory("ML-DSA-44"),
            new MlDsaTokenSignerFactory("ML-DSA-65"),
            new MlDsaTokenSignerFactory("ML-DSA-87"));

    private static JWTClaimsSet sampleClaims(String sub) {
        return new JWTClaimsSet.Builder()
                .issuer("elepay-native")
                .audience("elepay-api")
                .subject(sub)
                .jwtID("jti-" + sub)
                .issueTime(new Date())
                .expirationTime(Date.from(Instant.now().plusSeconds(300)))
                .build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ML-DSA-44", "ML-DSA-65", "ML-DSA-87"})
    void mintsVerifiesAndPublishesAkpJwks(String alg) {
        var factory = new MlDsaTokenSignerFactory(alg);
        var ephemeral = factory.generateEphemeral("pq");
        String pkcs8 = Base64.getEncoder().encodeToString(ephemeral.publicKey().getEncoded());
        assertThat(pkcs8).isNotBlank();

        var settings = new NativeTokenKeyRing.Settings(alg, "", "", "", "", "", "", "", "off");
        var ring = new NativeTokenKeyRing(settings, false, FACTORIES);
        String token = ring.mint(sampleClaims("user-" + alg));

        assertThat(ring.currentSigner().algorithm()).isEqualTo(alg);
        assertThat(ring.verifySignature(token, "elepay-native", "elepay-api")).isTrue();
        assertThat(ring.verifySignature(token, "wrong-issuer", "elepay-api")).isFalse();
        assertThat(ring.verifySignature(token, "elepay-native", "wrong-aud")).isFalse();

        @SuppressWarnings("unchecked")
        var keys = (List<Map<String, Object>>) ring.publicJwks().get("keys");
        assertThat(keys).hasSize(1);
        assertThat(keys.get(0)).containsEntry("kty", "AKP").containsEntry("alg", alg).containsKey("pub");
    }

    @Test
    void rejectsWrongParameterSetOid() {
        var key44 = new MlDsaTokenSignerFactory("ML-DSA-44").generateEphemeral("k44");
        var factory65 = new MlDsaTokenSignerFactory("ML-DSA-65");
        assertThatThrownBy(() -> factory65.publicKeyFromSpki(key44.publicKey().getEncoded()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ML-DSA-65");

        var ecKey = new Es256TokenSignerFactory().generateEphemeral("ec");
        assertThatThrownBy(() -> factory65.publicKeyFromSpki(ecKey.publicKey().getEncoded()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("OID");
    }

    @Test
    void supportsZeroDowntimeRolloverFromEs256ToMlDsa65AndMlDsa87() {
        var es256Factory = new Es256TokenSignerFactory();
        var oldEs = new NativeTokenKeyRing(
                new NativeTokenKeyRing.Settings("ES256", "", "", "", "", "", "", "", "off"),
                false, List.of(es256Factory));
        String esToken = oldEs.mint(sampleClaims("legacy-es"));
        String esPubB64 = Base64.getEncoder().encodeToString(oldEs.currentSigner().publicKey().getEncoded());

        // Roll ES256 -> ML-DSA-65
        var pq65 = new NativeTokenKeyRing(
                new NativeTokenKeyRing.Settings(
                        "ML-DSA-65", "", "", "",
                        "ES256", esPubB64, "", oldEs.currentSigner().keyId(), "off"),
                false, FACTORIES);
        String pq65Token = pq65.mint(sampleClaims("pq65"));

        assertThat(pq65.verifySignature(esToken, "elepay-native", "elepay-api")).isTrue();
        assertThat(pq65.verifySignature(pq65Token, "elepay-native", "elepay-api")).isTrue();
        assertThat(pq65.algorithmFor(oldEs.currentSigner().keyId())).contains("ES256");
        assertThat(pq65.algorithmFor(pq65.currentSigner().keyId())).contains("ML-DSA-65");

        // Roll ML-DSA-65 -> ML-DSA-87
        String pq65PubB64 = Base64.getEncoder().encodeToString(pq65.currentSigner().publicKey().getEncoded());
        var pq87 = new NativeTokenKeyRing(
                new NativeTokenKeyRing.Settings(
                        "ML-DSA-87", "", "", "",
                        "ML-DSA-65", pq65PubB64, "", pq65.currentSigner().keyId(), "off"),
                false, FACTORIES);
        String pq87Token = pq87.mint(sampleClaims("pq87"));

        assertThat(pq87.verifySignature(pq65Token, "elepay-native", "elepay-api")).isTrue();
        assertThat(pq87.verifySignature(pq87Token, "elepay-native", "elepay-api")).isTrue();
    }
}
