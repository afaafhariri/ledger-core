package com.banking.frauddetectionservice.config;

import feign.RequestInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class InternalServiceFeignConfig {

    @Value("${internal.service-key}")
    private String internalServiceKey;

    @Bean
    public RequestInterceptor internalServiceKeyInterceptor() {
        return requestTemplate -> requestTemplate.header("X-Internal-Service-Key", internalServiceKey);
    }
}
