package dev.daemon.gateway.mapper;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface PriceAdminMapper {
    @Select("SELECT model,input_price,output_price,cached_input_price,updated_at FROM model_prices ORDER BY model")
    List<View> list();

    @Select("SELECT model,input_price,output_price,cached_input_price,updated_at FROM model_prices WHERE model=#{model}")
    View find(String model);

    @Insert("""
            INSERT INTO model_prices(model,input_price,output_price,cached_input_price)
            VALUES(#{model},#{input},#{output},#{cached}) AS incoming
            ON DUPLICATE KEY UPDATE input_price=incoming.input_price, output_price=incoming.output_price,
                                    cached_input_price=incoming.cached_input_price, updated_at=NOW(3)
            """)
    void save(String model, long input, long output, Long cached);

    record View(String model,
                @JsonSerialize(using=ToStringSerializer.class) long inputPrice,
                @JsonSerialize(using=ToStringSerializer.class) long outputPrice,
                @JsonSerialize(using=ToStringSerializer.class) Long cachedInputPrice, LocalDateTime updatedAt) { }
}
