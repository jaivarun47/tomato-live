local heartbeat = redis.call('ZSCORE', KEYS[2], ARGV[2])
if not heartbeat then
    return {}
end

local time = redis.call('TIME')
local cutoff = time[1] * 1000 + math.floor(time[2] / 1000) - tonumber(ARGV[1])
if tonumber(heartbeat) <= cutoff then
    return {}
end

local position = redis.call('GEOPOS', KEYS[1], ARGV[2])[1]
if not position then
    return {}
end
return {position[2], position[1], heartbeat}
