package com.elepay.rails;

import com.elepay.common.SettingDefinition;
import com.elepay.common.SettingDefinitions;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Per-link controls for the settlement-bank connections, set by operations in the console (maker-checker).
 * A link's profile, address, certificates and keys are deployment secrets, and approving a bank route is the
 * go-live decision. Pausing is the emergency control: no new credit or name enquiry is sent on a paused link
 * (payouts wait in the queue and are sent once it resumes, never re-sent on another route), while status queries,
 * returns and recalls continue so transfers already in flight still reconcile.
 */
@Component
public class BankLinkSettings implements SettingDefinitions {
    private static final String AREA = "Bank links";

    public static final SettingDefinition ISO8583_PRIMARY_PAUSED = paused("iso8583.primary", "ISO 8583 primary link");
    public static final SettingDefinition ISO8583_SECONDARY_PAUSED = paused("iso8583.secondary", "ISO 8583 secondary link");
    public static final SettingDefinition ISO20022_PRIMARY_PAUSED = paused("iso20022.primary", "ISO 20022 primary link");
    public static final SettingDefinition ISO20022_SECONDARY_PAUSED = paused("iso20022.secondary", "ISO 20022 secondary link");

    private static SettingDefinition paused(String slot, String label) {
        return SettingDefinition.flag("rails.bank_link." + slot + ".paused", AREA, "Pause " + label,
                "When on, no new payout or name check is sent on this bank link. Payouts wait and are sent when it is "
                        + "resumed (never on another route). Status checks, returns and recalls carry on.", false);
    }

    /** The pause setting for a link, by protocol ("iso8583" or "iso20022") and slot ("primary" or "secondary"). */
    public static SettingDefinition pausedFor(String protocol, String slot) {
        return switch (protocol + "." + slot) {
            case "iso8583.primary" -> ISO8583_PRIMARY_PAUSED;
            case "iso8583.secondary" -> ISO8583_SECONDARY_PAUSED;
            case "iso20022.primary" -> ISO20022_PRIMARY_PAUSED;
            case "iso20022.secondary" -> ISO20022_SECONDARY_PAUSED;
            default -> throw new IllegalArgumentException("Unknown bank link " + protocol + "." + slot);
        };
    }

    @Override
    public List<SettingDefinition> settings() {
        return List.of(ISO8583_PRIMARY_PAUSED, ISO8583_SECONDARY_PAUSED, ISO20022_PRIMARY_PAUSED, ISO20022_SECONDARY_PAUSED);
    }
}
