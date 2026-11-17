-- The caller holds the matching MySQL activity row lock throughout this operation.
local version = ARGV[1]
local quantity = tonumber(ARGV[2])
local token = ARGV[3]
if not quantity or quantity < 0 then
    return redis.error_reply('invalid available stock')
end
if token == '' then
    redis.call('DEL', KEYS[1])
    redis.call('HSET', KEYS[1], 'version', version, 'available', quantity)
    return quantity
end
if quantity == 0 then
    redis.call('HSET', KEYS[1], 'version', version, 'available', 0)
    redis.call('HDEL', KEYS[1], 'token')
    return 0
end
if redis.call('HGET', KEYS[1], 'version') == version
        and redis.call('HGET', KEYS[1], 'token') == token
        and redis.call('HGET', KEYS[1], 'available') == tostring(quantity - 1) then
    return 1
end
-- A token from a prior transaction is either committed or orphaned.
-- The locked database balance accounts for every committed draw.
redis.call('HSET', KEYS[1], 'version', version, 'available', quantity - 1, 'token', token)
return 1
