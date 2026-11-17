local token = ARGV[1]
local deadline = tonumber(ARGV[2])
local mode = #ARGV == 2 * #KEYS + 1 and ARGV[#ARGV]
local repair = mode == 'REPAIR' or mode == 'VERIFY'
if not token or not string.match(token, '^[0-9a-f%-]+$') or #token ~= 36 or not deadline
   or #KEYS < 2 or #KEYS > 16 or (not repair and #ARGV ~= 2 * #KEYS) then
    return redis.error_reply('invalid hold arguments')
end

local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
if not repair then
    if deadline <= now then return 'EXPIRED' end
    local marker = redis.call('GET', KEYS[1])
    if marker == 'RELEASED' then return 'EXPIRED' end
    if marker == 'HELD' then return 'HELD' end
    if marker then return redis.error_reply('invalid attempt marker') end
end

for i = 2, #KEYS do
    local start = tonumber(ARGV[2 * i - 1])
    local finish = tonumber(ARGV[2 * i])
    local keyType = redis.call('TYPE', KEYS[i]).ok
    if not start or not finish or start >= finish or finish - start > 86400000
       or (keyType ~= 'none' and keyType ~= 'zset') then
        return redis.error_reply('invalid hold interval or key type')
    end
end

for i = 2, #KEYS do
    local start = tonumber(ARGV[2 * i - 1])
    local members = redis.call('ZRANGEBYSCORE', KEYS[i], '-inf', '(' .. ARGV[2 * i])
    for _, member in ipairs(members) do
        local owner, ending = string.match(member, '^([0-9a-f%-]+):(%d+)$')
        if not owner or not ending then return redis.error_reply('invalid hold member') end
        if owner ~= token and tonumber(ending) > start then return 'CONFLICT' end
    end
end

if mode == 'VERIFY' then
    for i = 2, #KEYS do
        if tonumber(ARGV[2 * i]) + 86400000 > now then
            local score = redis.call('ZSCORE', KEYS[i], token .. ':' .. ARGV[2 * i])
            if tonumber(score) ~= tonumber(ARGV[2 * i - 1]) then return 'MISSING' end
        end
    end
    return 'VERIFIED'
end

local writes = 0
for i = 2, #KEYS do
    local cleanupAt = tonumber(ARGV[2 * i]) + 86400000
    if cleanupAt > now then
        writes = writes + redis.call('ZADD', KEYS[i], ARGV[2 * i - 1], token .. ':' .. ARGV[2 * i])
        redis.call('PEXPIREAT', KEYS[i], cleanupAt, 'NX')
        redis.call('PEXPIREAT', KEYS[i], cleanupAt, 'GT')
    end
end
if repair then return writes > 0 and 'RESTORED' or 'UNCHANGED' end
redis.call('SET', KEYS[1], 'HELD', 'PXAT', ARGV[2])
return 'HELD'
