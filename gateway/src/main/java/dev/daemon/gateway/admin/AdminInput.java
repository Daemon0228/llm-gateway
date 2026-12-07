package dev.daemon.gateway.admin;

import dev.daemon.gateway.config.GatewayException;

import java.util.Collection;
import java.util.List;

final class AdminInput {
    private AdminInput() { }

    static GatewayException invalid(String message) { return new GatewayException(400, "invalid_request", message); }

    static String required(String value, int max, String label) {
        if (value == null || value.isBlank() || value.strip().codePointCount(0, value.strip().length()) > max) {
            throw invalid(label + " is required and must be at most " + max + " characters");
        }
        return value.strip();
    }

    static List<String> names(Collection<String> values, int width, int count, String label) {
        if (values == null || values.size() > count) { throw invalid("Invalid " + label); }
        return values.stream().map(v -> required(v, width, label)).map(v -> {
            if (v.contains(",")) { throw invalid(label + " cannot contain commas"); }
            return v;
        }).distinct().toList();
    }

    static int nonnegative(Integer value, int fallback, String label) {
        if (value == null) { return fallback; }
        if (value < 0) { throw invalid(label + " must be non-negative"); }
        return value;
    }
}
