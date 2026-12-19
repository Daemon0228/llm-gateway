package dev.daemon.gateway.mapper;

import dev.daemon.gateway.auth.TokenPrincipal;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface TokenMapper {
    String PRINCIPAL = """
            SELECT t.id AS token_id, u.id AS user_id, d.id AS dept_id,
                   d.account_id AS dept_account_id, u.account_id AS user_account_id,
                   t.account_id AS token_account_id, u.group_name, t.models, t.expires_at,
                   t.status AS token_status, u.status AS user_status, d.status AS dept_status,
                   t.rpm_limit, t.tpm_limit, t.auth_version
              FROM tokens t JOIN users u ON u.id = t.user_id JOIN departments d ON d.id = u.dept_id
            """;

    @Select(PRINCIPAL + " WHERE t.id = #{token} AND t.user_id = #{user}")
    TokenPrincipal findForBatch(long token, long user);

    @Select(PRINCIPAL + " WHERE t.key_hash = #{keyHash}")
    TokenPrincipal findByHash(String keyHash);
}
