-- Atomic dual-dimension sliding-window rate limiter (RPM + TPM)
-- KEYS[1] = rpm ZSET key
-- KEYS[2] = tpm ZSET key
-- ARGV[1] = nowMs
-- ARGV[2] = windowMs
-- ARGV[3] = rpmLimit
-- ARGV[4] = tpmLimit
-- ARGV[5] = estimatedTokens
-- ARGV[6] = uniqueMemberId

local rpmKey = KEYS[1]
local tpmKey = KEYS[2]
local nowMs = tonumber(ARGV[1])
local windowMs = tonumber(ARGV[2])
local rpmLimit = tonumber(ARGV[3])
local tpmLimit = tonumber(ARGV[4])
local estTokens = tonumber(ARGV[5])
local reqId = ARGV[6]

local cutoff = nowMs - windowMs

redis.call('ZREMRANGEBYSCORE', rpmKey, '-inf', cutoff)
redis.call('ZREMRANGEBYSCORE', tpmKey, '-inf', cutoff)

local currentRpm = tonumber(redis.call('ZCARD', rpmKey))

local tpmMembers = redis.call('ZRANGE', tpmKey, 0, -1)
local currentTpm = 0
for _, member in ipairs(tpmMembers) do
    local sep = string.find(member, ':', 1, true)
    if sep then
        local val = tonumber(string.sub(member, sep + 1))
        if val then
            currentTpm = currentTpm + val
        end
    end
end

local function calcRetryAfterSec(zkey)
    local oldest = redis.call('ZRANGE', zkey, 0, 0, 'WITHSCORES')
    if oldest and #oldest >= 2 then
        local oldestScore = tonumber(oldest[2])
        local waitMs = (oldestScore + windowMs) - nowMs
        if waitMs > 0 then
            return math.ceil(waitMs / 1000)
        end
    end
    return 1
end

if rpmLimit > 0 and (currentRpm + 1) > rpmLimit then
    return {0, currentRpm, currentTpm, calcRetryAfterSec(rpmKey), 1}
end

if tpmLimit > 0 and (currentTpm + estTokens) > tpmLimit then
    return {0, currentRpm, currentTpm, calcRetryAfterSec(tpmKey), 2}
end

redis.call('ZADD', rpmKey, nowMs, reqId)
redis.call('ZADD', tpmKey, nowMs, reqId .. ':' .. tostring(estTokens))
redis.call('PEXPIRE', rpmKey, windowMs + 1000)
redis.call('PEXPIRE', tpmKey, windowMs + 1000)

return {1, currentRpm + 1, currentTpm + estTokens, 0, 0}
