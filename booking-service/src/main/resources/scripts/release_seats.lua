-- Compare-and-delete: remove each lock ONLY if we still own it.
-- A plain DEL is a classic bug: if our TTL already expired and another booking took the
-- seat, DEL would delete THEIR lock and let a third user in.
-- KEYS = lock keys, ARGV[1] = owner. Returns how many locks were released.
local released = 0
for _, key in ipairs(KEYS) do
    if redis.call('GET', key) == ARGV[1] then
        redis.call('DEL', key)
        released = released + 1
    end
end
return released
