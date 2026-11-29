-- Spreads requests over FUNCS functions (fn-0 .. fn-N), so per-function locks rarely meet and
-- any contention left is on what all functions share.
local funcs = tonumber(os.getenv("FUNCS") or "32")
local counter = 0
function setup(thread)
  thread:set("offset", math.random(0, funcs - 1))
end
function init(args)
  counter = offset or 0
end
function request()
  counter = counter + 1
  return wrk.format("POST", "/v1/functions/fn-" .. (counter % funcs) .. ":invoke",
      { ["Content-Type"] = "application/json" }, '{"input":"x"}')
end
