package com.elepay.rails;

import com.elepay.common.SettingDefinition;
import com.elepay.common.SettingDefinitions;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * Whether account-name lookups are used, set by operations in the console (maker-checker). The lookup service's
 * address and credentials are deployment secrets; turning lookups on or off, or pausing one network that is
 * misbehaving, is a business decision and needs no redeploy. Lookups through an approved ISO bank route follow
 * that route's own approval.
 */
@Component
public class NameLookupSettings implements SettingDefinitions {
    private static final String AREA = "Account name lookup";

    public static final SettingDefinition MOMO_ENABLED = SettingDefinition.flag("rails.name_lookup.momo.enabled", AREA,
            "Mobile money name lookup", "Show and use the registered name of mobile money wallets (checkout, payout "
                    + "destinations, payouts and wallet transfers) when a lookup service is connected. When off, these "
                    + "checks behave as if no lookup service were connected.", true);
    public static final SettingDefinition BANK_ENABLED = SettingDefinition.flag("rails.name_lookup.bank.enabled", AREA,
            "Bank account name lookup", "Show and use the registered name of bank accounts when a lookup service is "
                    + "connected. When off, these checks behave as if no lookup service were connected.", true);
    public static final SettingDefinition PAUSED_NETWORKS = new SettingDefinition("rails.name_lookup.paused_networks",
            AREA, "Paused networks", "Network or bank codes whose name lookups are paused, separated by commas, or "
                    + "\"none\". Use this while one network's lookups are failing or returning wrong names.", "text",
            "none", (value, current) -> {
                Set<String> codes = parse(value);
                return codes.isEmpty() ? "none" : String.join(",", codes);
            });

    @Override
    public List<SettingDefinition> settings() {
        return List.of(MOMO_ENABLED, BANK_ENABLED, PAUSED_NETWORKS);
    }

    /** Codes compare without regard to case or surrounding spaces. */
    static Set<String> parse(String value) {
        String v = value == null ? "" : value.strip();
        if (v.isEmpty() || v.equalsIgnoreCase("none")) return Set.of();
        Set<String> codes = Arrays.stream(v.split(",")).map(c -> c.strip().toLowerCase(Locale.ROOT))
                .filter(c -> !c.isEmpty()).collect(Collectors.toCollection(java.util.TreeSet::new));
        for (String c : codes) {
            if (!c.matches("[a-z0-9][a-z0-9_-]{0,31}")) {
                throw new IllegalArgumentException("Use network codes such as net-a, separated by commas, or none");
            }
        }
        if (codes.size() > 50) throw new IllegalArgumentException("Pause at most 50 networks");
        return codes;
    }
}
