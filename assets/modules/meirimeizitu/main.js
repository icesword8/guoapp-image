// 每日妹子图 · GuoApp 站源模块（WordPress REST API 版）
var BASE = "https://meizi5.com";
var CATEGORIES = [
  { id: "all", name: "全部" },
  { id: "10", name: "小性感" },
  { id: "1", name: "小甜美" },
  { id: "27", name: "原创" },
  { id: "28", name: "女老师" }
];
function str(v) { return v === undefined || v === null ? "" : String(v); }
function fetchJson(url) {
  var r = host.fetchText({ url: url, headers: { "User-Agent": "Mozilla/5.0", Referer: BASE + "/" } });
  return JSON.parse(r.body);
}
function imagesOf(html) {
  var out = [], seen = {}, re = /<img[^>]+src=["']([^"']+)["']/gi, m;
  while ((m = re.exec(str(html)))) {
    var u = m[1];
    if (seen[u] || u.indexOf("/wp-content/uploads/") < 0) continue;
    seen[u] = 1; out.push(u);
  }
  return out;
}
function dramaOf(post) {
  var imgs = imagesOf(post.content && post.content.rendered);
  var title = str(post.title && post.title.rendered).replace(/<[^>]+>/g, "").trim();
  var cover = imgs.length ? imgs[0] : "";
  return {
    id: host.dramaId(String(post.id)), source: host.source, sourceId: String(post.id),
    title: title, name: title, desc: "", intro: "",
    cover: cover, coverUrl: cover, coverReferer: BASE + "/", referer: BASE + "/",
    headers: { Referer: BASE + "/" },
    totalEpisode: imgs.length
  };
}
function pageOf(url, page) {
  var posts;
  try { posts = fetchJson(url); } catch (e) { return { items: [], page: page, totalPages: 18, hasMore: false }; }
  if (!Array.isArray(posts)) return { items: [], page: page, totalPages: 18, hasMore: false };
  return { items: posts.map(dramaOf), page: page, totalPages: 18, hasMore: posts.length >= 20 && page < 18 };
}
function validCategory(category) {
  if (!category) return true;
  for (var i = 0; i < CATEGORIES.length; i++) if (CATEGORIES[i].id === String(category)) return true;
  return false;
}
module.exports = {
  validCategory: validCategory,
  categories: function () { return CATEGORIES; },
  catalogPage: function (page, category) {
    var p = Math.max(1, Number(page) || 1);
    if (p > 1) return { items: [], page: p, totalPages: 1, hasMore: false };
    var cat = (category && category !== "all") ? "&categories=" + encodeURIComponent(category) : "";
    var all = [];
    for (var i = 1; i <= 4; i++) {
      var posts;
      try {
        posts = fetchJson(BASE + "/wp-json/wp/v2/posts?per_page=100&page=" + i + cat + "&_fields=id,title,link,content");
      } catch (e) { break; }
      if (!Array.isArray(posts) || !posts.length) break;
      all = all.concat(posts);
      if (posts.length < 100) break;
    }
    return { items: all.map(dramaOf), page: 1, totalPages: 1, hasMore: false };
  },
  detail: function (sourceId) {
    var post = fetchJson(BASE + "/wp-json/wp/v2/posts/" + encodeURIComponent(sourceId) + "?_fields=id,title,link,content");
    var imgs = imagesOf(post.content && post.content.rendered);
    var chapters = imgs.map(function (u, i) {
      var c = { id: host.chapterId(String(sourceId), String(i + 1)), source: host.source,
        title: "第 " + (i + 1) + " 张", currentEpisode: i + 1, videoUrl: u };
      return c;
    });
    var d = dramaOf(post);
    return { drama: d, chapters: chapters };
  },
  resolveMedia: function (task) {
    var raw = str(task.chapter && task.chapter.videoUrl);
    return { url: raw, referer: BASE + "/", headers: { Referer: BASE + "/" } };
  },
  coverAddress: function (drama, sourceId) { return str(drama && drama.cover); },
  mediaAuthorization: function (address, referer) {
    return { header: "Referer", value: referer || (BASE + "/") };
  },
  rejectMediaAuthorization: function (address, value) {
    if (host.log) host.log("媒体凭证被拒绝：" + address);
  },
  search: function (page, query, category) {
    var p = Math.max(1, Number(page) || 1);
    var url = BASE + "/wp-json/wp/v2/posts?per_page=20&page=" + p +
      "&search=" + encodeURIComponent(str(query)) + "&_fields=id,title,link,content";
    return pageOf(url, p);
  }
};
