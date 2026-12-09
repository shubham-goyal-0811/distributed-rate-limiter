-- Token bucket: atomic check-and-consume.
--
-- KEYS[1]  bucket key (a hash), e.g. rl:{route:client}:tb
-- ARGV[1]  capacity            integer, max tokens the bucket can hold (= burst size = limit)
-- ARGV[2]  period_ms           integer, time to refill an empty bucket completely
-- ARGV[3]  requested           integer, tokens this request needs (normally 1)
--
-- Returns an array of 4 integers:
--   [1] allowed         1 if the tokens were consumed, 0 if rejected
--   [2] remaining       whole tokens left after this call (floor)
--   [3] retry_after_ms  ms until `requested` tokens will be available; 0 when allowed
--   [4] reset_ms        ms until the bucket is completely full again
--
-- Approach: lazy refill. Nothing adds tokens in the background; each call computes how
-- many tokens accrued since the previous call from the stored timestamp. Redis runs one
-- script at a time, so read-compute-write below is atomic without WATCH/MULTI.

local key       = KEYS[1]
local capacity  = tonumber(ARGV[1])
local period_ms = tonumber(ARGV[2])
local requested = tonumber(ARGV[3])

-- Refill speed in tokens per millisecond: a full bucket's worth every period.
-- e.g. 100 per 60000 ms = 0.001667 tokens/ms (one token every 600 ms).
local rate = capacity / period_ms

-- Redis server clock, never the caller's: all gateway instances share one time source,
-- so instance clock skew cannot mint extra tokens. TIME returns {seconds, microseconds}.
local time   = redis.call('TIME')
local now_ms = tonumber(time[1]) * 1000 + tonumber(time[2]) / 1000

-- HMGET returns false for missing fields; tonumber(false) is nil.
local state  = redis.call('HMGET', key, 'tokens', 'ts')
local tokens = tonumber(state[1])
local ts     = tonumber(state[2])

-- Missing key == full bucket (new client, or the key expired because it was idle).
if tokens == nil or ts == nil then
  tokens = capacity
  ts     = now_ms
end

-- Refill for the time elapsed, capped at capacity. Clamp elapsed at 0: after a failover
-- the new primary's clock may be slightly behind, and a negative refill would steal tokens.
local elapsed_ms = math.max(0, now_ms - ts)
tokens = math.min(capacity, tokens + elapsed_ms * rate)

local allowed        = 0
local retry_after_ms = 0
if tokens >= requested then
  tokens  = tokens - requested
  allowed = 1
else
  -- Rejected: consume nothing; report when enough tokens will exist.
  retry_after_ms = math.ceil((requested - tokens) / rate)
end

local reset_ms = math.ceil((capacity - tokens) / rate)

-- Persist the refilled balance and its timestamp (also on reject, which is equivalent:
-- the refill up to `now` is already accounted for). Tokens stay fractional: at
-- 100/min a token accrues every 600 ms, and rounding would lose or invent capacity.
redis.call('HSET', key, 'tokens', tokens, 'ts', now_ms)

-- Once the bucket would be full, the key carries no information (see "missing key"
-- above), so let it expire then. PEXPIRE takes ms; must be >= 1.
redis.call('PEXPIRE', key, math.max(1, reset_ms))

-- Redis converts Lua numbers to integers by truncation; round explicitly instead.
return { allowed, math.floor(tokens), retry_after_ms, reset_ms }
