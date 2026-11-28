-- After a booking is CONFIRMED, keep its seat locks forever (SET without PX drops the TTL).
-- Later attempts on a sold seat are then rejected by Redis in microseconds instead of
-- reaching Postgres. If the key expired meanwhile (and nobody else took it), recreate it.
-- KEYS = lock keys, ARGV[1] = owner. Returns how many seats were marked.
local marked = 0
for _, key in ipairs(KEYS) do
    local current = redis.call('GET', key)
    if current == false or current == ARGV[1] then
        redis.call('SET', key, ARGV[1])
        marked = marked + 1
    end
end
return marked
