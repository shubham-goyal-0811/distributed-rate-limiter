-- Sliding window counter: atomic check-and-consume.
--
-- KEYS[1]  state key (a hash), e.g. rl:{route:client}:swc
--            field w    = number of the current fixed window (since the epoch)
--            field cur  = requests admitted in window w
--            field prev = requests admitted in window w - 1
-- ARGV[1]  limit       integer, requests allowed in any window of period_ms
-- ARGV[2]  period_ms   integer, window length in ms
-- ARGV[3]  requested   integer, cost of this request (normally 1)
--
-- Returns {allowed, remaining, retry_after_ms, reset_ms}; reset is when the estimate
-- reaches zero.
--
-- Idea: approximate a rolling window with two fixed-window counts. The rolling window
-- [now - period, now] covers all of the current window so far plus the tail end of the
-- previous one. We don't know when inside the previous window its requests happened, so
-- we assume they were spread evenly and count the overlapping fraction:
--
--     estimate = prev * (time of the previous window still inside the rolling window / period)
--              + cur
--
--   e.g. limit 100/min, 15 s into the current minute, prev = 80, cur = 30:
--        estimate = 80 * 45/60 + 30 = 90   -> 10 more allowed
--
-- O(1) memory like fixed window, with no 2x boundary burst. The price is accuracy: if the
-- previous window's requests were bunched at its end, the estimate is too low (admits a
-- little too much); bunched at its start, too high (admits a little too little).

local key       = KEYS[1]
local limit     = tonumber(ARGV[1])
local period_ms = tonumber(ARGV[2])
local requested = tonumber(ARGV[3])

-- Redis' clock in whole milliseconds.
local time   = redis.call('TIME')
local now_ms = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)

local window  = math.floor(now_ms / period_ms)
local elapsed = now_ms - window * period_ms -- ms into the current window

-- Load the counts and shift them to the current window:
--   stored window == current   -> use as is
--   stored window == previous  -> its count becomes `prev`, current starts at 0
--   anything older (or none)   -> both 0
local state = redis.call('HMGET', key, 'w', 'cur', 'prev')
local w     = tonumber(state[1])
local cur, prev = 0, 0
if w == window then
  cur  = tonumber(state[2]) or 0
  prev = tonumber(state[3]) or 0
elseif w == window - 1 then
  prev = tonumber(state[2]) or 0
end

local weight   = (period_ms - elapsed) / period_ms
local estimate = prev * weight + cur

local allowed = 0
if estimate + requested <= limit then
  cur      = cur + requested
  estimate = estimate + requested
  allowed  = 1
  redis.call('HSET', key, 'w', window, 'cur', cur, 'prev', prev)
  -- `cur` still matters through the whole next window (as `prev`), then never again.
  redis.call('PEXPIRE', key, (period_ms - elapsed) + period_ms)
end
-- Rejected: nothing to write. The shift above is recomputed from `w` on every call.

-- When will `requested` fit, if nothing else is admitted meanwhile?
local retry_after_ms = 0
if allowed == 0 then
  if cur + requested <= limit and prev > 0 then
    -- Room appears later in this window, as the previous window's weight fades:
    -- solve prev * (period - elapsed - t) / period + cur + requested <= limit for t.
    retry_after_ms = (period_ms - elapsed) - (limit - cur - requested) * period_ms / prev
  else
    -- The current window alone is too full: wait for the next window, where `cur`
    -- becomes the fading `prev`: solve cur * (period - t) / period + requested <= limit.
    retry_after_ms = (period_ms - elapsed)
    if cur > 0 then
      retry_after_ms = retry_after_ms + math.max(0, period_ms - (limit - requested) * period_ms / cur)
    end
  end
  retry_after_ms = math.ceil(math.max(0, retry_after_ms))
end

-- Full quota is back once both counts have faded out.
local reset_ms = 0
if cur > 0 then
  reset_ms = (period_ms - elapsed) + period_ms
elseif prev > 0 then
  reset_ms = period_ms - elapsed
end

-- Redis would truncate the fractional estimate; floor explicitly (never over-promise).
return { allowed, math.max(0, math.floor(limit - estimate)), retry_after_ms, reset_ms }
