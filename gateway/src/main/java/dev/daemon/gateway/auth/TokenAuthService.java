package dev.daemon.gateway.auth;

import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.mapper.TokenMapper;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDateTime;

@Service
public class TokenAuthService {
    private final TokenMapper tokens;
    private final TokenCache cache;
    private final Clock clock;

    public TokenAuthService(TokenMapper tokens, TokenCache cache, Clock clock) {
        this.tokens = tokens;
        this.cache = cache;
        this.clock = clock;
    }

    public TokenPrincipal authenticate(String authorization) {
        if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            throw new GatewayException(401, "invalid_api_key", "A gateway API key is required");
        }
        String rawKey = authorization.substring(7).trim();
        if (!rawKey.startsWith("sk-") || rawKey.length() <= 3 || rawKey.chars().anyMatch(Character::isWhitespace)) {
            throw new GatewayException(401, "invalid_api_key", "The gateway API key is invalid");
        }
        String hash = TokenHash.sha256(rawKey);
        var cached = cache.get(hash);
        return cached == null ? cache.guard(hash, () -> authenticateHash(hash)) : validate(cached);
    }

    private TokenPrincipal authenticateHash(String hash) {
        TokenPrincipal principal = cache.get(hash);
        boolean fromDatabase = principal == null;
        if (fromDatabase) {
            principal = tokens.findByHash(hash);
        }
        principal = validate(principal);
        if (fromDatabase) {
            cache.put(hash, principal);
        }
        return principal;
    }

    public TokenPrincipal forBatch(long tokenId, long userId) {
        return validate(tokens.findForBatch(tokenId, userId));
    }

    private TokenPrincipal validate(TokenPrincipal principal) {
        if (principal == null || principal.tokenStatus() != 1 || principal.userStatus() != 1 || principal.deptStatus() != 1) {
            throw new GatewayException(401, "invalid_api_key", "The gateway API key is invalid or disabled");
        }
        if (principal.expiresAt() != null && !principal.expiresAt().isAfter(LocalDateTime.now(clock))) {
            throw new GatewayException(401, "expired_api_key", "The gateway API key has expired");
        }
        return principal;
    }
}
