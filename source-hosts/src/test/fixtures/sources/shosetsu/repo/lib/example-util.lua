-- A repository library written for Yorin's tests: what `require("example-util")` returns.
local util = {}

function util.absolute(base, path)
  if path == nil or path == "" then return nil end
  if path:sub(1, 4) == "http" then return path end
  return base .. path
end

function util.encode(text)
  return (text:gsub("[^%w%-_%.~]", function(c) return string.format("%%%02X", string.byte(c)) end))
end

return util
