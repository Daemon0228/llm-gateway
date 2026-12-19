package dev.daemon.gateway.mapper;

import dev.daemon.gateway.log.RequestLog;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface RequestLogMapper {
    @Insert("""
            <script>
            INSERT INTO request_logs
              (request_id,trace_id,user_id,token_id,channel_id,model,is_stream,prompt_tokens,completion_tokens,cached_tokens,
               cost,status_code,error_type,retry_count,ttft_ms,latency_ms,created_at)
            VALUES
            <foreach collection="records" item="row" separator=",">
              (#{row.requestId},#{row.traceId},#{row.userId},#{row.tokenId},#{row.channelId},#{row.model},#{row.stream},
               #{row.promptTokens},#{row.completionTokens},#{row.cachedTokens},#{row.cost},#{row.statusCode},
               #{row.errorType},#{row.retryCount},#{row.ttftMs},#{row.latencyMs},#{row.createdAt})
            </foreach>
            </script>
            """)
    @Options(timeout = 3)
    void insertBatch(@Param("records") List<RequestLog> records);
}
