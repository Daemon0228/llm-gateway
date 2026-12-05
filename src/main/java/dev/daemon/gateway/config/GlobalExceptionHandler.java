package dev.daemon.gateway.config;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.LinkedHashMap;
import java.util.Map;

@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(GatewayException.class)
    public ResponseEntity<Map<String, Object>> handleGatewayException(GatewayException ex) {
        Map<String, Object> errorBody = new LinkedHashMap<>();
        errorBody.put("message", ex.getMessage());
        errorBody.put("type", ex.getStatus().is4xxClientError() ? "invalid_request_error" : "api_error");
        errorBody.put("code", ex.getCode());

        HttpHeaders headers = new HttpHeaders();
        if (ex.getRetryAfterSeconds() != null && ex.getRetryAfterSeconds() > 0) {
            headers.add(HttpHeaders.RETRY_AFTER, String.valueOf(ex.getRetryAfterSeconds()));
        }

        return new ResponseEntity<>(Map.of("error", errorBody), headers, ex.getStatus());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleBadRequest(IllegalArgumentException ex) {
        Map<String, Object> errorBody = Map.of(
                "message", ex.getMessage() == null ? "Bad request" : ex.getMessage(),
                "type", "invalid_request_error",
                "code", "bad_request"
        );
        return new ResponseEntity<>(Map.of("error", errorBody), HttpStatus.BAD_REQUEST);
    }
}
