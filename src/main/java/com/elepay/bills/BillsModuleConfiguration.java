package com.elepay.bills;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;

/**
 * Self-contained module boundary for Bills (utility, airtime, and biller payments).
 *
 * <p>Installed unless {@code elepay.modules.bills.enabled=false}. The code is inert until the main administrator
 * turns its licensed module switch on in the operations console (KillSwitchService.LICENSED_MODULES).
 */
@Configuration
@ConditionalOnExpression("${elepay.modules.bills.enabled:true}")
@ComponentScan(
        basePackages = "com.elepay.bills",
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class)
)
public class BillsModuleConfiguration {
}
