package dev.daemon.gateway.auth;

import java.time.LocalDateTime;
import java.util.Arrays;

public record TokenPrincipal(long tokenId, long userId, long deptId, long deptAccountId, long userAccountId,
                             Long tokenAccountId, String groupName, String models, LocalDateTime expiresAt,
                             int tokenStatus, int userStatus, int deptStatus, int rpmLimit, int tpmLimit,
                             long authVersion) {
    public TokenPrincipal(long tokenId, long userId, long deptId, long deptAccountId, long userAccountId,
                          Long tokenAccountId, String groupName, String models, LocalDateTime expiresAt,
                          int tokenStatus, int userStatus, int deptStatus, int rpmLimit, int tpmLimit) {
        this(tokenId, userId, deptId, deptAccountId, userAccountId, tokenAccountId, groupName, models, expiresAt,
                tokenStatus, userStatus, deptStatus, rpmLimit, tpmLimit, 1L);
    }

    public boolean allows(String model) {
        return models == null || Arrays.stream(models.split(",")).map(String::trim).anyMatch(model::equals);
    }
}
