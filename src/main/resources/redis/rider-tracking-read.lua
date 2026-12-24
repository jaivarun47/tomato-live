-- KEYS: GEO index, heartbeat ZSET, then last-known keys in rider order.
-- ARGV: heartbeat timeout ms followed by rider IDs in the same order.
local time = redis.call('TIME')
local cutoff = time[1] * 1000 + math.floor(time[2] / 1000) - tonumber(ARGV[1])
local result = {}
for i = 2, #ARGV do
    local rider = ARGV[i]
    local position
    local heartbeat = redis.call('ZSCORE', KEYS[2], rider)
    if heartbeat and tonumber(heartbeat) > cutoff then
        position = redis.call('GEOPOS', KEYS[1], rider)[1]
    end
    if position then
        -- This also supports a fresh pre-upgrade ping with no retained record yet.
        result[#result + 1] = {rider, 1, position[2], position[1], heartbeat}
    else
        local saved = redis.call('GET', KEYS[i + 1])
        if saved then
            local recorded_at, lat, lng = string.match(saved, '^([^|]+)|([^|]+)|([^|]+)$')
            result[#result + 1] = {rider, 0, lat, lng, recorded_at}
        end
    end
end
return result
