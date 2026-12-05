package dev.daemon.gateway.mapper;

import dev.daemon.gateway.log.RequestLog;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface RequestLogMapper {
    @Insert("""
            INSERT INTO request_logs
              (request_id,user_id,token_id,channel_id,model,is_stream,prompt_tokens,completion_tokens,cached_tokens,
               cost,status_code,error_type,retry_count,ttft_ms,latency_ms,created_at)
            VALUES
              (#{requestId},#{userId},#{tokenId},#{channelId},#{model},#{stream},#{promptTokens},#{completionTokens},
               #{cachedTokens},#{cost},#{statusCode},#{errorType},#{retryCount},#{ttftMs},#{latencyMs},#{createdAt})
            """)
    void insert(RequestLog record);
}
