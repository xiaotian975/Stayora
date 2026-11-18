package com.stayora.common.traffic;

import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.springframework.boot.web.client.RestTemplateCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;

@Configuration(proxyBeanMethods = false)
class PeerTransport {
    @Bean(destroyMethod = "close")
    CloseableHttpClient peerHttpClient() {
        return HttpClients.custom().disableAutomaticRetries().disableRedirectHandling()
                .setMaxConnTotal(32).setMaxConnPerRoute(32).build();
    }

    @Bean
    RestTemplateCustomizer singleAttemptTransport(CloseableHttpClient peerHttpClient) {
        return template -> {
            HttpComponentsClientHttpRequestFactory factory = new HttpComponentsClientHttpRequestFactory(peerHttpClient);
            factory.setConnectionRequestTimeout(1000);
            factory.setConnectTimeout(2000);
            factory.setReadTimeout(5000);
            template.setRequestFactory(factory);
            template.setErrorHandler(new org.springframework.web.client.DefaultResponseErrorHandler() {
                @Override
                protected boolean hasError(org.springframework.http.HttpStatus status) {
                    return !status.is2xxSuccessful();
                }
            });
        };
    }
}
