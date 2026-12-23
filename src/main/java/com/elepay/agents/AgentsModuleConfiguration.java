package com.elepay.agents;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;

/**
 * Self-contained module boundary for Agents (cash-in/cash-out agent network operations).
 *
 * <p>Installed unless {@code elepay.modules.agents.enabled=false}. The code is inert until the main administrator
 * turns its licensed module switch on in the operations console (KillSwitchService.LICENSED_MODULES).
 */
@Configuration
@ConditionalOnExpression("${elepay.modules.agents.enabled:true}")
@ComponentScan(
        basePackages = "com.elepay.agents",
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class)
)
public class AgentsModuleConfiguration {
}
