package dev.daemon.gateway.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

@Mapper
public interface UpstreamAttemptMapper {
    @Insert("""
            INSERT INTO upstream_attempts
              (attempt_id, request_id, trace_id, attempt_no, channel_id, model, protocol, is_stream, status, started_at)
            VALUES
              (#{attemptId}, #{requestId}, #{traceId}, #{attemptNo}, #{channelId}, #{model}, #{protocol}, #{stream},
               'DISPATCHING', #{startedAt})
            """)
    void insertDispatching(@Param("attemptId") String attemptId,
                           @Param("requestId") String requestId,
                           @Param("traceId") String traceId,
                           @Param("attemptNo") int attemptNo,
                           @Param("channelId") long channelId,
                           @Param("model") String model,
                           @Param("protocol") String protocol,
                           @Param("stream") boolean stream,
                           @Param("startedAt") LocalDateTime startedAt);

    @Update("""
            UPDATE upstream_attempts
               SET status = #{status},
                   http_status = #{httpStatus},
                   error_type = #{errorType},
                   upstream_request_id = #{upstreamRequestId},
                   prompt_tokens = #{promptTokens},
                   completion_tokens = #{completionTokens},
                   cached_tokens = #{cachedTokens},
                   estimated_cost = #{estimatedCost},
                   ttft_ms = #{ttftMs},
                   latency_ms = #{latencyMs},
                   finished_at = #{finishedAt}
             WHERE attempt_id = #{attemptId}
            """)
    int finish(@Param("attemptId") String attemptId,
               @Param("status") String status,
               @Param("httpStatus") Integer httpStatus,
               @Param("errorType") String errorType,
               @Param("upstreamRequestId") String upstreamRequestId,
               @Param("promptTokens") int promptTokens,
               @Param("completionTokens") int completionTokens,
               @Param("cachedTokens") int cachedTokens,
               @Param("estimatedCost") long estimatedCost,
               @Param("ttftMs") Integer ttftMs,
               @Param("latencyMs") int latencyMs,
               @Param("finishedAt") LocalDateTime finishedAt);
}
