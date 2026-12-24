local time = redis.call('TIME')
local cutoff = time[1] * 1000 + math.floor(time[2] / 1000) - tonumber(ARGV[1])
local result = {}
for i = 2, #ARGV do
    local rider = ARGV[i]
    local heartbeat = redis.call('ZSCORE', KEYS[2], rider)
    if heartbeat and tonumber(heartbeat) > cutoff then
        local position = redis.call('GEOPOS', KEYS[1], rider)[1]
        if position then
            result[#result + 1] = {rider, position[2], position[1], heartbeat}
        end
    end
end
return result
