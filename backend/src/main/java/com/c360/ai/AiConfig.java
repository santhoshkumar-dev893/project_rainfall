package com.c360.ai;

import com.c360.config.AiProperties;
import com.c360.config.ZohoProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

/** Wires the advisor: {@link NoAdvisor} unless AI is enabled and fully configured. */
@Configuration
class AiConfig {
    @Bean
    LayoutAdvisor layoutAdvisor(AiProperties ai, ZohoProperties zoho, RestClient.Builder builder) {
        return LayoutAdvisors.create(ai, zoho.accountsUrl(), builder);
    }
}
