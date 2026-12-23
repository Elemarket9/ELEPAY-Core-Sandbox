package com.elepay.rails.iso8583;

import com.elepay.common.OutboundUrlGuard;
import com.elepay.security.JdkTransportSecurityContextFactory;
import com.elepay.security.TransportSecurityContextFactory;
import java.io.IOException;
import java.net.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import javax.net.ssl.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import com.elepay.common.PlatformSettings;
import com.elepay.rails.BankLinkSettings;
import com.elepay.rails.InstalledBankLink;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.StringUtils;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

/**
 * Two independently configured settlement links. A link is installed when its reviewed bank profile and secrets
 * are deployed; approving a bank route is the go-live decision and pausing is an operations console control
 * (BankLinkSettings). There is no environment on/off flag.
 */
@Configuration(proxyBeanMethods=false)
@Conditional(Iso8583Configuration.PrimaryInstalled.class)
class Iso8583Configuration {
    static final class PrimaryInstalled implements Condition {
        @Override public boolean matches(ConditionContext c, AnnotatedTypeMetadata m) {
            return StringUtils.hasText(c.getEnvironment().getProperty("elepay.iso8583.primary.profile"));
        }
    }
    static final class SecondaryInstalled implements Condition {
        @Override public boolean matches(ConditionContext c, AnnotatedTypeMetadata m) {
            return StringUtils.hasText(c.getEnvironment().getProperty("elepay.iso8583.secondary.profile"));
        }
    }
    @Bean EdgeCorrelations edgeCorrelations(JdbcClient db, PlatformTransactionManager tx) {
        return new EdgeCorrelations(db,tx);
    }
    record Link(BankProfile profile, PersistentIso8583Transport transport, Iso8583PaymentRail adapter,
                InstalledBankLink view) implements AutoCloseable {
        @Override public void close() { transport.close(); }
    }
    @Bean(destroyMethod="close")
    Link primaryIso8583Link(Environment env,ObjectMapper json,OutboundUrlGuard guard,EdgeCorrelations db,
                            ObjectProvider<TransportSecurityContextFactory> factories,
                            ObjectProvider<PlatformSettings> settings) throws IOException {
        return link("primary",env,json,guard,db,factories,settings);
    }
    @Bean(destroyMethod="close")
    @Conditional(SecondaryInstalled.class)
    Link secondaryIso8583Link(Environment env,ObjectMapper json,OutboundUrlGuard guard,EdgeCorrelations db,
                              ObjectProvider<TransportSecurityContextFactory> factories,
                              ObjectProvider<PlatformSettings> settings) throws IOException {
        return link("secondary",env,json,guard,db,factories,settings);
    }
    @Bean Iso8583PaymentRail primaryIso8583Rail(@Qualifier("primaryIso8583Link") Link link) { return link.adapter(); }
    @Bean @Conditional(SecondaryInstalled.class)
    Iso8583PaymentRail secondaryIso8583Rail(@Qualifier("secondaryIso8583Link") Link link) { return link.adapter(); }
    @Bean InstalledBankLink primaryIso8583LinkView(@Qualifier("primaryIso8583Link") Link link) { return link.view(); }
    @Bean @Conditional(SecondaryInstalled.class)
    InstalledBankLink secondaryIso8583LinkView(@Qualifier("secondaryIso8583Link") Link link) { return link.view(); }

    private static Link link(String id, Environment env,ObjectMapper json,OutboundUrlGuard guard,
                             EdgeCorrelations db,ObjectProvider<TransportSecurityContextFactory> factories,
                             ObjectProvider<PlatformSettings> settings) throws IOException {
        String prefix = "elepay.iso8583."+id+".";
        Path path = Path.of(env.getRequiredProperty(prefix+"profile"));
        if (Files.size(path) > 65536) throw new IllegalArgumentException("Bank profile too large");
        BankProfile profile = json.readValue(path.toFile(),BankProfile.class);
        String host = env.getRequiredProperty(prefix+"host");
        int port = env.getRequiredProperty(prefix+"port",Integer.class);
        if (!guard.isPartnerEgressHost(host) || port < 1 || port > 65535)
            throw new IllegalArgumentException("Bank TCP destination not approved");
        var factory = factories.getIfAvailable(JdkTransportSecurityContextFactory::new);
        Set<String> pins = Set.copyOf(Arrays.asList(env.getRequiredProperty(prefix+"pins").split(",")));
        if (pins.isEmpty() || pins.stream().anyMatch(s -> {
            try { return Base64.getDecoder().decode(s).length != 32; } catch (IllegalArgumentException e) { return true; }
        })) throw new IllegalArgumentException("Bank certificate pins required");
        var material = new TransportSecurityContextFactory.ClientTlsMaterial(
                Path.of(env.getRequiredProperty(prefix+"keystore")),env.getRequiredProperty(prefix+"keystore-password").toCharArray(),"PKCS12",
                Path.of(env.getRequiredProperty(prefix+"truststore")),env.getRequiredProperty(prefix+"truststore-password").toCharArray(),"PKCS12",pins);
        SSLContext context = factory.clientContext(material);
        byte[] key = Base64.getDecoder().decode(env.getRequiredProperty(prefix+"correlation-key"));
        Duration connect = Duration.ofSeconds(5);
        var connector = (PersistentIso8583Transport.Connector) () -> {
            // Resolve once, validate every address, then connect to that exact address while preserving TLS SNI/hostname identity.
            if (!guard.isPartnerEgressHost(host)) throw new IOException("Bank destination not approved");
            InetAddress[] addresses = guard.resolveForConnection(host);
            for (var address : addresses) if (guard.blockedAddress(host,address) != null) throw new IOException("Bank address not approved");
            Socket raw = new Socket();
            try {
                raw.connect(new InetSocketAddress(addresses[0],port),Math.toIntExact(connect.toMillis()));
                raw.setSoTimeout(Math.toIntExact(connect.toMillis()));
                SSLSocket tls = (SSLSocket) context.getSocketFactory().createSocket(raw,host,port,true);
                tls.setSSLParameters(factory.clientParameters());
                tls.startHandshake();
                return tls;
            } catch (IOException | RuntimeException e) { try { raw.close(); } catch (IOException ignored) {} throw e; }
        };
        var transport = new PersistentIso8583Transport(connector,profile,() -> db.next().stan(),
                connect,Duration.ofSeconds(30),env.getProperty(prefix+"max-in-flight",Integer.class,16));
        try {
            var network = new Iso8583BankNetwork(profile,transport,db,key,Duration.ofSeconds(4),Duration.ofSeconds(30),Clock.systemUTC(),host.toLowerCase(Locale.ROOT)+":"+port);
            var pause = BankLinkSettings.pausedFor("iso8583", id);
            java.util.function.BooleanSupplier paused =
                    () -> Boolean.parseBoolean(PlatformSettings.valueOf(settings.getIfAvailable(), pause));
            network.setPaused(paused);
            var adapter = new Iso8583PaymentRail(profile,network);
            var view = new InstalledBankLink("iso8583", id, profile.railId(), profile.institutions().keySet(),
                    adapter::bankContract, paused, transport::connected);
            return new Link(profile,transport,adapter,view);
        } catch (RuntimeException e) { transport.close(); throw e; }
        finally { Arrays.fill(key,(byte)0); }
    }
}
