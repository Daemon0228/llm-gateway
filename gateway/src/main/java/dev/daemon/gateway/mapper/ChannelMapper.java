package dev.daemon.gateway.mapper;

import dev.daemon.gateway.relay.Channel;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface ChannelMapper {
    @Select("""
            SELECT c.id, c.base_url, c.api_key_enc, a.priority, a.weight
              FROM abilities a JOIN channels c ON c.id = a.channel_id
             WHERE a.group_name = #{group} AND a.model = #{model} AND a.enabled = 1 AND c.status = 1 AND a.weight > 0
               AND c.type IN ('openai', 'deepseek', 'mock')
             ORDER BY a.priority DESC, c.id
            """)
    List<Channel> findCandidates(@Param("group") String group, @Param("model") String model);

    default Channel findSingle(String group, String model) {
        return findCandidates(group, model).stream().findFirst().orElse(null);
    }

    @Select("""
            SELECT DISTINCT a.model
              FROM abilities a JOIN channels c ON c.id = a.channel_id
             WHERE a.group_name = #{group} AND a.enabled = 1 AND c.status = 1 AND a.weight > 0
               AND c.type IN ('openai', 'deepseek', 'mock')
             ORDER BY a.model
            """)
    List<String> availableModels(String group);
}
