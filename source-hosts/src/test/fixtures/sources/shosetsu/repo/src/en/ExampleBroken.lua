-- An example Shosetsu-style extension without a chapter reader: Yorin says so instead of adding it.
return {
  id = 970002,
  name = "Example Broken",
  baseURL = "https://lua.example.test",
  listings = {},
  parseNovel = function(novelURL) return NovelInfo { title = "x" } end,
}
