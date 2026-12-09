if redis.call('GET', KEYS[1]) ~= ARGV[1] then
    return 0
end

local ttl = ARGV[3]
redis.call('PEXPIRE', KEYS[1], ttl)
redis.call('SET', KEYS[2], ARGV[2], 'PX', ttl)
redis.call('PEXPIRE', KEYS[3], ttl)
return 1
