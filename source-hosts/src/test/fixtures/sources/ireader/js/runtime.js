// Example stand-in for an IReader source list's shared Kotlin/JS runtime, written for Yorin's
// tests (not IReader's code): a module object that exposes SourceBridge, the way Kotlin/JS
// @JsExport output nests it under its package names.
var exampleIreaderRuntime = (function () {
  var loaded = {};
  var SourceBridge = {
    registerSource: function (id, source) { loaded[id] = source; },
    getSourceInfo: function (id) {
      var s = loaded[id];
      return s ? JSON.stringify({ id: 4242, name: s.name, lang: s.lang, baseUrl: s.baseUrl }) : "{}";
    },
    search: function (id, query, page) {
      return loaded[id].getMangaList(query, page).then(function (r) { return JSON.stringify(r); });
    },
    getBookDetails: function (id, bookJson) {
      return loaded[id].getMangaDetails(JSON.parse(bookJson)).then(function (r) { return JSON.stringify(r); });
    },
    getChapters: function (id, bookJson) {
      return loaded[id].getChapterList(JSON.parse(bookJson)).then(function (r) { return JSON.stringify(r); });
    },
    getContent: function (id, chapterJson) {
      return loaded[id].getPageList(JSON.parse(chapterJson)).then(function (r) { return JSON.stringify(r); });
    },
  };
  return { ireader: { js: { runtime: { SourceBridge: SourceBridge } } } };
})();
