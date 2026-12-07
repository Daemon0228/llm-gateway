package dev.daemon.gateway.mapper;

import com.fasterxml.jackson.annotation.JsonIgnore;
import org.apache.ibatis.annotations.*;
import java.util.List;

@Mapper
public interface ChannelAdminMapper {
    String COLUMNS = "id,name,type,base_url,api_key_enc,priority,weight,status";
    @Select("SELECT " + COLUMNS + " FROM channels ORDER BY priority DESC,id")
    List<Row> list();

    @Select("SELECT " + COLUMNS + " FROM channels WHERE id=#{id}")
    Row find(long id);

    @Select("SELECT " + COLUMNS + " FROM channels WHERE id=#{id} FOR UPDATE")
    Row lock(long id);

    @Select("SELECT channel_id,group_name,model,enabled FROM abilities ORDER BY channel_id,group_name,model")
    List<Ability> abilities();

    @Select("SELECT channel_id,group_name,model,enabled FROM abilities WHERE channel_id=#{id} ORDER BY group_name,model")
    List<Ability> abilitiesFor(long id);

    @Insert("""
            INSERT INTO channels(name,type,base_url,api_key_enc,priority,weight,status)
            VALUES(#{name},#{type},#{baseUrl},#{apiKeyEnc},#{priority},#{weight},#{status})
            """)
    @Options(useGeneratedKeys=true,keyProperty="id")
    void insert(Write row);

    @Update("""
            UPDATE channels SET name=#{name},type=#{type},base_url=#{baseUrl},api_key_enc=#{apiKeyEnc},
                priority=#{priority},weight=#{weight},status=#{status} WHERE id=#{id}
            """)
    void update(Write row);

    @Delete("DELETE FROM abilities WHERE channel_id=#{id}")
    void unbind(long id);

    @Insert("""
            INSERT INTO abilities(channel_id,group_name,model,priority,weight,enabled)
            VALUES(#{id},#{group},#{model},#{priority},#{weight},#{enabled})
            """)
    void bind(long id, String group, String model, int priority, int weight, int enabled);

    record Row(long id, String name, String type, String baseUrl, @JsonIgnore byte[] apiKeyEnc,
               int priority, int weight, int status) { }

    record Ability(long channelId, String groupName, String model, int enabled) { }

    final class Write {
        public Long id;
        public final String name, type, baseUrl;
        public final byte[] apiKeyEnc;
        public final int priority, weight, status;

        public Write(Long id, String name, String type, String baseUrl, byte[] apiKeyEnc,
                     int priority, int weight, int status) {
            this.id = id;
            this.name = name;
            this.type = type;
            this.baseUrl = baseUrl;
            this.apiKeyEnc = apiKeyEnc;
            this.priority = priority;
            this.weight = weight;
            this.status = status;
        }
    }
}
