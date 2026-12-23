package com.xnullcode.authservice.service;

import com.xnullcode.authservice.config.AsyncConfig;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class MenuServiceClientTest {

    @Test
    void retriesTransientServerErrorsAndSendsSingleAuthHeader() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);

        server.expect(requestTo("http://menu.local/api/menu/seed"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer jwt-123"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        server.expect(requestTo("http://menu.local/api/menu/seed"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer jwt-123"))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));

        server.expect(requestTo("http://menu.local/api/menu/seed"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer jwt-123"))
                .andRespond(withSuccess());

        MenuServiceClient client = new MenuServiceClient(restTemplate, "http://menu.local", 3, 0L);
        client.seedDefaultMenu("jwt-123");

        server.verify();
    }

    @Test
    void doesNotRetryClientErrors() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);

        server.expect(times(1), requestTo("http://menu.local/api/menu/seed"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.FORBIDDEN));

        MenuServiceClient client = new MenuServiceClient(restTemplate, "http://menu.local", 3, 0L);
        client.seedDefaultMenu("jwt-123");

        server.verify();
    }

    @Test
    void asyncConfigProvidesBoundedSeedingExecutor() {
        ThreadPoolTaskExecutor executor = (ThreadPoolTaskExecutor) new AsyncConfig().seedingTaskExecutor();
        try {
            assertThat(executor.getCorePoolSize()).isEqualTo(2);
            assertThat(executor.getMaxPoolSize()).isEqualTo(4);
            assertThat(executor.getQueueCapacity()).isEqualTo(100);
            assertThat(executor.getThreadNamePrefix()).isEqualTo("menu-seed-");
        } finally {
            executor.shutdown();
        }
    }
}
