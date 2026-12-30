package io.queryforge.backend.agent.domainbuild.configuration;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(prefix = "query-forge.build", name = "scheduler-enabled", havingValue = "true")
public class DomainBuildSchedulingConfiguration {
}
