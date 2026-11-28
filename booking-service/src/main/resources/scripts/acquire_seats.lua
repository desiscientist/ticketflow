-- All-or-nothing hold on several seats.
-- KEYS    = one lock key per seat, e.g. seat-lock:{42}:1001
-- ARGV[1] = owner (the booking id): only the owner may release or extend the lock
-- ARGV[2] = TTL in milliseconds: if we crash, Redis frees the seat by itself
--
-- Redis runs a script atomically (no other command runs in between), so "check every
-- seat, then take every seat" cannot interleave with another request. Taking the seats
-- one by one with separate SET NX calls could leave us holding seat 1 while seat 2 fails.
--
-- Returns the 1-based positions of the seats that are already taken (empty = success).
local taken = {}
for i, key in ipairs(KEYS) do
    if redis.call('EXISTS', key) == 1 then
        taken[#taken + 1] = i
    end
end
if #taken > 0 then
    return taken
end
for _, key in ipairs(KEYS) do
    redis.call('SET', key, ARGV[1], 'NX', 'PX', ARGV[2])
end
return taken
