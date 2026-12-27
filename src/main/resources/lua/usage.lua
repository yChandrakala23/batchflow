-- Returns the tokens that count towards the limit now, or -1 while waiting after Redis started empty.
-- KEYS: as in reserve.lua
local time = redis.call('TIME')
local now = time[1] * 1000 + math.floor(time[2] / 1000)
local open_at = tonumber(redis.call('HGET', KEYS[1], 'open_at'))
if not open_at then return 0 end
if now < open_at then return -1 end
local sum = tonumber(redis.call('HGET', KEYS[1], 'sum'))
for _, old in ipairs(redis.call('ZRANGEBYSCORE', KEYS[2], '-inf', now)) do
  sum = sum - tonumber(redis.call('HGET', KEYS[3], old)) -- expired, and removed by the next reservation
end
return sum
