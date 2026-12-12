-- Return zero on admission, or milliseconds until both dimensions can admit the request.
-- Redis time makes clients with different clocks share one window.
local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
local window = 60000
local cutoff = now - window
local rpmKey, tpmKey = KEYS[1], KEYS[2]
local rpmLimit, tpmLimit = tonumber(ARGV[1]), tonumber(ARGV[2])
local tokens, requestId = tonumber(ARGV[3]), ARGV[4]
local rpmWait, tpmWait = 0, 0

if rpmLimit > 0 then
    redis.call('ZREMRANGEBYSCORE', rpmKey, '-inf', cutoff)
    local count = redis.call('ZCARD', rpmKey)
    if count >= rpmLimit then
        local index = count - rpmLimit
        local entry = redis.call('ZRANGE', rpmKey, index, index, 'WITHSCORES')
        rpmWait = tonumber(entry[2]) + window - now
    end
end

if tpmLimit > 0 then
    redis.call('ZREMRANGEBYSCORE', tpmKey, '-inf', cutoff)
    if tokens > tpmLimit then
        -- No prior request can expire enough to admit this payload; negative marks TPM rejection.
        return -window
    end
    local entries = redis.call('ZRANGE', tpmKey, 0, -1, 'WITHSCORES')
    local excess = tokens - tpmLimit
    for i = 1, #entries, 2 do
        excess = excess + tonumber(string.match(entries[i], ':(%d+)$'))
    end
    -- The oldest entry alone may not free enough tokens.
    if excess > 0 then
        for i = 1, #entries, 2 do
            excess = excess - tonumber(string.match(entries[i], ':(%d+)$'))
            if excess <= 0 then
                tpmWait = tonumber(entries[i + 1]) + window - now
                break
            end
        end
    end
end

local wait = math.max(rpmWait, tpmWait)
if wait > 0 then
    if tpmWait > rpmWait then
        return -wait
    end
    return wait
end

-- Both checks must pass before either quota is consumed.
if rpmLimit > 0 then
    redis.call('ZADD', rpmKey, now, requestId)
    redis.call('PEXPIRE', rpmKey, window)
end
if tpmLimit > 0 then
    redis.call('ZADD', tpmKey, now, requestId .. ':' .. ARGV[3])
    redis.call('PEXPIRE', tpmKey, window)
end
return 0
