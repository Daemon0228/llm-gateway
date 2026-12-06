package dev.daemon.gateway.admin;

import dev.daemon.gateway.auth.AdminPrincipal;
import dev.daemon.gateway.auth.JwtService;
import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.mapper.AdminUserMapper;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AuthController {
    private final AdminUserMapper users;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwt;

    public AuthController(AdminUserMapper users, PasswordEncoder passwordEncoder, JwtService jwt) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.jwt = jwt;
    }

    @PostMapping("/api/auth/login")
    public LoginResponse login(@RequestBody LoginRequest request) {
        if (request == null || request.username() == null || request.username().isBlank()
                || request.password() == null || request.password().isEmpty()) {
            throw new GatewayException(400, "invalid_request", "Username and password are required");
        }
        var user = users.findByUsername(request.username().trim());
        if (user == null || user.userStatus() != 1 || user.deptStatus() != 1
                || !passwordEncoder.matches(request.password(), user.passwordHash())) {
            throw new GatewayException(401, "invalid_credentials", "Invalid username or password");
        }
        var principal = new AdminPrincipal(user.id(), user.username(), user.role(), user.deptId());
        String token = jwt.issue(principal);
        return new LoginResponse(token, jwt.ttlSeconds(),
                new UserSummary(user.id(), user.username(), user.role(), user.deptId()));
    }

    public record LoginRequest(String username, String password) { }
    public record UserSummary(long id, String username, int role, long deptId) { }
    public record LoginResponse(String token, long expiresIn, UserSummary user) { }
}
