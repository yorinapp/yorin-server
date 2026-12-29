// Example IReader JS source written for Yorin's tests (not a real source): `initSource(httpClient)`
// registers it with SourceBridge. It talks only to https://ireader.example.test.
var exampleNovelsSource = (function () {
  var BASE = "https://ireader.example.test";
  function initSource(httpClient) {
    var bridge = exampleIreaderRuntime.ireader.js.runtime.SourceBridge;
    bridge.registerSource("example-novels", {
      name: "Example Novels",
      lang: "en",
      baseUrl: BASE,
      getMangaList: function (query, page) {
        var url = query ? BASE + "/api/search?q=" + encodeURIComponent(query) + "&page=" + page : BASE + "/api/popular?page=" + page;
        return httpClient.get(url, { Accept: "application/json" }).then(function (r) {
          var d = JSON.parse(r.body);
          return { mangas: d.books.map(function (b) { return { key: b.path, title: b.name, cover: b.img }; }), hasNextPage: d.more };
        });
      },
      getMangaDetails: function (book) {
        return httpClient.get(BASE + "/api/" + book.key).then(function (r) {
          var b = JSON.parse(r.body);
          return { key: book.key, title: b.name, author: b.by, description: b.blurb, genres: b.tags, status: b.state, cover: b.img };
        });
      },
      getChapterList: function (book) {
        return httpClient.get(BASE + "/api/" + book.key + "/toc").then(function (r) {
          return JSON.parse(r.body).map(function (c) { return { key: c.path, name: c.title, dateUpload: Date.parse(c.at), number: c.n, scanlator: "" }; });
        });
      },
      getPageList: function (chapter) {
        return httpClient.get(BASE + "/api/" + chapter.key).then(function (r) {
          return JSON.parse(r.body).paragraphs.map(function (p) { return { type: "ireader.core.source.model.Text", text: p }; });
        });
      },
    });
  }
  return { ireader: { sources: { examplenovels: { initSource: initSource } } } };
})();
