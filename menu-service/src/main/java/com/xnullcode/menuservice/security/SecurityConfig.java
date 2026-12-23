package com.xnullcode.menuservice.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private final JwtFilter jwtFilter;

    public SecurityConfig(JwtFilter jwtFilter) {
        this.jwtFilter = jwtFilter;
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
            .csrf(AbstractHttpConfigurer::disable)
            .cors(AbstractHttpConfigurer::disable)
            .authorizeHttpRequests(auth -> auth
                .requestMatchers("/uploads/**", "/error").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/menu").authenticated()
                .requestMatchers(HttpMethod.POST, "/api/menu/seed").hasAnyRole("KIOSK", "ADMIN")
                // NOTE: deduct-stock and restore-stock currently accept the forwarded caller JWT
                // from order-service during kiosk checkout; dedicated service-to-service auth is a future improvement.
                .requestMatchers(HttpMethod.POST, "/api/products/*/deduct-stock").hasAnyRole("KIOSK", "ORDERS", "ADMIN")
                .requestMatchers(HttpMethod.POST, "/api/products/*/restore-stock").hasAnyRole("KIOSK", "ORDERS", "ADMIN")
                .requestMatchers(HttpMethod.POST, "/api/products", "/api/products/**").hasRole("ADMIN")
                .requestMatchers(HttpMethod.PUT, "/api/products/**").hasRole("ADMIN")
                .requestMatchers(HttpMethod.DELETE, "/api/products/**").hasRole("ADMIN")
                .anyRequest().authenticated()
            )
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS));

        http.addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }
}
