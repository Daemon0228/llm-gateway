package dev.daemon.gateway.billing;

import dev.daemon.gateway.auth.TokenPrincipal;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface BillingMapper {
    @Insert("""
            INSERT INTO billing_records(request_id,user_id,dept_id,token_id,model,pre_charged,status)
            VALUES(#{requestId},#{principal.userId},#{principal.deptId},#{principal.tokenId},#{model},#{pre},1)
            """)
    void pending(String requestId, TokenPrincipal principal, String model, long pre);

    @Update("""
            UPDATE billing_records SET status=#{status}, actual_cost=#{cost}, settled_at=NOW(3)
             WHERE request_id=#{requestId} AND status=1
            """)
    int finish(String requestId, int status, long cost);

    @Select("SELECT pre_charged FROM billing_records WHERE request_id=#{requestId}")
    long preCharged(String requestId);

    @Select("SELECT COUNT(*) FROM billing_records WHERE status=1")
    long countPending();

    @Select("""
            SELECT request_id FROM billing_records
             WHERE status=1 AND created_at < NOW(3) - INTERVAL 10 MINUTE
               AND request_id > #{after}
             ORDER BY request_id LIMIT 200
            """)
    List<String> stale(String after);
}
