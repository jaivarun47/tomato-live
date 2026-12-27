-- KEYS: GEO index, heartbeat ZSET, optional last-known key.
-- ARGV: timeout ms, batch limit, optional rider/lng/lat/retention ms.
-- A fourth key fences simulation writes even if an earlier client call timed out.
if KEYS[4] and redis.call('GET', KEYS[4]) ~= 'open' then
    return 0
end

local geo_type = redis.call('TYPE', KEYS[1]).ok
local heartbeat_type = redis.call('TYPE', KEYS[2]).ok
if (geo_type ~= 'none' and geo_type ~= 'zset') or (heartbeat_type ~= 'none' and heartbeat_type ~= 'zset') then
    return redis.error_reply('Invalid rider location key type')
end

-- If one whole key was lost, the remaining key cannot establish presence on its own.
if geo_type == 'none' then
    redis.call('UNLINK', KEYS[2])
elseif heartbeat_type == 'none' then
    redis.call('UNLINK', KEYS[1])
end

local time = redis.call('TIME')
local now = time[1] * 1000 + math.floor(time[2] / 1000)
local stale = redis.call('ZRANGEBYSCORE', KEYS[2], '-inf', now - tonumber(ARGV[1]), 'LIMIT', 0, ARGV[2])
if #stale > 0 then
    redis.call('ZREM', KEYS[1], unpack(stale))
    redis.call('ZREM', KEYS[2], unpack(stale))
end

local rider = ARGV[3]
if not rider then
    return #stale
end

-- Lua isolates writes but does not roll back on error. Publish freshness last,
-- leaving an expired, cleanable member if a write fails partway through.
redis.call('ZADD', KEYS[2], 0, rider)
redis.call('GEOADD', KEYS[1], ARGV[4], ARGV[5], rider)
local position = redis.call('GEOPOS', KEYS[1], rider)[1]
redis.call('SET', KEYS[3], now .. '|' .. position[2] .. '|' .. position[1], 'PX', ARGV[6])
redis.call('ZADD', KEYS[2], now, rider)
-- Only demo pools expire as a whole after their last write. Keep legacy key behaviour.
if ARGV[7] and ARGV[7] ~= '' then
    redis.call('PEXPIRE', KEYS[1], ARGV[7])
    redis.call('PEXPIRE', KEYS[2], ARGV[7])
end
return 1
