package com.elepay.rails;

import com.elepay.common.ApiException;
import com.elepay.common.Idempotency;
import com.elepay.common.TokenBucketRateLimiter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/** Routes beneficiary verification to the connected network for a rail. */
@Component
public class NameVerifications {
    private record Route(String rail, String network) {}
    private final Map<String, NameVerification> railWide;
    private final Map<Route, NameVerification> networkSpecific;
    private final TokenBucketRateLimiter previews;
    private final boolean sharedRequired;
    private RailRegistry railRegistry;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void configureBankRoutes(RailRegistry registry) { this.railRegistry=registry; }
    private com.elepay.common.PlatformSettings settings;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void configureSettings(com.elepay.common.PlatformSettings settings) { this.settings=settings; }

    /** Operations' console switches for connected lookup services (not ISO bank routes, which have their own approval). */
    private boolean switchedOn(String rail, String network) {
        var flag = "bank".equals(rail) ? NameLookupSettings.BANK_ENABLED : NameLookupSettings.MOMO_ENABLED;
        if (!Boolean.parseBoolean(com.elepay.common.PlatformSettings.valueOf(settings, flag))) return false;
        return network == null || !NameLookupSettings.parse(com.elepay.common.PlatformSettings.valueOf(settings,
                NameLookupSettings.PAUSED_NETWORKS)).contains(network.strip().toLowerCase(java.util.Locale.ROOT));
    }

    NameVerifications(List<NameVerification> verifiers, StringRedisTemplate redis,
            @Value("${elepay.rate-limits.shared-required:false}") boolean sharedRequired,
            @Value("${elepay.rate-limits.multiplier:1}") int multiplier) {
        var byRail = new HashMap<String, NameVerification>();
        var byNetwork = new HashMap<Route, NameVerification>();
        for (var verifier : verifiers) {
            String rail = verifier.rail();
            if (!"momo".equals(rail) && !"bank".equals(rail)) {
                throw new IllegalStateException("Invalid account-name verification rail");
            }
            var networks = java.util.Set.copyOf(verifier.networks());
            if (networks.isEmpty()) {
                if (byRail.putIfAbsent(rail, verifier) != null) throw overlapping();
            } else {
                for (String network : networks) {
                    if (network.isBlank() || network.length() > 20 || !network.equals(network.strip())
                            || network.codePoints().anyMatch(Character::isISOControl)) {
                        throw new IllegalStateException("Invalid account-name verification network");
                    }
                    if (byNetwork.putIfAbsent(new Route(rail, network), verifier) != null) throw overlapping();
                }
            }
        }
        if (byNetwork.keySet().stream().anyMatch(route -> byRail.containsKey(route.rail()))) throw overlapping();
        this.railWide = Map.copyOf(byRail);
        this.networkSpecific = Map.copyOf(byNetwork);
        this.previews = TokenBucketRateLimiter.perMinute(20.0 * Math.max(1, multiplier),
                20.0 * Math.max(1, multiplier), redis);
        this.sharedRequired = sharedRequired;
    }

    private static IllegalStateException overlapping() {
        return new IllegalStateException("Overlapping account-name verifier routes");
    }

    private NameVerification forNetwork(String rail, String network) {
        NameVerification specific = networkSpecific.get(new Route(rail, network));
        return specific != null ? specific : railWide.get(rail);
    }

    /** Whether the requested rail and network have a configured verifier; not a health check. */
    public boolean configured(String rail, String network) {
        return ("bank".equals(rail) && railRegistry!=null && railRegistry.hasIsoBankRoute(network))
                || (forNetwork(rail, network) != null && switchedOn(rail, network));
    }

    /** Shared by both preview routes: refreshes, different merchants and different IPs do not reset a user's quota. */
    public NameVerification.Result verifyPreview(String subject, String rail, String network, String account) {
        String key = "account-name-preview:" + Idempotency.sha256(subject);
        boolean allowed = sharedRequired ? previews.tryAcquireShared(key) : previews.tryAcquire(key);
        if (!allowed) throw ApiException.tooManyRequests("Too many name checks. Try again in a minute.");
        return verify(rail, network, account);
    }

    /** Returns UNAVAILABLE when no network connection for the rail offers verification. */
    public NameVerification.Result verify(String rail, String network, String account) {
        if ("bank".equals(rail) && railRegistry!=null && railRegistry.hasIsoBankRoute(network)) {
            var r=railRegistry.verifyIsoBankName(network,account);
            if (r.outcome()==NameVerification.Outcome.VERIFIED) {
                String name=AccountNamePreview.registeredName(r);
                return name==null ? NameVerification.Result.unavailable(r.source())
                        : new NameVerification.Result(r.outcome(),name,r.source());
            }
            return new NameVerification.Result(r.outcome(),null,r.source());
        }
        NameVerification v = forNetwork(rail, network);
        if (v == null) return NameVerification.Result.unavailable("no_connection");
        if (!switchedOn(rail, network)) return NameVerification.Result.unavailable("switched_off");
        String source = v.getClass().getSimpleName();
        try {
            var result = v.verify(network, account);
            if (result == null || result.outcome() == null) return NameVerification.Result.unavailable(source);
            if (result.outcome() == NameVerification.Outcome.VERIFIED) {
                String name = AccountNamePreview.registeredName(result);
                if (name == null) return NameVerification.Result.unavailable(source);
                return new NameVerification.Result(result.outcome(), name, result.source());
            }
            return new NameVerification.Result(result.outcome(), null, result.source());
        } catch (RuntimeException e) {
            return NameVerification.Result.unavailable(source);
        }
    }
}
