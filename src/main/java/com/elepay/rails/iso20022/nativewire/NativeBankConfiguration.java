package com.elepay.rails.iso20022.nativewire;

import com.elepay.common.OutboundUrlGuard;
import com.elepay.security.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.*;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.config.*;
import org.apache.hc.client5.http.impl.classic.*;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.*;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

/** Installed when the reviewed bank profile and secrets are deployed; route approval and the console pause
 * (BankLinkSettings) decide its use. There is no environment on/off flag. */
@Configuration(proxyBeanMethods=false)
@org.springframework.context.annotation.Conditional(NativeBankConfiguration.PrimaryInstalled.class)
class NativeBankConfiguration {
    static final class PrimaryInstalled implements org.springframework.context.annotation.Condition {
        @Override public boolean matches(org.springframework.context.annotation.ConditionContext c,org.springframework.core.type.AnnotatedTypeMetadata m){
            return org.springframework.util.StringUtils.hasText(c.getEnvironment().getProperty("elepay.iso20022-native.primary.profile"));
        }
    }
    static final class SecondaryInstalled implements org.springframework.context.annotation.Condition {
        @Override public boolean matches(org.springframework.context.annotation.ConditionContext c,org.springframework.core.type.AnnotatedTypeMetadata m){
            return org.springframework.util.StringUtils.hasText(c.getEnvironment().getProperty("elepay.iso20022-native.secondary.profile"));
        }
    }
    record Link(NativeBankPaymentRail rail,CloseableHttpClient client,com.elepay.rails.InstalledBankLink view) implements AutoCloseable {
        @Override public void close() throws IOException {client.close();}
    }
    @Bean NativeCorrelations nativeCorrelations(JdbcClient db,PlatformTransactionManager tm){return new NativeCorrelations(db,tm);}
    @Bean(destroyMethod="close")
    Link primaryNativeLink(Environment env,ObjectMapper json,OutboundUrlGuard guard,NativeCorrelations db,
                           ObjectProvider<TransportSecurityContextFactory> factories,
                           ObjectProvider<com.elepay.common.PlatformSettings> settings) throws Exception {
        return link("primary",env,json,guard,db,factories,settings);
    }
    @Bean(destroyMethod="close")
    @org.springframework.context.annotation.Conditional(SecondaryInstalled.class)
    Link secondaryNativeLink(Environment env,ObjectMapper json,OutboundUrlGuard guard,NativeCorrelations db,
                             ObjectProvider<TransportSecurityContextFactory> factories,
                             ObjectProvider<com.elepay.common.PlatformSettings> settings)throws Exception {
        return link("secondary",env,json,guard,db,factories,settings);
    }
    @Bean NativeBankPaymentRail primaryNativeRail(@Qualifier("primaryNativeLink") Link link){return link.rail();}
    @Bean @org.springframework.context.annotation.Conditional(SecondaryInstalled.class)
    NativeBankPaymentRail secondaryNativeRail(@Qualifier("secondaryNativeLink") Link link){return link.rail();}
    @Bean com.elepay.rails.InstalledBankLink primaryNativeLinkView(@Qualifier("primaryNativeLink") Link link){return link.view();}
    @Bean @org.springframework.context.annotation.Conditional(SecondaryInstalled.class)
    com.elepay.rails.InstalledBankLink secondaryNativeLinkView(@Qualifier("secondaryNativeLink") Link link){return link.view();}
    private static Link link(String slot,Environment env,ObjectMapper json,OutboundUrlGuard guard,NativeCorrelations db,
                             ObjectProvider<TransportSecurityContextFactory> factories,
                             ObjectProvider<com.elepay.common.PlatformSettings> settings)throws Exception {
        String prefix="elepay.iso20022-native."+slot+".";
        Path file=Path.of(env.getRequiredProperty(prefix+"profile")).toRealPath();
        if(Files.size(file)>65536)throw new IllegalArgumentException("Bank profile too large");
        NativeBankProfile p=json.readValue(file.toFile(),NativeBankProfile.class);
        Path dir=file.getParent();
        var hdr=NativeBankProfile.load(dir,p.header());
        var messages=new HashMap<String,NativeBankProfile.Loaded>();
        for(var e:p.messages().entrySet())messages.put(e.getKey(),NativeBankProfile.load(dir,e.getValue()));
        Map<String,URI> urls=new HashMap<>();
        for(var e:p.endpoints().entrySet()){
            URI uri=URI.create(e.getValue());
            if(!"https".equals(uri.getScheme())||uri.getHost()==null||uri.getUserInfo()!=null||uri.getFragment()!=null||
                    uri.getQuery()!=null||!guard.isPartnerEgressHost(uri.getHost()))throw new IllegalArgumentException("Bank endpoint not approved");
            urls.put(e.getKey(),uri);
        }
        var factory=factories.getIfAvailable(JdkTransportSecurityContextFactory::new);
        Set<String> pins=Set.copyOf(Arrays.asList(env.getRequiredProperty(prefix+"tls-pins").split(",")));
        if(pins.isEmpty()||pins.stream().anyMatch(s->Base64.getDecoder().decode(s).length!=32))throw new IllegalArgumentException("Bank TLS pins required");
        var material=new TransportSecurityContextFactory.ClientTlsMaterial(
                Path.of(env.getRequiredProperty(prefix+"tls-keystore")),env.getRequiredProperty(prefix+"tls-keystore-password").toCharArray(),"PKCS12",
                Path.of(env.getRequiredProperty(prefix+"tls-truststore")),env.getRequiredProperty(prefix+"tls-truststore-password").toCharArray(),"PKCS12",pins);
        char[] pass=env.getRequiredProperty(prefix+"signing-key-password").toCharArray();
        PrivateKey signing;
        // PKCS11 provider is explicitly configured by the deployment for HSM-backed signing, otherwise a protected PKCS12 file.
        try {
            String provider=env.getProperty(prefix+"signing-provider","");
            KeyStore ks;
            if(!provider.isBlank()) {ks=KeyStore.getInstance("PKCS11",provider);ks.load(null,pass);}
            else {ks=KeyStore.getInstance("PKCS12");try(var in=Files.newInputStream(Path.of(env.getRequiredProperty(prefix+"signing-keystore")))){ks.load(in,pass);}}
            signing=(PrivateKey)ks.getKey(env.getRequiredProperty(prefix+"signing-alias"),pass);
            if(signing==null)throw new IllegalArgumentException("Signing key unavailable");
        }finally{Arrays.fill(pass,'\0');}
        X509Certificate partner;
        try(var in=Files.newInputStream(Path.of(env.getRequiredProperty(prefix+"partner-signing-certificate")))){
            partner=(X509Certificate)CertificateFactory.getInstance("X.509").generateCertificate(in);
            partner.checkValidity();
        }
        var envelope=new SignedIsoEnvelope(p.wrapperNamespace(),p.wrapperName(),p.header().namespace(),hdr.schema(),signing,partner);
        var tls=ClientTlsStrategyBuilder.create().setSslContext(factory.clientContext(material)).setTlsVersions("TLSv1.3")
                .setHostnameVerifier(new DefaultHostnameVerifier()).buildClassic();
        var dns=new DnsResolver(){
            @Override public InetAddress[] resolve(String host)throws UnknownHostException{
                if(!guard.isPartnerEgressHost(host))throw new UnknownHostException("Bank egress host not approved");
                InetAddress[] addresses=guard.resolveForConnection(host);
                for(InetAddress a:addresses)if(guard.blockedAddress(host,a)!=null)throw new UnknownHostException("Bank egress address blocked");
                return addresses;
            }
            @Override public String resolveCanonicalHostname(String host)throws UnknownHostException{resolve(host);return host;}
        };
        var pool=PoolingHttpClientConnectionManagerBuilder.create().setTlsSocketStrategy(tls).setDnsResolver(dns)
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(Timeout.ofSeconds(5)).setSocketTimeout(Timeout.ofSeconds(30)).build())
                .setMaxConnTotal(8).setMaxConnPerRoute(8).build();
        var client=HttpClients.custom().setConnectionManager(pool).disableRedirectHandling().disableAutomaticRetries().disableCookieManagement()
                .setDefaultRequestConfig(RequestConfig.custom().setConnectionRequestTimeout(Timeout.ofSeconds(5)).setResponseTimeout(Timeout.ofSeconds(30)).build()).build();
        byte[] key=Base64.getDecoder().decode(env.getRequiredProperty(prefix+"correlation-key"));
        try{
            var http=RestClient.builder().requestFactory(new HttpComponentsClientHttpRequestFactory(client)).build();
            NativeIso20022BankNetwork.Wire wire=(operation,payload)->{
                URI uri=urls.get(operation);
                if(uri==null)throw new IllegalArgumentException("Unconfigured native operation");
                guard.validatePartnerEgress(uri.toString());
                return http.post().uri(uri).contentType(MediaType.APPLICATION_XML).body(payload).exchange((req,res)->{
                    byte[] body=res.getBody().readNBytes(SignedIsoEnvelope.MAX_BYTES+1);
                    if(body.length>SignedIsoEnvelope.MAX_BYTES)throw new IOException("Native response exceeded limit");
                    return new NativeIso20022BankNetwork.Reply(res.getStatusCode().value(),new String(body,StandardCharsets.UTF_8));
                });
            };
            var network=new NativeIso20022BankNetwork(p,hdr,messages,envelope,wire,db,json,key);
            var pause=com.elepay.rails.BankLinkSettings.pausedFor("iso20022",slot);
            java.util.function.BooleanSupplier paused=
                    ()->Boolean.parseBoolean(com.elepay.common.PlatformSettings.valueOf(settings.getIfAvailable(),pause));
            network.setPaused(paused);
            var rail=new NativeBankPaymentRail(p,network);
            var view=new com.elepay.rails.InstalledBankLink("iso20022",slot,p.railId(),Set.of(p.institution()),
                    rail::bankContract,paused,()->null);
            return new Link(rail,client,view);
        }catch(RuntimeException e){client.close();throw e;}finally{Arrays.fill(key,(byte)0);}
    }
}
