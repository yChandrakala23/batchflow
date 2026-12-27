-- Replaces a reservation's estimate with the real token count, which counts for one more window from now.
-- With 0 tokens the reservation is removed: the call was never made.
-- KEYS: as in reserve.lua   ARGV: 1 reservation id   2 tokens really used   3 window ms
local id, tokens = ARGV[1], tonumber(ARGV[2])
local reserved = tonumber(redis.call('HGET', KEYS[3], id))
if not reserved then return 0 end -- already expired

redis.call('HINCRBY', KEYS[1], 'sum', tokens - reserved)
if tokens == 0 then
  redis.call('HDEL', KEYS[3], id)
  redis.call('ZREM', KEYS[2], id)
else
  local time = redis.call('TIME')
  redis.call('HSET', KEYS[3], id, tokens)
  redis.call('ZADD', KEYS[2], time[1] * 1000 + math.floor(time[2] / 1000) + tonumber(ARGV[3]), id)
end
return 1
