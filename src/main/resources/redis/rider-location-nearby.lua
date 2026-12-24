local time = redis.call('TIME')
local cutoff = time[1] * 1000 + math.floor(time[2] / 1000) - tonumber(ARGV[1])
local candidates = redis.call('GEOSEARCH', KEYS[1], 'FROMLONLAT', ARGV[2], ARGV[3],
    'BYRADIUS', ARGV[4], 'm', 'ASC', 'WITHDIST')
local online = {}
for _, candidate in ipairs(candidates) do
    local heartbeat = redis.call('ZSCORE', KEYS[2], candidate[1])
    if heartbeat and tonumber(heartbeat) > cutoff then
        online[#online + 1] = {candidate[1], candidate[2], heartbeat}
    end
end
return online
