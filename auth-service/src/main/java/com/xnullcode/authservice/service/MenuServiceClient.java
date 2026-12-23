package com.xnullcode.authservice.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

@Service
public class MenuServiceClient {

    private static final Logger log = LoggerFactory.getLogger(MenuServiceClient.class);
    private static final int DEFAULT_MAX_ATTEMPTS = 3;
    private static final long DEFAULT_INITIAL_BACKOFF_MS = 250L;

    private final RestTemplate restTemplate;
    private final String menuServiceUrl;
    private final int maxAttempts;
    private final long initialBackoffMs;

    @Autowired
    public MenuServiceClient(RestTemplate restTemplate,
                             @Value("${menu.service.url:http://localhost:8082}") String menuServiceUrl) {
        this(restTemplate, menuServiceUrl, DEFAULT_MAX_ATTEMPTS, DEFAULT_INITIAL_BACKOFF_MS);
    }

    public MenuServiceClient(RestTemplate restTemplate,
                             String menuServiceUrl,
                             int maxAttempts,
                             long initialBackoffMs) {
        this.restTemplate = restTemplate;
        this.menuServiceUrl = menuServiceUrl;
        this.maxAttempts = Math.max(1, maxAttempts);
        this.initialBackoffMs = Math.max(0, initialBackoffMs);
    }

    @Async("seedingTaskExecutor")
    public void seedDefaultMenu(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Authorization", "Bearer " + token);
        HttpEntity<Void> entity = new HttpEntity<>(headers);

        long backoffMs = initialBackoffMs;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                restTemplate.exchange(menuServiceUrl + "/api/menu/seed", HttpMethod.POST, entity, Void.class);
                log.info("Default menu seeded successfully on attempt {}", attempt);
                return;
            } catch (ResourceAccessException | HttpServerErrorException e) {
                if (attempt == maxAttempts) {
                    log.error("Failed to seed default menu after {} attempts: {}", attempt, e.getMessage(), e);
                    return;
                }
                log.warn("Transient failure seeding default menu (attempt {}/{}): {}. Retrying in {}ms",
                        attempt, maxAttempts, e.getMessage(), backoffMs);
                if (backoffMs > 0) {
                    try {
                        Thread.sleep(backoffMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        log.warn("Menu seeding retry interrupted");
                        return;
                    }
                    backoffMs *= 2;
                }
            } catch (Exception e) {
                log.error("Non-retryable error seeding default menu on attempt {}: {}", attempt, e.getMessage(), e);
                return;
            }
        }
    }
}
