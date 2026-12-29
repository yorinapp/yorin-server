-- An example Shosetsu-style extension written for Yorin's tests. Not a real extension:
-- lua.example.test is answered from ../../../pages (cases.json `routes`).
local util = require("example-util")
local baseURL = "https://lua.example.test"

local function parseList(doc)
  return map(doc:select("li.novel"), function(e)
    local a = e:selectFirst("a")
    local img = e:selectFirst("img")
    return Novel {
      title = a:text(),
      link = a:attr("href"),
      imageURL = img and util.absolute(baseURL, img:attr("src")) or "",
    }
  end)
end

return {
  id = 970001,
  name = "Example Lua Novels",
  baseURL = baseURL,
  imageURL = baseURL .. "/icon.png",
  chapterType = ChapterType.HTML,
  hasSearch = true,
  isSearchIncrementing = false,

  listings = {
    Listing("Popular", true, function(data)
      return parseList(GETDocument(baseURL .. "/popular?page=" .. data[PAGE]))
    end),
  },

  search = function(data)
    return parseList(GETDocument(baseURL .. "/search?q=" .. util.encode(data[QUERY])))
  end,

  parseNovel = function(novelURL, loadChapters)
    local doc = GETDocument(baseURL .. novelURL)
    local info = NovelInfo {
      title = doc:selectFirst("h1"):text(),
      imageURL = util.absolute(baseURL, doc:selectFirst("img.cover"):attr("src")),
      description = doc:selectFirst("div.summary"):text(),
      authors = map(doc:select("span.author"), function(e) return e:text() end),
      genres = map(doc:select("a.genre"), function(e) return e:text() end),
      status = NovelStatus.COMPLETED,
    }
    if loadChapters then
      info.chapters = map(doc:select("li.chapter"), function(e)
        local a = e:selectFirst("a")
        return NovelChapter {
          title = a:text(),
          link = a:attr("href"),
          order = tonumber(e:attr("data-order")),
          release = e:attr("data-release"),
        }
      end)
    end
    return info
  end,

  getPassage = function(chapterURL)
    local doc = GETDocument(baseURL .. chapterURL)
    return doc:selectFirst("div.content"):html()
  end,
}
