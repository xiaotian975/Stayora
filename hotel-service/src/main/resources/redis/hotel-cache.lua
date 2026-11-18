local mode = ARGV[1]
local prefix = 'stayora:hotel:'
local epochKey = prefix .. 'epoch'
local channel = prefix .. 'invalidation'
if mode == 'invalidate' then
    local seen = prefix .. 'event:' .. ARGV[2]
    if redis.call('EXISTS', seen) == 1 then
        return 0
    end
    for i = 4, #ARGV do
        redis.call('SET', prefix .. 'generation:' .. ARGV[i], ARGV[3])
        redis.call('PUBLISH', channel, ARGV[i])
    end
    redis.call('SET', seen, '1', 'EX', 86400)
    return 1
end

local scope, id = ARGV[2], ARGV[3]
local generationKey = prefix .. 'generation:' .. scope
if mode == 'read' then
    redis.call('SET', epochKey, ARGV[4], 'NX')
    redis.call('SET', generationKey, ARGV[4], 'NX')
end
local epoch = redis.call('GET', epochKey)
local generation = redis.call('GET', generationKey)
if not epoch or not generation then
    return 0
end
local stamp = epoch .. ':' .. generation
local key = prefix .. 'value:' .. scope .. ':' .. id .. ':' .. stamp
local lock = prefix .. 'lock:' .. scope .. ':' .. id .. ':' .. stamp
if mode == 'read' then
    return {stamp, redis.call('GET', key) or false, redis.call('PTTL', key)}
end
if stamp ~= ARGV[4] then
    return 0
end
if mode == 'lock' then
    if redis.call('EXISTS', key) == 1 then
        return 0
    end
    return redis.call('SET', lock, ARGV[5], 'NX', 'PX', 6000) and 1 or 0
end
if redis.call('GET', lock) ~= ARGV[5] then
    return 0
end
if mode == 'fill' then
    redis.call('SET', key, ARGV[6], 'PX', ARGV[7])
elseif mode ~= 'unlock' then
    return redis.error_reply('unknown cache operation')
end
redis.call('DEL', lock)
return 1
