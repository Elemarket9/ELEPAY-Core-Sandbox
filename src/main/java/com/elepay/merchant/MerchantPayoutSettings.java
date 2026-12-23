package com.elepay.merchant;

import com.elepay.common.SettingDefinition;
import com.elepay.common.SettingDefinitions;
import java.util.List;
import org.springframework.stereotype.Component;

/** Merchant payout-destination rules, set by operations in the console (maker-checker). */
@Component
public class MerchantPayoutSettings implements SettingDefinitions {
    private static final String AREA = "Merchant payout destinations";

    public static final SettingDefinition OWNER_NAME_REQUIRES_ID_CHECK = SettingDefinition.flag(
            "merchant.payout.owner_name_requires_id_check", AREA, "Owner name needs a Ghana Card check",
            "When on, a payout account in the founding owner's name is approved only after the owner has passed a "
                    + "live Ghana Card check, and the name on the card is what must match. When off, the name the "
                    + "owner signed up with is also accepted. The business's legal name is always accepted. Turn this "
                    + "on once the national ID check is connected.", false);

    @Override
    public List<SettingDefinition> settings() {
        return List.of(OWNER_NAME_REQUIRES_ID_CHECK);
    }
}
