package dev.daemon.gateway.auth;

public record AdminPrincipal(long userId, String username, int role, long deptId) { }
