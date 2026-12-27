-- Reserves tokens for one call. Redis runs a script without interleaving others, so two workers can never both
-- take the last of the budget.
-- KEYS: 1 meta {sum, open_at}   2 expiry (sorted set: reservation -> time it stops counting)   3 amounts (hash)
-- ARGV: 1 reservation id   2 tokens   3 limit   4 window ms   5 longest possible call ms
-- Returns 0 if reserved, -1 if it can never fit, otherwise how many ms to wait before trying again.
local id, tokens, limit = ARGV[1], tonumber(ARGV[2]), tonumber(ARGV[3])
local window, max_call = tonumber(ARGV[4]), tonumber(ARGV[5])
local time = redis.call('TIME') -- one clock for all workers
local now = time[1] * 1000 + math.floor(time[2] / 1000)

if tokens > limit then return -1 end

-- No data: first start, or Redis lost it. Earlier calls may still count at the provider, so wait until none can.
local open_at = tonumber(redis.call('HGET', KEYS[1], 'open_at'))
if not open_at then
  open_at = now + max_call + window
  redis.call('HSET', KEYS[1], 'open_at', open_at, 'sum', 0)
end
if now < open_at then return open_at - now end

for _, old in ipairs(redis.call('ZRANGEBYSCORE', KEYS[2], '-inf', now)) do
  redis.call('HINCRBY', KEYS[1], 'sum', -tonumber(redis.call('HGET', KEYS[3], old)))
  redis.call('HDEL', KEYS[3], old)
  redis.call('ZREM', KEYS[2], old)
end

-- Repeated after a lost reply: already reserved, so do not charge twice.
if redis.call('HEXISTS', KEYS[3], id) == 1 then return 0 end

local excess = tonumber(redis.call('HGET', KEYS[1], 'sum')) + tokens - limit
if excess <= 0 then
  redis.call('HSET', KEYS[3], id, tokens)
  redis.call('ZADD', KEYS[2], now + max_call + window, id)
  redis.call('HINCRBY', KEYS[1], 'sum', tokens)
  return 0
end

-- Wait until enough of the oldest reservations have expired. Settling may free room sooner.
local wait = 1
local oldest = redis.call('ZRANGE', KEYS[2], 0, 99, 'WITHSCORES')
for i = 1, #oldest, 2 do
  wait = tonumber(oldest[i + 1]) - now
  excess = excess - tonumber(redis.call('HGET', KEYS[3], oldest[i]))
  if excess <= 0 then break end
end
return math.max(1, math.ceil(wait))
