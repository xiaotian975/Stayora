local token = ARGV[1]
local deadline = tonumber(ARGV[2])
if not token or not string.match(token, '^[0-9a-f%-]+$') or #token ~= 36 or not deadline
   or #KEYS < 2 or #KEYS > 16 or #ARGV ~= 2 * #KEYS then
    return redis.error_reply('invalid release arguments')
end

for i = 2, #KEYS do
    local keyType = redis.call('TYPE', KEYS[i]).ok
    local start = tonumber(ARGV[2 * i - 1])
    local finish = tonumber(ARGV[2 * i])
    if (keyType ~= 'none' and keyType ~= 'zset') or not start or not finish or start >= finish then
        return redis.error_reply('invalid release interval or key type')
    end
end

local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
if deadline > now then
    redis.call('SET', KEYS[1], 'RELEASED', 'PXAT', ARGV[2])
end
for i = 2, #KEYS do
    redis.call('ZREM', KEYS[i], token .. ':' .. ARGV[2 * i])
end
return 'RELEASED'
