package dev.daemon.gateway.config;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;
import java.io.IOException;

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

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Map<String, Object>> badArgument(IllegalArgumentException error) {
        return gateway(new GatewayException(400, "invalid_request", error.getMessage()));
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Map<String, Object>> databaseUnavailable() {
        return gateway(new GatewayException(503, "database_unavailable", "Database is unavailable"));
    }

    @ExceptionHandler(IOException.class)
    void streamIoFailure(HttpServletResponse response) {
        // MVC 在流式任务结束后还会 flush；已断开的连接不能再发送第二份错误响应。
        if (!response.isCommitted()) {
            try {
                errors.write(response, response.getOutputStream(),
                        new GatewayException(502, "stream_interrupted", "The response stream was interrupted"));
            } catch (IOException disconnected) { }
        }
    }
}
