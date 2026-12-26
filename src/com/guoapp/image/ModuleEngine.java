package com.guoapp.image;

import android.content.Context;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.mozilla.javascript.ContextFactory;
import org.mozilla.javascript.Function;
import org.mozilla.javascript.NativeArray;
import org.mozilla.javascript.NativeObject;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public class ModuleEngine {
    public static class Module {
        public String id, name, version, dir;
        public JSONObject manifest;
        public String mainJs;
    }

    public static class Item {
        public String sourceId, title, cover, intro, referer;
    }

    public static class Chapter {
        public String title, videoUrl, mediaType;
        public JSONObject raw;
    }

    public interface WebTextFetcher { String fetch(String url) throws Exception; }
    public static WebTextFetcher webTextFetcher;

    private final Context ctx;
    private static final Map<String, String> cache = new HashMap<>();
    private final Map<String, Scriptable> scopes = new HashMap<>();

    public ModuleEngine(Context ctx) { this.ctx = ctx; }

    public List<Module> listModules() {
        List<Module> out = new ArrayList<>();
        try {
            String[] dirs = ctx.getAssets().list("modules");
            if (dirs != null) for (String d : dirs) {
                Module m = loadFromAssets(d);
                if (m != null) out.add(m);
            }
        } catch (Exception ignored) {}
        File root = new File(ctx.getFilesDir(), "modules");
        File[] subs = root.listFiles();
        if (subs != null) for (File f : subs) {
            if (!f.isDirectory()) continue;
            Module m = loadFromDir(f);
            if (m != null) {
                out.removeIf(x -> x.id.equals(m.id));
                out.add(m);
            }
        }
        return out;
    }

    Module loadFromAssets(String dir) {
        try {
            String man = readStream(ctx.getAssets().open("modules/" + dir + "/manifest.json"));
            String js = readStream(ctx.getAssets().open("modules/" + dir + "/main.js"));
            return makeModule(man, js, "assets:" + dir);
        } catch (Exception e) { return null; }
    }

    Module loadFromDir(File dir) {
        try {
            String man = readStream(new FileInputStream(new File(dir, "manifest.json")));
            String js = readStream(new FileInputStream(new File(dir, "main.js")));
            return makeModule(man, js, dir.getAbsolutePath());
        } catch (Exception e) { return null; }
    }

    Module makeModule(String man, String js, String dir) throws Exception {
        JSONObject j = new JSONObject(man);
        Module m = new Module();
        m.manifest = j;
        m.id = j.optString("id");
        m.name = j.optString("name", m.id);
        m.version = j.optString("version", "1.0.0");
        m.mainJs = js;
        m.dir = dir;
        return m;
    }

    public Module importZip(InputStream in) throws Exception {
        String man = null, js = null;
        ZipInputStream zin = new ZipInputStream(in);
        ZipEntry e;
        while ((e = zin.getNextEntry()) != null) {
            String name = e.getName();
            if (name.endsWith("manifest.json")) man = readStream(zin, false);
            else if (name.endsWith("main.js")) js = readStream(zin, false);
        }
        if (man == null || js == null) throw new Exception("zip 里没有 manifest.json + main.js");
        Module m = makeModule(man, js, "");
        File dir = new File(ctx.getFilesDir(), "modules/" + m.id);
        dir.mkdirs();
        writeFile(new File(dir, "manifest.json"), man);
        writeFile(new File(dir, "main.js"), js);
        scopes.remove(m.id);
        return loadFromDir(dir);
    }

    void writeFile(File f, String s) throws Exception {
        OutputStream o = new java.io.FileOutputStream(f);
        o.write(s.getBytes(StandardCharsets.UTF_8));
        o.close();
    }

    static String readStream(InputStream in) throws Exception { return readStream(in, true); }

    static String readStream(InputStream in, boolean close) throws Exception {
        BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[8192]; int n;
        while ((n = r.read(buf)) > 0) sb.append(buf, 0, n);
        if (close) in.close();
        return sb.toString();
    }

    // ---- JS runtime ----
    Scriptable scope(Module m) {
        Scriptable s = scopes.get(m.id);
        if (s != null) return s;
        org.mozilla.javascript.Context cx = ContextFactory.getGlobal().enterContext();
        try {
            cx.setOptimizationLevel(-1);
            cx.setLanguageVersion(org.mozilla.javascript.Context.VERSION_ES6);
            Scriptable scope = cx.initStandardObjects();
            try { ScriptableObject.defineClass(scope, Host.class); } catch (Exception e) { throw new RuntimeException(e); }
            ScriptableObject.putProperty(scope, "host",
                cx.newObject(scope, "Host", new Object[]{m.id}));
            ScriptableObject.putProperty(scope, "module", cx.newObject(scope));
            String wrapped = "var exports = {};\n" + m.mainJs
                + "\n;if (typeof module !== 'undefined' && module.exports && Object.keys(module.exports).length) exports = module.exports;";
            cx.evaluateString(scope, wrapped, m.id + "/main.js", 1, null);
            scopes.put(m.id, scope);
            return scope;
        } finally {
            org.mozilla.javascript.Context.exit();
        }
    }

    Object call(Module m, String fn, Object... args) throws Exception {
        org.mozilla.javascript.Context cx = ContextFactory.getGlobal().enterContext();
        try {
            cx.setOptimizationLevel(-1);
            cx.setLanguageVersion(org.mozilla.javascript.Context.VERSION_ES6);
            Scriptable scope = scope(m);
            Object exports = ScriptableObject.getProperty(scope, "exports");
            Object f = ScriptableObject.getProperty((Scriptable) exports, fn);
            if (!(f instanceof Function)) throw new Exception("模块没有 " + fn);
            Object[] jsArgs = new Object[args.length];
            for (int i = 0; i < args.length; i++) jsArgs[i] = toJs(cx, scope, args[i]);
            Object result = ((Function) f).call(cx, scope, (Scriptable) exports, jsArgs);
            return fromJs(result);
        } finally {
            org.mozilla.javascript.Context.exit();
        }
    }

    Object toJs(org.mozilla.javascript.Context cx, Scriptable scope, Object v) throws Exception {
        if (v instanceof JSONObject) {
            NativeObject o = new NativeObject();
            Iterator<String> keys = ((JSONObject) v).keys();
            while (keys.hasNext()) {
                String k = keys.next();
                o.put(k, o, toJs(cx, scope, ((JSONObject) v).opt(k)));
            }
            return o;
        }
        if (v instanceof JSONArray) {
            JSONArray a = (JSONArray) v;
            Object[] arr = new Object[a.length()];
            for (int i = 0; i < a.length(); i++) arr[i] = toJs(cx, scope, a.opt(i));
            return cx.newArray(scope, arr);
        }
        return v;
    }

    Object fromJs(Object v) throws Exception {
        if (v instanceof NativeArray) {
            NativeArray a = (NativeArray) v;
            JSONArray out = new JSONArray();
            for (int i = 0; i < a.getLength(); i++) out.put(fromJs(a.get(i, a)));
            return out;
        }
        if (v instanceof NativeObject) {
            NativeObject o = (NativeObject) v;
            JSONObject out = new JSONObject();
            for (Object id : o.getIds()) {
                String k = String.valueOf(id);
                out.put(k, fromJs(o.get(k, o)));
            }
            return out;
        }
        if (v instanceof Double) {
            double d = (Double) v;
            if (d == Math.floor(d) && !Double.isInfinite(d)) return (long) d;
        }
        if (v == org.mozilla.javascript.Undefined.instance) return JSONObject.NULL;
        return v;
    }

    // ---- module API ----
    public List<String[]> categories(Module m) throws Exception {
        Object r = call(m, "categories", false);
        JSONArray arr;
        if (r instanceof JSONObject) arr = ((JSONObject) r).optJSONArray("items");
        else arr = (JSONArray) r;
        List<String[]> out = new ArrayList<>();
        if (arr != null) for (int i = 0; i < arr.length(); i++) {
            JSONObject c = arr.optJSONObject(i);
            if (c != null) out.add(new String[]{c.optString("id"), c.optString("name")});
        }
        if (out.isEmpty()) out.add(new String[]{"all", "全部"});
        return out;
    }

    public List<Item> catalog(Module m, int page, String cat) throws Exception {
        JSONObject r = (JSONObject) call(m, "catalogPage", page, cat);
        JSONArray arr = r.optJSONArray("items");
        List<Item> out = new ArrayList<>();
        if (arr != null) for (int i = 0; i < arr.length(); i++) {
            JSONObject d = arr.optJSONObject(i);
            if (d == null) continue;
            Item it = new Item();
            it.sourceId = d.optString("sourceId");
            it.title = d.optString("title", d.optString("name"));
            it.cover = d.optString("cover");
            it.intro = d.optString("intro", d.optString("desc"));
            it.referer = d.optString("coverReferer", d.optString("referer"));
            out.add(it);
        }
        return out;
    }

    public List<Chapter> detail(Module m, String sourceId) throws Exception {
        JSONObject r = (JSONObject) call(m, "detail", sourceId);
        JSONArray arr = r.optJSONArray("chapters");
        List<Chapter> out = new ArrayList<>();
        if (arr != null) for (int i = 0; i < arr.length(); i++) {
            JSONObject c = arr.optJSONObject(i);
            if (c == null) continue;
            Chapter ch = new Chapter();
            ch.raw = c;
            ch.title = c.optString("title");
            ch.videoUrl = c.optString("videoUrl");
            ch.mediaType = c.optString("mediaType");
            out.add(ch);
        }
        return out;
    }

    public String resolve(Module m, Chapter ch) {
        try {
            JSONObject task = new JSONObject();
            task.put("chapter", ch.raw);
            JSONObject r = (JSONObject) call(m, "resolveMedia", task);
            String url = r.optString("url");
            if (!url.isEmpty()) return url;
        } catch (Exception ignored) {}
        return ch.videoUrl;
    }

    // ---- host object exposed to JS ----
    public static class Host extends ScriptableObject {
        String moduleId;
        public Host() { this.moduleId = ""; }
        public static Scriptable jsConstructor(org.mozilla.javascript.Context cx,
                Object[] args, Function ctorObj, boolean inNewExpr) {
            Host h = new Host();
            h.moduleId = args.length > 0 ? String.valueOf(args[0]) : "";
            return h;
        }
        public String getClassName() { return "Host"; }
        public String jsGet_source() { return moduleId; }

        public String jsFunction_dramaId(String sourceId) { return moduleId + ":" + sourceId; }
        public String jsFunction_chapterId(String sourceId, String key) {
            return moduleId + ":" + sourceId + ":" + key;
        }
        public Object jsFunction_cacheGet(String key) { return cache.get(moduleId + "|" + key); }
        public void jsFunction_cacheSet(String key, Object value, Object ttl) {
            cache.put(moduleId + "|" + key, String.valueOf(value));
        }
        public void jsFunction_log(Object msg) {}
        public String jsFunction_md5(String s) {
            try {
                MessageDigest md = MessageDigest.getInstance("MD5");
                byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
                StringBuilder sb = new StringBuilder();
                for (byte b : d) sb.append(String.format("%02x", b));
                return sb.toString();
            } catch (Exception e) { return ""; }
        }
        public String jsFunction_base64Encode(Object v) {
            return Base64.encodeToString(String.valueOf(v).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        }
        public String jsFunction_base64Decode(String s) {
            return new String(Base64.decode(s, Base64.DEFAULT), StandardCharsets.UTF_8);
        }
        public String jsFunction_utf8Encode(String s) { return s; }
        public String jsFunction_utf8Decode(String s) { return s; }
        public String jsFunction_resolveUrl(String base, String rel) {
            try { return new URL(new URL(base), rel).toString(); }
            catch (Exception e) { return rel; }
        }
        public Object jsFunction_fetchText(Scriptable req) throws Exception { return jsFunction_fetch(req); }
        public Object jsFunction_fetch(Scriptable req) throws Exception {
            String url = str(req, "url");
            String method = str(req, "method");
            if (method.isEmpty()) method = "GET";
            String body = str(req, "body");
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(30000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)");
            Object headers = ScriptableObject.getProperty(req, "headers");
            if (headers instanceof Scriptable) {
                for (Object id : ((Scriptable) headers).getIds()) {
                    String k = String.valueOf(id);
                    conn.setRequestProperty(k, String.valueOf(
                        ScriptableObject.getProperty((Scriptable) headers, k)));
                }
            }
            if (!body.isEmpty() && ("POST".equals(method) || "PUT".equals(method))) {
                conn.setDoOutput(true);
                OutputStream o = conn.getOutputStream();
                o.write(body.getBytes(StandardCharsets.UTF_8));
                o.close();
            }
            int status; String respBody; String finalUrl = url;
            try {
                status = conn.getResponseCode();
                InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
                respBody = in == null ? "" : readStream(in);
                finalUrl = conn.getURL().toString();
            } catch (Exception e) {
                status = -1; respBody = "";
                if (webTextFetcher == null || !"GET".equals(method)) throw e;
            }
            // Cloudflare/TLS-fingerprint blocks: retry through browser engine
            if ("GET".equals(method) && webTextFetcher != null
                    && (status >= 400 || status < 0
                        || respBody.contains("Just a moment")
                        || respBody.contains("Attention Required"))) {
                try {
                    String html = webTextFetcher.fetch(url);
                    if (html != null && html.length() > 200) {
                        status = 200; respBody = html; finalUrl = url;
                    }
                } catch (Exception ignored) {}
            }
            org.mozilla.javascript.Context cx = org.mozilla.javascript.Context.getCurrentContext();
            NativeObject res = new NativeObject();
            res.put("status", res, status);
            res.put("body", res, respBody);
            res.put("url", res, finalUrl);
            NativeObject hdrs = new NativeObject();
            Map<String, List<String>> hf;
            try { hf = conn.getHeaderFields(); }
            catch (Exception e) { hf = new HashMap<>(); }
            for (Map.Entry<String, List<String>> e : hf.entrySet()) {
                if (e.getKey() != null && !e.getValue().isEmpty())
                    hdrs.put(e.getKey().toLowerCase(), hdrs, e.getValue().get(0));
            }
            res.put("headers", res, hdrs);
            return res;
        }
        String str(Scriptable o, String k) {
            Object v = ScriptableObject.getProperty(o, k);
            if (v == null || v == Scriptable.NOT_FOUND
                || v == org.mozilla.javascript.Undefined.instance) return "";
            return String.valueOf(v);
        }
    }
}
