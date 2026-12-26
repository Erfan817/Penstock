package io.penstock.governance.ratelimit;

/** Single source of the Lua script, embedded to keep data-plane modules free of file IO. */
final class RateLimitScript {
    private RateLimitScript() { }

    static final String SOURCE = """
            -- Bounded conservative 60-second rolling window. No financial state is stored here.
            local function integer(text)
                if not text or #text > 13 or not string.match(text, '^%d+$') then return nil end
                local value = tonumber(text)
                if not value or value > 1000000000000 then return nil end
                return value
            end
            if #KEYS ~= 1 or #ARGV ~= 2 then return redis.error_reply('RATE_INVALID') end
            local limit = integer(ARGV[1])
            local amount = integer(ARGV[2])
            if not limit or not amount or amount < 1 then return redis.error_reply('RATE_INVALID') end
            local time = redis.call('TIME')
            local now = tonumber(time[1])
            if redis.call('HLEN', KEYS[1]) > 61 then return redis.error_reply('RATE_STATE') end
            local entries = redis.call('HGETALL', KEYS[1])
            local active = {}
            local expired = {}
            local total = 0
            for i = 1, #entries, 2 do
                local second = integer(entries[i])
                local count = integer(entries[i + 1])
                if not second or tostring(second) ~= entries[i] or second > now or not count or count < 1
                        or tostring(count) ~= entries[i + 1] then
                    return redis.error_reply('RATE_STATE')
                end
                if second + 61 > now then
                    total = total + count
                    if total > 1000000000000 then return redis.error_reply('RATE_STATE') end
                    table.insert(active, {second, count})
                else table.insert(expired, entries[i]) end
            end
            if amount > limit or total > limit - amount then
                local retry = 61
                if amount <= limit then
                    table.sort(active, function(a, b) return a[1] < b[1] end)
                    local remaining = total
                    for _, bucket in ipairs(active) do
                        remaining = remaining - bucket[2]
                        if remaining <= limit - amount then
                            retry = bucket[1] + 61 - now
                            break
                        end
                    end
                end
                return {0, retry}
            end
            -- Validate all state before mutation, avoiding partial resets on corruption.
            for _, field in ipairs(expired) do redis.call('HDEL', KEYS[1], field) end
            redis.call('HINCRBY', KEYS[1], time[1], amount)
            redis.call('EXPIRE', KEYS[1], 120)
            return {1, 0}
            """;
}
