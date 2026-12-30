// Adapted from https://gitlab.com/shosetsuorg/kotlin-lib (src/main/resources/lua). Copyright (C) the Shosetsu
// developers. GNU General Public License v3.0 or later. Changed for Yorin: kept in code rather than as resources;
// `first` also takes a Lua table.
package app.yorin.sourcehosts.shosetsu.lib

/** The helpers Shosetsu writes in Lua, by global name. */
internal object LuaHelpers {
    val ALL: Map<String, String> = linkedMapOf(
        "GET" to """
return function(url, headers, cctl)
    headers = headers or DEFAULT_HEADERS()
    cctl = cctl or DEFAULT_CACHE_CONTROL()
    return _GET(url, headers, cctl)
end
""",
        "POST" to """
return function(url, headers, body, cctl)
    headers = headers or DEFAULT_HEADERS()
    cctl = cctl or DEFAULT_CACHE_CONTROL()
    body = body or DEFAULT_BODY()
    return _POST(url, headers, body, cctl)
end
""",
        "map" to """
-- o is a table or java object with size and get methods (usually Elements or ArrayList)
-- f is a function mapping every value from that table or arraylist to the value it will become in the resulting table
return function(o, f)
    local t = {} -- result
    if type(o) == "table" then
        for k,v in pairs(o) do
            t[k] = f(v,k)
        end
    else
        for i=0, o:size()-1 do
            t[i+1] = f(o:get(i), i)
        end
    end

    return t
end
""",
        "mapNotNil" to """
return function(o, f)
    local t, j = {}, 1
    for i=0, o:size()-1 do
        local v = f(o:get(i))
        if v then
            t[j] = v
            j = j + 1
        end
    end
    return t
end
""",
        "filter" to """
-- o is a table or java object with size and get methods (usually Elements or ArrayList)
-- f is a function mapping every value from that table or object to the boolean that defines whether it is included in the resulting array
return function(o, f)
    local t, j = {}, 0

    if type(o) == "table" then
        for k,v in pairs(o) do
            if f(v, k) then
                j = j + 1
                t[j] = v
            end
        end
    else
        for i=0, o:size()-1 do
            local v = o:get(i)
            if f(v, i) then
                j = j + 1
                t[j] = v
            end
        end
    end

    return t
end
""",
        "map2flat" to """
-- Maps values of an ArrayList or Elements to another ArrayList or Elements, and then to a table (using two functions).
-- Effectively flattens an array, which gives the function its name.

-- Useful when you're working with weird layouts with lists. 
-- Refer to WWVolare or SaikaiScans extensions for example usage.

-- Code duplicated to avoid dependencies
local function map(o, f)
    local t = {}
    if type(o) == "table" then
        for k,v in pairs(o) do
            t[k] = f(v,k)
        end
    else
        for i=0, o:size()-1 do
            t[i+1] = f(o:get(i), i)
        end
    end

    return t
end

local function flatten(o)
    local t, i = {}, 1

    for _,u in pairs(o) do
        for _,v in pairs(u) do
            t[i] = v
            i = i + 1
        end
    end

    return t
end

return function(o, f1, f2)
    local t, j = {}, 0
    return flatten(map( -- flatten (any[][] -> any[])
        map(o, f1), -- map first (any[] -> any[][])
        function(v) -- second map (any[][] -> any[][]) - further processing happens here
            return map(v, f2)
        end)
    )
end
""",
        "first" to """
return function(o, f)
    if type(o) == "table" then
        for _, v in ipairs(o) do
            if f(v) then return v end
        end
        return nil
    end
    for i=1, o:size() do
        local v = o:get(i-1)
        if f(v) then return v end
    end
    return nil
end
""",
        "wrap" to """
return function(o, f)
    return function(...)
        return f(o, ...)
    end
end
""",
        "flatten" to """
-- Flattens a table of tables into a single table
return function(t)
    local n, i = {}, 1

    for _,u in pairs(t) do
        if type(u) == "table" then
            for _,v in pairs(u) do
                n[i] = v
                i = i + 1
            end
        else
            for j=0, u:size()-1 do
                n[i] = u:get(j)
                i = i + 1
            end
        end
    end

    return n
end
""",
        "pipeline" to """
-- Utility to make code in extensions read properly, linearly in order of execution.
-- Inspired by many languages' pipeline operators.

-- The code may get vertically higher, but readability improves by a lot

--[[
Example comparison usage in getPassage, before using pipeline:
    return table.concat(map(filter(GETDocument(expandURL(url)):selectFirst(".selector"):children(),
            function(v)
				return v:tagName() ~= "script"
			end), text), "\n")

Using pipeline:
	return pipeline
			(GETDocument(expandURL(url)):selectFirst(".selector"):children())
			(filter, function(v)
				return v:tagName() ~= "script"
			end)
			(map, text)
			(table.concat, "\n")
			()
]]

-- A call to pipeline by the user starts the pipeline with data `obj`
local function pipeline(obj)
    -- Calls to the returned function start with the function `f` to apply onto the data,
    -- all further arguments are added after the data to the `f` function call
    return function(f, ...)
        if not f then
            -- A call with no arguments returns the data, ending the pipeline
            return obj
        else
            -- A call with arguments applies `f` on the data and continues the pipeline
            return pipeline(f(obj, ...))
        end
    end
end

return pipeline
""",
        "pageOfElem" to """
return function(node, remove_style_attr, custom_style, keep_scripts)
    node = node or error("No element for pageOfElem")
    remove_style_attr = remove_style_attr ~= nil and remove_style_attr
    custom_style = custom_style or ""
    keep_scripts = keep_scripts ~= nil and keep_scripts
    return _PageOfElem(node, remove_style_attr, custom_style, keep_scripts)
end
""",
        "NodeVisitor" to """
return function(head, tail, elems_only)
    head = head or function()end
    tail = tail or function()end
    elems_only = elems_only == nil or elems_only
    return _NodeVisitor(head, tail, elems_only)
end
""",
        "Novel" to """
return function(t)
    return NovelInfo(t)
end
""",
        "NovelInfo" to """
return function(t)
    local o = _NovelInfo()
    if not t then return o end

    local fields = {
        ["title"] = o.setTitle,
        ["alternativeTitles"] = o.setAlternativeTitles,
        ["link"] = o.setLink,
        ["imageURL"] = o.setImageURL,
        ["language"] = o.setLanguage,
        ["description"] = o.setDescription,
        ["status"] = o.setStatus,
        ["tags"] = o.setTags,
        ["genres"] = o.setGenres,
        ["authors"] = o.setAuthors,
        ["artists"] = o.setArtists,
        ["chapters"] = o.setChapters,
        ["chapterCount"] = o.setChapterCount,
        ["wordCount"] = o.setWordCount,
        ["commentCount"] = o.setCommentCount,
        ["viewCount"] = o.setViewCount,
        ["favoriteCount"] = o.setFavoriteCount,
    }

    for k, v in pairs(t) do
        if fields[k] then fields[k](o, v) end
    end

    return o
end
""",
        "NovelChapter" to """
return function(t)
    local o = _NovelChapter()
    if not t then return o end

    local fields = {
        ["release"] = o.setRelease,
        ["title"] = o.setTitle,
        ["link"] = o.setLink,
        ["order"] = o.setOrder,
        ["sourceId"] = o.setSourceId
    }

    for k, v in pairs(t) do
        if fields[k] then fields[k](o, v) end
    end

    return o
end
""",
        "ChapterType" to """
local types = {
    ["STRING"] = 0,
    ["HTML"] = 1,
    ["EPUB"] = 2,
    ["PDF"] = 3,
    ["MARKDOWN"] = 4
}

return setmetatable({}, {
    __call = function(_, v)
        return _ChapterType(v)
    end,
    __index = function(self, v)
        if type(v) ~= "string" or not types[v] then
            error(("Invalid ChapterType type %s"):format(v), 2)
        end
        return self(types[v])
    end
})
""",
        "NovelStatus" to """
local statuses = {
    ["PUBLISHING"] = 0,
    ["COMPLETED"] = 1,
    ["PAUSED"] = 2,
    ["UNKNOWN"] = -1
}

return setmetatable({}, {
    __call = function(_, v)
        return _NovelStatus(v)
    end,
    __index = function(self, v)
        if type(v) ~= "string" or not statuses[v] then
            error(("Invalid NovelStatus type %s"):format(v), 2)
        end
        return self(statuses[v])
    end
})
""",
    )
}
