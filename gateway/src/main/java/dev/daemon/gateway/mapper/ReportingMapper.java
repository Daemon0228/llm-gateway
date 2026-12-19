package dev.daemon.gateway.mapper;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface ReportingMapper {
    @Select("""
            <script>
            SELECT id,request_id,trace_id,token_id,channel_id,model,is_stream,prompt_tokens,completion_tokens,cached_tokens,
                   cost,status_code,error_type,retry_count,ttft_ms,latency_ms,created_at
              FROM request_logs
             WHERE user_id=#{user}
            <if test="requestId != null">AND request_id=#{requestId}</if>
            <if test="time != null">
              AND (created_at &lt; #{time} OR (created_at=#{time} AND id &lt; #{id}))
            </if>
             ORDER BY created_at DESC,id DESC LIMIT #{limit}
            </script>
            """)
    List<Log> logs(long user, String requestId, LocalDateTime time, Long id, int limit);

    @Select("""
            <script>
            SELECT l.id,l.account_id,a.owner_type,l.request_id,l.type,l.delta_available,l.delta_frozen,
                   l.balance_after,l.operator,l.created_at
              FROM quota_ledger l JOIN quota_accounts a ON a.id=l.account_id
             WHERE l.account_id IN (
                       SELECT account_id FROM users WHERE id=#{user}
                       UNION
                       SELECT account_id FROM tokens WHERE user_id=#{user} AND account_id IS NOT NULL
                       UNION
                       SELECT qa.id FROM users u JOIN quota_accounts qa ON qa.owner_type=1 AND qa.owner_id=u.dept_id WHERE u.id=#{user}
                   )
               AND (a.owner_type != 1 OR EXISTS (
                       SELECT 1 FROM billing_records b WHERE b.request_id=l.request_id AND b.user_id=#{user}
                   ))
            <if test="requestId != null">AND l.request_id=#{requestId}</if>
            <if test="time != null">
              AND (l.created_at &lt; #{time} OR (l.created_at=#{time} AND l.id &lt; #{id}))
            </if>
             ORDER BY l.created_at DESC,l.id DESC LIMIT #{limit}
            </script>
            """)
    List<Ledger> ledger(long user, String requestId, LocalDateTime time, Long id, int limit);

    @Select("""
            SELECT DATE(created_at) AS day,model,COUNT(*) AS calls,
                   SUM(prompt_tokens) AS prompt_tokens,SUM(completion_tokens) AS completion_tokens,
                   SUM(cached_tokens) AS cached_tokens,SUM(cost) AS cost
              FROM request_logs WHERE user_id=#{user} AND created_at>=#{start} AND created_at<#{end}
             GROUP BY DATE(created_at),model ORDER BY day,model
            """)
    List<Usage> usage(long user, LocalDateTime start, LocalDateTime end);

    @Select("""
            SELECT a.attempt_id, a.request_id, a.trace_id, a.attempt_no, a.channel_id, a.model,
                   a.protocol, a.is_stream, a.status, a.http_status, a.error_type,
                   a.upstream_request_id, a.prompt_tokens, a.completion_tokens, a.cached_tokens,
                   a.estimated_cost, a.ttft_ms, a.latency_ms, a.started_at, a.finished_at
              FROM upstream_attempts a
             WHERE a.request_id = #{requestId}
               AND (
                     EXISTS (SELECT 1 FROM billing_records b WHERE b.request_id = a.request_id AND b.user_id = #{user})
                  OR EXISTS (SELECT 1 FROM request_logs r WHERE r.request_id = a.request_id AND r.user_id = #{user})
               )
             ORDER BY a.attempt_no ASC
            """)
    List<Attempt> attempts(long user, String requestId);

    record Log(long id, String requestId, String traceId, long tokenId, Long channelId, String model, boolean isStream,
               int promptTokens, int completionTokens, int cachedTokens,
               @JsonSerialize(using=ToStringSerializer.class) long cost,
               int statusCode, String errorType, int retryCount, Integer ttftMs, int latencyMs,
               LocalDateTime createdAt) { }

    record Attempt(String attemptId, String requestId, String traceId, int attemptNo, long channelId, String model,
                   String protocol, boolean isStream, String status, Integer httpStatus, String errorType,
                   String upstreamRequestId, int promptTokens, int completionTokens, int cachedTokens,
                   @JsonSerialize(using=ToStringSerializer.class) long estimatedCost,
                   Integer ttftMs, Integer latencyMs, LocalDateTime startedAt, LocalDateTime finishedAt) { }

    record Ledger(long id, long accountId, int ownerType, String requestId, String type,
                  @JsonSerialize(using=ToStringSerializer.class) long deltaAvailable,
                  @JsonSerialize(using=ToStringSerializer.class) long deltaFrozen,
                  @JsonSerialize(using=ToStringSerializer.class) long balanceAfter,
                  String operator, LocalDateTime createdAt) { }

    record Usage(LocalDate day, String model, long calls, long promptTokens, long completionTokens,
                 long cachedTokens, @JsonSerialize(using=ToStringSerializer.class) long cost) { }
}
