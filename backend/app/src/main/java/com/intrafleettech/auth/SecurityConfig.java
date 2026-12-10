package com.intrafleettech.auth;

import com.intrafleettech.ingest.TraccarForwardController;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.SecurityFilterChain;

import java.time.Clock;
import java.util.List;

@Configuration
@EnableMethodSecurity
public class SecurityConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        // Four hashes at a time: 64 MiB at most, whatever arrives at the login endpoint.
        return new BoundedPasswordEncoder(Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8(), 4);
    }

    @Bean
    public SecurityFilterChain apiSecurity(HttpSecurity http, TokenService tokens) throws Exception {
        http
                .csrf(csrf -> csrf.disable()) // tokens travel in headers, never in cookies
                .cors(Customizer.withDefaults())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/login", "/api/v1/auth/refresh", "/api/v1/auth/logout")
                        .permitAll()
                        .requestMatchers("/actuator/health/**", "/actuator/health", "/actuator/info").permitAll()
                        .requestMatchers("/actuator/**").hasRole(Role.PLATFORM_ADMIN.name())
                        // The Traccar forward endpoint carries no user: it checks a shared secret itself, before it
                        // reads the body. It must also be kept off the public proxy (progress.md P6-2). Any other
                        // internal path is closed until it is listed here.
                        .requestMatchers(HttpMethod.POST, TraccarForwardController.PATH).permitAll()
                        .requestMatchers("/internal/**").denyAll()
                        .requestMatchers("/api/v1/platform/**").hasRole(Role.PLATFORM_ADMIN.name())
                        .anyRequest().authenticated())
                .oauth2ResourceServer(resource -> resource.jwt(jwt -> jwt
                        .decoder(tokens.decoder())
                        .jwtAuthenticationConverter(roleConverter())));
        return http.build();
    }

    private static Converter<Jwt, AbstractAuthenticationToken> roleConverter() {
        return jwt -> new JwtAuthenticationToken(jwt,
                List.of(new SimpleGrantedAuthority("ROLE_" + jwt.getClaimAsString(TokenService.ROLE_CLAIM))),
                jwt.getSubject());
    }
}
