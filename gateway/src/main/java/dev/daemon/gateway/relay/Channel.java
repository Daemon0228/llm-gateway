package dev.daemon.gateway.relay;

public record Channel(long id, String baseUrl, byte[] apiKeyEnc, int priority, int weight) { }
