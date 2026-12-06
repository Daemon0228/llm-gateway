package dev.daemon.gateway.auth;

import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.config.OpenAiErrors;
import dev.daemon.gateway.mapper.AdminUserMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

public class JwtAuthenticationFilter extends OncePerRequestFilter {
    private final JwtService jwt;
    private final AdminUserMapper users;
    private final OpenAiErrors errors;

    public JwtAuthenticationFilter(JwtService jwt, AdminUserMapper users, OpenAiErrors errors) {
        this.jwt = jwt;
        this.users = users;
        this.errors = errors;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getServletPath();
        return !path.startsWith("/api/") || path.equals("/api/auth/login");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            long userId = jwt.verifyUserId(request.getHeader("Authorization"));
            // 每次管理请求按主键复核状态和角色，保证禁用账号或调整权限后立即生效。
            var user = users.findById(userId);
            if (user == null || user.userStatus() != 1 || user.deptStatus() != 1) {
                throw new GatewayException(401, "invalid_token", "User account is disabled or missing");
            }
            var principal = new AdminPrincipal(user.id(), user.username(), user.role(), user.deptId());
            var authentication = new UsernamePasswordAuthenticationToken(
                    principal, null, List.of(new SimpleGrantedAuthority(roleName(user.role()))));
            SecurityContextHolder.getContext().setAuthentication(authentication);
            chain.doFilter(request, response);
        } catch (GatewayException error) {
            errors.write(response, response.getOutputStream(), error);
        } catch (DataAccessException unavailable) {
            errors.write(response, response.getOutputStream(),
                    new GatewayException(503, "database_unavailable", "Authentication database is unavailable"));
        }
    }

    private static String roleName(int role) {
        return switch (role) {
            case 10 -> "ROLE_ADMIN";
            case 5 -> "ROLE_DEPT_LEADER";
            default -> "ROLE_USER";
        };
    }
}
