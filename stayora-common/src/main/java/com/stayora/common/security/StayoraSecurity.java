package com.stayora.common.security;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class StayoraSecurity {
    public static final String ISSUER = "https://auth.stayora.local";
    public static final String AUDIENCE = "stayora-api";

    @Bean
    public SecretKey stayoraJwtKey(@Value("${STAYORA_JWT_SECRET:}") String secret) {
        return new SecretKeySpec(SharedSecrets.requireKey(secret, "STAYORA_JWT_SECRET"), "HmacSHA256");
    }

    @Bean
    public JwtDecoder jwtDecoder(SecretKey key) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<Jwt>(Arrays.asList(
                new JwtTimestampValidator(Duration.ZERO),
                new JwtIssuerValidator(ISSUER),
                new JwtClaimValidator<List<String>>("aud", Collections.singletonList(AUDIENCE)::equals),
                new JwtClaimValidator<Instant>("exp", expiration -> expiration != null),
                new JwtClaimValidator<String>("sub", subject -> subject != null && subject.matches("[1-9][0-9]{0,18}")),
                new JwtClaimValidator<String>("role", role -> "USER".equals(role) || "OPERATOR".equals(role)))));
        return decoder;
    }

    @Bean
    public SecurityFilterChain stayoraFilterChain(HttpSecurity http,
            @Value("${stayora.internal-catalog.enabled:false}") boolean internalCatalog,
            @Value("${stayora.payments.internal:false}") boolean internalPayments,
            @Value("${stayora.payments.provider:false}") boolean provider,
            @Value("${stayora.security.public-catalog:false}") boolean publicCatalog) throws Exception {
        JwtGrantedAuthoritiesConverter authorities = new JwtGrantedAuthoritiesConverter();
        authorities.setAuthoritiesClaimName("role");
        authorities.setAuthorityPrefix("ROLE_");
        JwtAuthenticationConverter authentication = new JwtAuthenticationConverter();
        authentication.setJwtGrantedAuthoritiesConverter(authorities);

        HttpSecurity stateless = http.csrf().disable()
                .sessionManagement().sessionCreationPolicy(SessionCreationPolicy.STATELESS)
                .and();
        // Receipt controllers also require the peer secret and dedicated internal connector.
        stateless.authorizeRequests().antMatchers("/internal/events/**").permitAll();
        if (internalCatalog) {
            stateless.authorizeRequests().antMatchers("/internal/catalog/**").permitAll();
        }
        if (internalPayments) {
            stateless.authorizeRequests().antMatchers("/internal/payments/**").permitAll();
        }
        if (provider) {
            stateless.authorizeRequests().antMatchers(HttpMethod.POST, "/provider/callback").permitAll();
        }
        if (publicCatalog) {
            stateless.authorizeRequests().antMatchers(HttpMethod.POST, "/room-types/*/quote").permitAll();
            stateless.authorizeRequests()
                    .antMatchers(HttpMethod.GET, "/hotels/**", "/room-types/**").permitAll();
        }
        stateless.authorizeRequests()
                .antMatchers("/error").permitAll()
                .antMatchers(HttpMethod.GET, "/actuator/health").permitAll()
                .antMatchers(HttpMethod.POST, "/auth/login").permitAll()
                .antMatchers("/operator/**").hasRole("OPERATOR")
                .anyRequest().authenticated()
                .and().oauth2ResourceServer().jwt().jwtAuthenticationConverter(authentication);
        return http.build();
    }
}
