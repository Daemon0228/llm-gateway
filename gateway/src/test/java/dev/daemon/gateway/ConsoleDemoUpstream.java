package dev.daemon.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Objects;
import java.util.concurrent.CountDownLatch;

public class ConsoleDemoUpstream {
    public static void main(String[] args) throws Exception {
        String credential = Objects.requireNonNull(System.getenv("MOCK_UPSTREAM_API_KEY"));
        try (var fixture = new HarnessFixtureUpstream(new ObjectMapper(), credential, false)) {
            System.out.println(fixture.baseUrl());
            new CountDownLatch(1).await();
        }
    }
}
