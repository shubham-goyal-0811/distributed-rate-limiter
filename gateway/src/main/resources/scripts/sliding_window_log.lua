-- Sliding window log: atomic check-and-consume.
--
-- KEYS[1]  state key (a sorted set), e.g. rl:{route:client}:swl
--            one member per admitted request; score = admission time in microseconds
-- ARGV[1]  limit       integer, requests allowed in any window of period_ms
-- ARGV[2]  period_ms   integer, window length in ms
-- ARGV[3]  requested   integer, cost of this request (normally 1)
--
-- Returns {allowed, remaining, retry_after_ms, reset_ms}; reset is when the log is empty.
--
-- Exact: at every instant, at most `limit` requests were admitted in the preceding
-- period_ms, with no boundary burst. The cost is memory: up to `limit` entries per caller
-- (a 1000/min caller keeps up to 1000 timestamps), and each call trims old entries.
-- Prefer it for small, strict limits (logins, payments); use the sliding window counter
-- for large limits.

local key       = KEYS[1]
local limit     = tonumber(ARGV[1])
local period_ms = tonumber(ARGV[2])
local requested = tonumber(ARGV[3])

-- Redis' clock in whole microseconds (about 1.7e15, exact in a Lua double up to 2^53).
local time      = redis.call('TIME')
local now_us    = tonumber(time[1]) * 1000000 + tonumber(time[2])
local window_us = period_ms * 1000

-- 1. Forget requests that have left the window: score <= now - window.
--    (Numbers are passed to redis.call as-is; Redis formats them with full precision.
--    Building strings with Lua's .. would round large numbers to 14 digits.)
redis.call('ZREMRANGEBYSCORE', key, '-inf', now_us - window_us)

-- 2. How many requests are still inside the window?
local count = redis.call('ZCARD', key)

local allowed = 0
if count + requested <= limit then
  -- 3. Log this request. Members must be unique, or ZADD would just update an existing
  --    entry and the request would not be counted. Build the member from TIME's own
  --    digit strings (exact) plus the position in the log: two requests in the same
  --    microsecond still get different positions.
  local stamp = time[1] .. string.format('%06d', tonumber(time[2]))
  for i = 1, requested do
    redis.call('ZADD', key, now_us, stamp .. '-' .. (count + i))
  end
  count   = count + requested
  allowed = 1
  -- The newest entry leaves the window after period_ms; after that the key is empty.
  redis.call('PEXPIRE', key, period_ms)
end
-- Rejected requests are not logged: they were not admitted, so they must not count.

-- When can the caller try again? When enough of the oldest entries have left the window
-- to make room for `requested`. With requested = 1 that is the oldest entry (index 0).
local retry_after_ms = 0
if allowed == 0 then
  local idx    = count + requested - limit - 1
  local oldest = redis.call('ZRANGE', key, idx, idx, 'WITHSCORES') -- {member, score}
  retry_after_ms = math.ceil((tonumber(oldest[2]) + window_us - now_us) / 1000)
end

-- Full quota is back when the newest entry leaves the window.
local reset_ms = 0
if count > 0 then
  local newest = redis.call('ZRANGE', key, -1, -1, 'WITHSCORES')
  reset_ms = math.ceil((tonumber(newest[2]) + window_us - now_us) / 1000)
end

return { allowed, limit - count, retry_after_ms, reset_ms }
