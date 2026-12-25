// Cosers爱 · GuoApp 站源模块
var BASE = "https://coserslove.com";
var CATEGORIES = [
  { id: "all", name: "全部" },
  { id: "bilanhangxian", name: "碧蓝航线" },
  { id: "yuanchuang", name: "原创" },
  { id: "yuanshen", name: "原神" },
  { id: "fategrandorder", name: "Fate/Grand Order" },
  { id: "yulandangan", name: "蔚蓝档案" },
  { id: "shenglinvshenniji", name: "胜利女神：妮姬" },
  { id: "sifang", name: "私房" },
  { id: "benghuaixingqiongtiedao", name: "崩坏：星穹铁道" },
  { id: "mingrifangzhou", name: "明日方舟" },
  { id: "juequling", name: "绝区零" },
  { id: "reels", name: "短视频" }
];
function str(v) { return v === undefined || v === null ? "" : String(v); }
function fetchHtml(url) {
  var r = host.fetchText({ url: url, headers: { "User-Agent": "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36" } });
  return str(r.body);
}
function decode(s) {
  return str(s).replace(/&quot;/g, '"').replace(/&#39;/g, "'").replace(/&amp;/g, "&")
    .replace(/&lt;/g, "<").replace(/&gt;/g, ">").trim();
}
function parseAlbums(html) {
  var items = [], seen = {};
  var re = /<img[^>]+>/gi, m;
  while ((m = re.exec(html))) {
    var tag = m[0];
    var sm = /src="(https:\/\/img\.coserslove\.com\/pic\/([0-9a-f-]{36})\/[^"]+)"/i.exec(tag);
    if (!sm) continue;
    var am = /alt="([^"]*)"/i.exec(tag);
    m = [tag, sm[1], sm[2], am ? am[1] : ""];
    var id = m[2];
    if (seen[id]) continue;
    seen[id] = 1;
    var title = decode(m[3]) || ("图集 " + id.slice(0, 8));
    items.push({
      id: host.dramaId(id), source: host.source, sourceId: id,
      title: title, name: title, desc: "", intro: "",
      cover: m[1], coverUrl: m[1], coverReferer: BASE + "/", referer: BASE + "/",
      headers: { Referer: BASE + "/" }, totalEpisode: 0
    });
  }
  return items;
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
    if (category === "reels") {
      var items = [], start = (p - 1) * 12 + 1;
      for (var i = start; i < start + 12; i++) {
        try {
          var data = JSON.parse(fetchHtml(BASE + "/api/reels/random.json?page=" + i));
          var v = data.videos && data.videos[0];
          if (!v) continue;
          if (host.cacheSet) host.cacheSet("reel:" + v.id, JSON.stringify(v), 86400000);
          var cover = v.cover_url || (v.album && v.album.cover_cf_image_id) || "";
          items.push({
            id: host.dramaId("v:" + v.id), source: host.source, sourceId: "v:" + v.id,
            title: v.title || v.album_title || "短视频", name: v.title || "短视频",
            desc: "", intro: "", cover: cover, coverUrl: cover,
            coverReferer: BASE + "/", referer: BASE + "/",
            headers: { Referer: BASE + "/" }, totalEpisode: 1
          });
        } catch (e) {}
      }
      return { items: items, page: p, totalPages: 208, hasMore: items.length > 0 };
    }
    var url;
    if (category && category !== "all") {
      url = BASE + "/category/" + encodeURIComponent(category) + (p > 1 ? "?page=" + p : "");
    } else {
      url = p === 1 ? BASE + "/" : BASE + "/page/" + p;
    }
    var items;
    try { items = parseAlbums(fetchHtml(url)); } catch (e) { items = []; }
    return { items: items, page: p, totalPages: 351, hasMore: items.length >= 20 };
  },
  detail: function (sourceId) {
    if (String(sourceId).indexOf("v:") === 0) {
      var vid = String(sourceId).slice(2), v = null;
      try { v = JSON.parse(host.cacheGet("reel:" + vid)); } catch (e) {}
      if (!v) throw new Error("视频信息已过期，请回列表刷新");
      var cover2 = v.cover_url || "";
      var d2 = {
        id: host.dramaId(String(sourceId)), source: host.source, sourceId: String(sourceId),
        title: v.title || "短视频", name: v.title || "短视频", desc: "", intro: "",
        cover: cover2, coverUrl: cover2, coverReferer: BASE + "/", referer: BASE + "/",
        headers: { Referer: BASE + "/" }, totalEpisode: 1
      };
      return { drama: d2, chapters: [{
        id: host.chapterId(String(sourceId), "1"), source: host.source,
        title: "播放", currentEpisode: 1, videoUrl: v.m3u8_url
      }] };
    }
    var html = fetchHtml(BASE + "/album/" + encodeURIComponent(sourceId));
    var titleM = /<title>([^<]*)<\/title>/i.exec(html);
    var title = titleM ? decode(titleM[1].replace(/\s*-\s*Cosers爱\s*$/, "")) : ("图集 " + sourceId);
    var seen = {}, chapters = [];
    var re = new RegExp("https://img\\.coserslove\\.com/pic/" + sourceId + "/([0-9a-f-]{36})/(?:lg|xl|md)\\.avif", "gi"), m;
    while ((m = re.exec(html))) {
      if (seen[m[1]]) continue;
      seen[m[1]] = 1;
      var url = "https://img.coserslove.com/pic/" + sourceId + "/" + m[1] + "/lg.avif";
      chapters.push({
        id: host.chapterId(String(sourceId), url), source: host.source,
        title: "第 " + (chapters.length + 1) + " 张", currentEpisode: chapters.length + 1, videoUrl: url, mediaType: "image"
      });
    }
    var cover = chapters.length ? chapters[0].videoUrl : "";
    var d = {
      id: host.dramaId(String(sourceId)), source: host.source, sourceId: String(sourceId),
      title: title, name: title, desc: "", intro: "",
      cover: cover, coverUrl: cover, coverReferer: BASE + "/", referer: BASE + "/",
      headers: { Referer: BASE + "/" }, totalEpisode: chapters.length
    };
    return { drama: d, chapters: chapters };
  },
  resolveMedia: function (task) {
    var raw = str(task.chapter && task.chapter.videoUrl);
    return { url: raw, referer: BASE + "/", headers: { Referer: BASE + "/" }, mediaType: /\.m3u8/i.test(raw) ? "video" : "image", type: /\.m3u8/i.test(raw) ? "video" : "image" };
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
    var url = BASE + "/search?q=" + encodeURIComponent(str(query)) + (p > 1 ? "&page=" + p : "");
    var items;
    try { items = parseAlbums(fetchHtml(url)); } catch (e) { items = []; }
    return { items: items, page: p, totalPages: 0, hasMore: items.length >= 20 };
  }
};
