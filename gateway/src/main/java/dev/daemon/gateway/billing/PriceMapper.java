package dev.daemon.gateway.billing;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface PriceMapper {
    @Select("SELECT input_price,output_price,cached_input_price FROM model_prices WHERE model=#{model}")
    ModelPrice find(String model);
}
