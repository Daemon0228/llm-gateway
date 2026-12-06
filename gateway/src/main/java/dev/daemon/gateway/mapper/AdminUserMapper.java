package dev.daemon.gateway.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface AdminUserMapper {
    @Select("""
            SELECT u.id, u.username, u.password_hash, u.role, u.dept_id, u.account_id,
                   u.status AS user_status, d.status AS dept_status
              FROM users u
              JOIN departments d ON d.id = u.dept_id
             WHERE u.username = #{username}
            """)
    UserRecord findByUsername(String username);

    @Select("""
            SELECT u.id, u.username, u.password_hash, u.role, u.dept_id, u.account_id,
                   u.status AS user_status, d.status AS dept_status
              FROM users u
              JOIN departments d ON d.id = u.dept_id
             WHERE u.id = #{id}
            """)
    UserRecord findById(long id);

    record UserRecord(
            long id,
            String username,
            String passwordHash,
            int role,
            long deptId,
            long accountId,
            int userStatus,
            int deptStatus
    ) { }
}
