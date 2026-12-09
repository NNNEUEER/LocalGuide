redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
redis.call('PEXPIRE', KEYS[3], ARGV[2])
return redis.call('PEXPIRE', KEYS[2], ARGV[2])
