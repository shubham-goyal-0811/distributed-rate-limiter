-- Fixed window counter: atomic check-and-consume.
--
-- KEYS[1]  state key (a hash), e.g. rl:{route:client}:fw
--            field w = which window the count belongs to (window number since the epoch)
--            field n = requests counted in that window
-- ARGV[1]  limit       integer, requests allowed per window
-- ARGV[2]  period_ms   integer, window length in ms
-- ARGV[3]  requested   integer, cost of this request (normally 1)
--
-- Returns {allowed, remaining, retry_after_ms, reset_ms}; reset is the end of the window.
--
-- Windows are aligned to the Unix epoch: with a 1-minute period every window starts at
-- hh:mm:00. Simple and cheap (one hash, two fields), but a client can spend `limit` just
-- before a boundary and `limit` again just after it: up to 2x limit in a short burst.
-- Aligning every client to the same boundaries also means everyone's quota resets at
-- the same instant, which can cause a synchronized burst of retries.

local key       = KEYS[1]
local limit     = tonumber(ARGV[1])
local period_ms = tonumber(ARGV[2])
local requested = tonumber(ARGV[3])

-- Redis' clock, whole milliseconds, so the window arithmetic below stays exact.
local time   = redis.call('TIME')
local now_ms = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)

-- Which window are we in, and how long until it ends?
-- e.g. period 60000, now = 125000 ms -> window 2 (120000..179999), reset in 55000 ms.
local window   = math.floor(now_ms / period_ms)
local reset_ms = (window + 1) * period_ms - now_ms

-- The stored count only counts if it belongs to the current window. A count from an
-- older window is stale and means 0. (Storing the window number in a field, instead of
-- putting it in the key name, keeps the key fixed: scripts must receive every key they
-- touch in KEYS, so Redis Cluster can route them, and must not invent key names.)
local state = redis.call('HMGET', key, 'w', 'n')
local count = 0
if tonumber(state[1]) == window then
  count = tonumber(state[2])
end

if count + requested <= limit then
  count = count + requested
  redis.call('HSET', key, 'w', window, 'n', count)
  -- The count is useless after the window ends, so expire the key then.
  redis.call('PEXPIRE', key, reset_ms)
  return { 1, limit - count, 0, reset_ms }
end

-- Rejected: nothing to write; the next chance is when the window ends.
return { 0, limit - count, reset_ms, reset_ms }
