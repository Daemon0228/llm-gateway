package dev.daemon.gateway.config;

import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

@RestControllerAdvice
public class ApiExceptionHandler {
    private final OpenAiErrors errors;

    public ApiExceptionHandler(OpenAiErrors errors) { this.errors = errors; }

    @ExceptionHandler(GatewayException.class)
    ResponseEntity<Map<String, Object>> gateway(GatewayException error) {
        return ResponseEntity.status(error.status()).body(errors.body(error));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Map<String, Object>> invalidJson() {
        return gateway(new GatewayException(400, "invalid_request", "Request body must be valid JSON"));
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Map<String, Object>> databaseUnavailable() {
        return gateway(new GatewayException(503, "database_unavailable", "Database is unavailable"));
    }
}
