package io.github.kalpak44.workspacedai.api.provider;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class OpenRouterPricingConfiguration {
  @Bean
  HttpOpenRouterPricing httpOpenRouterPricing() {
    return new HttpOpenRouterPricing();
  }
}
