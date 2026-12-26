package com.guoapp.image;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.LruCache;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import android.webkit.WebView;
import android.webkit.JavascriptInterface;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    final Handler ui = new Handler(Looper.getMainLooper());
    final ExecutorService pool = Executors.newFixedThreadPool(6);
    final ExecutorService catalogPool = Executors.newFixedThreadPool(2);
    volatile boolean coverDiagShown = false;
    final LruCache<String, Bitmap> cache = new LruCache<String, Bitmap>(64 * 1024 * 1024) {
        protected int sizeOf(String k, Bitmap v) { return v.getByteCount(); }
    };
    final LruCache<String, Bitmap> blurredCache = new LruCache<String, Bitmap>(32 * 1024 * 1024) {
        protected int sizeOf(String k, Bitmap v) { return v.getByteCount(); }
    };
    ModuleEngine engine;
    List<ModuleEngine.Module> modules = new ArrayList<>();
    ModuleEngine.Module current;
    List<String[]> cats = new ArrayList<>();
    String cat = "all";
    int page = 0; boolean busy = false, ended = false;

    final List<ModuleEngine.Item> items = new ArrayList<>();
    GridView grid; BaseAdapter adapter; ProgressBar loading; TextView status, titleBar;
    LinearLayout catBar, moduleBar;
    ImageView backdrop;
    Button eyeBtn;
    ProgressBar topSpinner;
    float pullStartY = -1;
    FrameLayout settingsPage;
    android.content.SharedPreferences prefs;
    java.util.Set<String> disabledModules = new java.util.HashSet<>();
    boolean blurCovers = true;

    // viewer (小果播放器式：全屏沉浸，左右/上下滑切图)
    FrameLayout viewer; ImageView viewerImg; TextView viewerTitle, viewerCount;
    WebView viewerWeb;
    final java.util.Set<String> webHosts =
        java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    final java.util.List<WebView> fetchWebs = new ArrayList<>();
    final java.util.Queue<String> fetchQueue =
        new java.util.concurrent.ConcurrentLinkedQueue<>();
    final java.util.Set<String> fetchBusy =
        java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    volatile int fetchDone = 0, fetchTotal = 0;
    String albumDetailUrl = null;
    volatile int coverGen = 0;
    final java.util.Map<String, String> coverDetail =
        new java.util.concurrent.ConcurrentHashMap<>();
    volatile boolean detailFetchPending = false;

    android.webkit.WebResourceResponse interceptCapture(
            android.webkit.WebResourceRequest req, String refererPage) {
        try {
            String u = req.getUrl().toString();
            String accept = req.getRequestHeaders() == null ? ""
                : String.valueOf(req.getRequestHeaders().get("Accept"));
            boolean looksImage = accept.contains("image")
                || u.matches("(?i).*\\.(jpg|jpeg|png|webp|avif|gif)(\\?.*)?$");
            if (req.isForMainFrame() || !looksImage) return null;
            // only intercept same-site images; external ad images must
            // load normally or the site shows a click-ad gate
            String ih = new URL(u).getHost();
            String rh = refererPage == null ? "" : new URL(refererPage).getHost();
            java.util.function.Function<String, String> parent = h -> {
                String[] parts = h.split("\\.");
                return parts.length >= 2
                    ? parts[parts.length - 2] + "." + parts[parts.length - 1]
                    : h;
            };
            if (!parent.apply(ih).equals(parent.apply(rh))) return null;
            HttpURLConnection conn =
                (HttpURLConnection) new URL(u).openConnection();
            conn.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Linux; Android 14; Redmi K60 Ultra) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36");
            String cookie = android.webkit.CookieManager.getInstance()
                .getCookie(u);
            if (cookie != null) conn.setRequestProperty("Cookie", cookie);
            if (refererPage != null)
                conn.setRequestProperty("Referer", refererPage);
            conn.setConnectTimeout(8000); conn.setReadTimeout(20000);
            if (conn.getResponseCode() < 200
                    || conn.getResponseCode() >= 300) return null;
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384]; int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            byte[] data = out.toByteArray();
            if (!isImageData(data)) return null;
            capturedImages.put(u, data);
            String mime = conn.getContentType();
            if (mime == null || !mime.startsWith("image")) mime = "image/jpeg";
            return new android.webkit.WebResourceResponse(
                mime.split(";")[0], null,
                new java.io.ByteArrayInputStream(data));
        } catch (Exception e) { return null; }
    }

    String hostOf(String url) {
        try { return new URL(url).getHost(); } catch (Exception e) { return ""; }
    }

    void markWebHost(String url) {
        String h = hostOf(url);
        if (h.isEmpty() || webHosts.contains(h)) return;
        webHosts.add(h);
        prefs.edit().putStringSet("web_hosts",
            new java.util.HashSet<>(webHosts)).apply();
    }
    List<ModuleEngine.Chapter> chapters = new ArrayList<>();
    List<String> viewerUrls = new ArrayList<>();
    int viewerIdx = 0; float touchY; String albumTitle = ""; String albumReferer = null;

    String lastError = "";
    WebView webFetcher; boolean webReady = false;
    WebView pageFetcher;
    WebView textFetcher; FrameLayout frame;
    volatile String textFetchUrl = "";
    volatile boolean textLoaded = false;
    final java.util.Map<String, byte[]> capturedImages =
        new java.util.concurrent.ConcurrentHashMap<>();
    final java.util.Map<String, StringBuilder> pageChunks = new java.util.concurrent.ConcurrentHashMap<>();
    final java.util.Map<String, java.util.concurrent.CountDownLatch> pageLatches = new java.util.concurrent.ConcurrentHashMap<>();
    volatile String pageFetchUrl = "";
    volatile boolean pageLoaded = false;
    final java.util.Map<String, java.util.concurrent.CountDownLatch> webLatches = new java.util.concurrent.ConcurrentHashMap<>();
    final java.util.Map<String, byte[]> webResults = new java.util.concurrent.ConcurrentHashMap<>();
    final java.util.Map<String, StringBuilder> webChunks = new java.util.concurrent.ConcurrentHashMap<>();
    int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    protected void onCreate(Bundle b) {
        super.onCreate(b);
        engine = new ModuleEngine(this);
        prefs = getSharedPreferences("guoapp_image", MODE_PRIVATE);
        disabledModules = new java.util.HashSet<>(
            prefs.getStringSet("disabled_modules", new java.util.HashSet<>()));
        blurCovers = prefs.getBoolean("blur_covers", true);
        webHosts.addAll(prefs.getStringSet("web_hosts",
            new java.util.HashSet<>()));
        modules = engine.listModules();
        modules.removeIf(m -> disabledModules.contains(m.id));
        if (!modules.isEmpty()) current = modules.get(0);

        frame = new FrameLayout(this);
        backdrop = new ImageView(this);
        backdrop.setScaleType(ImageView.ScaleType.CENTER_CROP);
        backdrop.setAlpha(0.35f);
        frame.addView(backdrop, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(220), Gravity.TOP));
        View shade = new View(this);
        shade.setBackgroundColor(Color.argb(120, 16, 16, 18));
        frame.addView(shade, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(220), Gravity.TOP));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.TRANSPARENT);
        frame.addView(root);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        titleBar = new TextView(this);
        titleBar.setText("小果图站 v1.8.1");
        titleBar.setTextColor(Color.WHITE); titleBar.setTextSize(20);
        titleBar.setTypeface(null, android.graphics.Typeface.BOLD);
        titleBar.setPadding(dp(16), dp(14), dp(8), dp(6));
        top.addView(titleBar, new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        topSpinner = new ProgressBar(this);
        topSpinner.setVisibility(View.GONE);
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(dp(24), dp(24));
        spLp.setMargins(dp(4), 0, dp(4), 0);
        top.addView(topSpinner, spLp);
        eyeBtn = iconBtn(blurCovers ? "\uD83D\uDE48" : "\uD83D\uDC41");
        eyeBtn.setOnClickListener(v -> {
            blurCovers = !blurCovers;
            prefs.edit().putBoolean("blur_covers", blurCovers).apply();
            eyeBtn.setText(blurCovers ? "\uD83D\uDE48" : "\uD83D\uDC41");
            adapter.notifyDataSetChanged();
            Toast.makeText(this, blurCovers ? "封面模糊已开" : "封面模糊已关",
                Toast.LENGTH_SHORT).show();
        });
        top.addView(eyeBtn);
        Button globeBtn = iconBtn("\uD83C\uDF10");
        globeBtn.setOnClickListener(v -> showSiteSwitcher());
        top.addView(globeBtn);
        Button gearBtn = iconBtn("\u2699");
        gearBtn.setOnClickListener(v -> showSettings());
        top.addView(gearBtn);
        root.addView(top);

        moduleBar = bar();
        catBar = bar();
        root.addView(scrollWrap(catBar));

        FrameLayout body = new FrameLayout(this);
        grid = new GridView(this);
        grid.setNumColumns(3);
        grid.setHorizontalSpacing(dp(4)); grid.setVerticalSpacing(dp(4));
        grid.setPadding(dp(4), dp(4), dp(4), dp(4));
        adapter = new BaseAdapter() {
            public int getCount() { return items.size(); }
            public Object getItem(int i) { return items.get(i); }
            public long getItemId(int i) { return i; }
            public View getView(int i, View convert, ViewGroup parent) {
                LinearLayout cell; ImageView img; TextView tv;
                if (convert == null) {
                    cell = new LinearLayout(MainActivity.this);
                    cell.setOrientation(LinearLayout.VERTICAL);
                    img = new ImageView(MainActivity.this);
                    img.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    img.setLayoutParams(new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(160)));
                    img.setBackgroundColor(Color.rgb(35, 35, 40));
                    tv = new TextView(MainActivity.this);
                    tv.setTextColor(Color.rgb(225, 225, 225)); tv.setTextSize(11);
                    tv.setMaxLines(2); tv.setPadding(dp(2), dp(3), dp(2), dp(5));
                    cell.addView(img); cell.addView(tv);
                    cell.setTag(new View[]{img, tv});
                } else cell = (LinearLayout) convert;
                View[] vs = (View[]) cell.getTag();
                img = (ImageView) vs[0]; tv = (TextView) vs[1];
                ModuleEngine.Item it = items.get(i);
                tv.setText(it.title);
                String tag = it.cover + "|cover|" + (blurCovers ? "blur" : "clear");
                Bitmap cachedBmp = cache.get(it.cover);
                if (cachedBmp != null) {
                    img.setTag(tag);
                    img.setImageBitmap(coverBitmap(it.cover, cachedBmp));
                } else if (!tag.equals(img.getTag())) {
                    img.setTag(tag);
                    img.setImageBitmap(null);
                    if (it.cover != null && it.sourceId != null
                            && it.sourceId.startsWith("http"))
                        coverDetail.put(it.cover, it.sourceId);
                    loadBitmap(it.cover, img, it.referer);
                }
                return cell;
            }
        };
        grid.setAdapter(adapter);
        grid.setOnTouchListener((v, ev) -> {
            if (ev.getAction() == android.view.MotionEvent.ACTION_DOWN
                    && grid.getFirstVisiblePosition() == 0
                    && (grid.getChildAt(0) == null || grid.getChildAt(0).getTop() >= 0))
                pullStartY = ev.getY();
            else if (ev.getAction() == android.view.MotionEvent.ACTION_UP
                    && pullStartY >= 0) {
                if (ev.getY() - pullStartY > dp(90)) {
                    Toast.makeText(this, "刷新中…", Toast.LENGTH_SHORT).show();
                    refreshCurrent();
                }
                pullStartY = -1;
            }
            return false;
        });
        grid.setOnItemClickListener((p, v, i, id) -> openAlbum(items.get(i)));
        grid.setOnScrollListener(new AbsListView.OnScrollListener() {
            public void onScrollStateChanged(AbsListView v, int s) {}
            public void onScroll(AbsListView v, int first, int count, int total) {
                if (total > 0 && first + count >= total - 6) loadMore();
            }
        });
        body.addView(grid);
        loading = new ProgressBar(this); loading.setVisibility(View.GONE);
        status = new TextView(this);
        status.setTextColor(Color.rgb(170, 170, 170)); status.setTextSize(12);
        status.setGravity(Gravity.CENTER);
        body.addView(status, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        root.addView(body, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(frame);
        initWebFetcher();
        initPageFetcher();
        initTextFetcher();
        ModuleEngine.webTextFetcher = url -> fetchTextViaWebView(url);
        buildViewer();
        refreshModules();
        selectModule(current);
    }

    LinearLayout bar() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setPadding(dp(8), dp(4), dp(8), dp(6));
        return l;
    }

    HorizontalScrollView scrollWrap(View v) {
        HorizontalScrollView h = new HorizontalScrollView(this);
        h.setHorizontalScrollBarEnabled(false);
        h.addView(v);
        return h;
    }

    Button chip(String text) {
        Button b = new Button(this);
        b.setText(text); b.setTextSize(13); b.setTextColor(Color.WHITE);
        b.setBackgroundColor(Color.rgb(45, 45, 52));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(36));
        lp.setMargins(dp(4), 0, dp(4), 0);
        b.setLayoutParams(lp);
        return b;
    }

    void refreshModules() {
        moduleBar.removeAllViews();
        for (ModuleEngine.Module m : modules) {
            Button b = chip(m.name);
            if (current != null && m.id.equals(current.id))
                b.setBackgroundColor(Color.rgb(200, 90, 40));
            b.setOnClickListener(v -> selectModule(m));
            b.setOnLongClickListener(v -> { showModuleActions(m); return true; });
            moduleBar.addView(b);
        }
    }

    Bitmap coverBitmap(String url, Bitmap bmp) {
        if (!blurCovers) return bmp;
        Bitmap blurred = blurredCache.get(url);
        if (blurred == null) {
            blurred = blurBitmap(bmp);
            blurredCache.put(url, blurred);
        }
        return blurred;
    }

    Bitmap blurBitmap(Bitmap bmp) {
        try {
            Bitmap small = Bitmap.createScaledBitmap(bmp, 12, 12, true);
            return Bitmap.createScaledBitmap(small, bmp.getWidth(), bmp.getHeight(), true);
        } catch (Exception e) { return bmp; }
    }

    void loadBackdrop(ModuleEngine.Item it) {
        if (it.cover == null || it.cover.isEmpty()) return;
        pool.execute(() -> {
            try {
                java.io.File f = cacheFile(it.cover);
                byte[] data;
                if (f != null && f.exists() && f.length() > 0)
                    data = java.nio.file.Files.readAllBytes(f.toPath());
                else {
                    data = fetchImageSmart(it.cover, it.referer);
                }
                Bitmap bmp = decode(data);
                if (bmp == null) return;
                Bitmap small = Bitmap.createScaledBitmap(bmp, 24, 24, true);
                Bitmap blurred = Bitmap.createScaledBitmap(small, 240, 240, true);
                ui.post(() -> backdrop.setImageBitmap(blurred));
            } catch (Exception ignored) {}
        });
    }

    void saveDisabled() {
        prefs.edit().putStringSet("disabled_modules", disabledModules).apply();
    }

    void reloadModules() {
        modules = engine.listModules();
        modules.removeIf(m -> disabledModules.contains(m.id));
        if (current == null || disabledModules.contains(current.id))
            current = modules.isEmpty() ? null : modules.get(0);
        refreshModules();
        selectModule(current);
    }

    void showModuleManager() {
        List<ModuleEngine.Module> all = engine.listModules();
        String[] names = new String[all.size()];
        for (int i = 0; i < all.size(); i++) {
            ModuleEngine.Module m = all.get(i);
            names[i] = m.name + "  v" + m.version
                + (disabledModules.contains(m.id) ? "（已禁用）" : "");
        }
        new AlertDialog.Builder(this)
            .setTitle("模块管理（点按操作）")
            .setItems(names, (d, which) -> showModuleActions(all.get(which)))
            .setNegativeButton("关闭", null)
            .show();
    }

    void showModuleActions(ModuleEngine.Module m) {
        boolean disabled = disabledModules.contains(m.id);
        boolean builtin = m.dir != null && m.dir.startsWith("assets:");
        List<String> actions = new ArrayList<>();
        if (!disabled) actions.add("切换到此图站");
        actions.add(disabled ? "启用" : "禁用");
        if (!builtin) actions.add("卸载");
        new AlertDialog.Builder(this)
            .setTitle(m.name + "  v" + m.version + (builtin ? "（内置）" : ""))
            .setItems(actions.toArray(new String[0]), (d, which) -> {
                String a = actions.get(which);
                if (a.equals("切换到此图站")) selectModule(m);
                else if (a.equals("禁用")) {
                    disabledModules.add(m.id); saveDisabled(); reloadModules();
                    Toast.makeText(this, "已禁用 " + m.name, Toast.LENGTH_SHORT).show();
                } else if (a.equals("启用")) {
                    disabledModules.remove(m.id); saveDisabled(); reloadModules();
                    Toast.makeText(this, "已启用 " + m.name, Toast.LENGTH_SHORT).show();
                } else if (a.equals("卸载")) {
                    new AlertDialog.Builder(this)
                        .setTitle("卸载 " + m.name + "？")
                        .setMessage("模块文件会被删除，可重新导入。")
                        .setPositiveButton("卸载", (d2, w2) -> {
                            deleteRecursive(new java.io.File(
                                getFilesDir(), "modules/" + m.id));
                            disabledModules.remove(m.id); saveDisabled();
                            reloadModules();
                            Toast.makeText(this, "已卸载 " + m.name,
                                Toast.LENGTH_SHORT).show();
                        })
                        .setNegativeButton("取消", null)
                        .show();
                }
            })
            .setNegativeButton("取消", null)
            .show();
    }

    void deleteRecursive(java.io.File f) {
        if (f.isDirectory()) {
            java.io.File[] kids = f.listFiles();
            if (kids != null) for (java.io.File k : kids) deleteRecursive(k);
        }
        f.delete();
    }

    Button iconBtn(String glyph) {
        Button b = new Button(this);
        b.setText(glyph); b.setTextSize(19); b.setTextColor(Color.WHITE);
        android.graphics.drawable.GradientDrawable bg =
            new android.graphics.drawable.GradientDrawable();
        bg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        bg.setColor(Color.argb(70, 255, 255, 255));
        b.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(42), dp(42));
        lp.setMargins(dp(4), dp(8), dp(4), dp(4));
        b.setLayoutParams(lp);
        b.setPadding(0, 0, 0, 0);
        return b;
    }

    void showSiteSwitcher() {
        List<ModuleEngine.Module> all = engine.listModules();
        all.removeIf(m -> disabledModules.contains(m.id));
        String[] names = new String[all.size()];
        for (int i = 0; i < all.size(); i++) {
            ModuleEngine.Module m = all.get(i);
            names[i] = (current != null && m.id.equals(current.id) ? "\u2713 " : "    ")
                + m.name + "  v" + m.version;
        }
        new AlertDialog.Builder(this)
            .setTitle("切换图站")
            .setItems(names, (d, which) -> selectModule(all.get(which)))
            .setNegativeButton("取消", null)
            .show();
    }

    long dirSize(java.io.File f) {
        if (f.isFile()) return f.length();
        long total = 0;
        java.io.File[] kids = f.listFiles();
        if (kids != null) for (java.io.File k : kids) total += dirSize(k);
        return total;
    }

    void showSettings() {
        if (settingsPage != null) {
            ((ViewGroup) settingsPage.getParent()).removeView(settingsPage);
        }
        settingsPage = new FrameLayout(this);
        settingsPage.setBackgroundColor(Color.rgb(16, 16, 18));
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(16), dp(16), dp(24));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = new TextView(this);
        t.setText("设置"); t.setTextColor(Color.WHITE); t.setTextSize(22);
        t.setTypeface(null, android.graphics.Typeface.BOLD);
        head.addView(t, new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button close = iconBtn("\u2715");
        close.setOnClickListener(v -> settingsPage.setVisibility(View.GONE));
        head.addView(close);
        col.addView(head);

        col.addView(sectionTitle("显示"));
        col.addView(switchRow("封面模糊", "列表封面毛玻璃，点进图集不模糊", blurCovers,
            checked -> {
                blurCovers = checked;
                prefs.edit().putBoolean("blur_covers", checked).apply();
                eyeBtn.setText(checked ? "\uD83D\uDE48" : "\uD83D\uDC41");
                adapter.notifyDataSetChanged();
            }));

        col.addView(sectionTitle("模块管理"));
        List<ModuleEngine.Module> all = engine.listModules();
        for (ModuleEngine.Module m : all) {
            boolean builtin = m.dir != null && m.dir.startsWith("assets:");
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(12), dp(10), dp(12), dp(10));
            android.graphics.drawable.GradientDrawable cbg =
                new android.graphics.drawable.GradientDrawable();
            cbg.setCornerRadius(dp(12));
            cbg.setColor(Color.rgb(32, 32, 38));
            card.setBackground(cbg);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.setMargins(0, dp(6), 0, dp(6));
            card.setLayoutParams(clp);

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView name = new TextView(this);
            name.setText(m.name + "  v" + m.version + (builtin ? " · 内置" : ""));
            name.setTextColor(Color.WHITE); name.setTextSize(16);
            row.addView(name, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            android.widget.Switch sw = new android.widget.Switch(this);
            sw.setChecked(!disabledModules.contains(m.id));
            sw.setOnCheckedChangeListener((btn, checked) -> {
                if (checked) disabledModules.remove(m.id);
                else disabledModules.add(m.id);
                saveDisabled(); reloadModules();
            });
            row.addView(sw);
            card.addView(row);

            if (!builtin) {
                Button uninstall = chip("卸载");
                uninstall.setTextColor(Color.rgb(255, 110, 110));
                uninstall.setOnClickListener(v -> new AlertDialog.Builder(this)
                    .setTitle("卸载 " + m.name + "？")
                    .setMessage("模块文件会被删除，可重新导入。")
                    .setPositiveButton("卸载", (d, w) -> {
                        deleteRecursive(new java.io.File(getFilesDir(), "modules/" + m.id));
                        disabledModules.remove(m.id); saveDisabled();
                        reloadModules(); showSettings();
                    })
                    .setNegativeButton("取消", null).show());
                card.addView(uninstall);
            }
            col.addView(card);
        }
        Button importBtn = chip("＋ 导入模块 zip");
        importBtn.setOnClickListener(v -> pickZip());
        col.addView(importBtn);

        col.addView(sectionTitle("存储"));
        long cacheBytes = dirSize(new java.io.File(getCacheDir(), "images3"))
            + dirSize(new java.io.File(getCacheDir(), "lists"))
            + dirSize(new java.io.File(getCacheDir(), "thumbs"));
        col.addView(actionRow("清理缓存（图片+列表）",
            String.format(java.util.Locale.CHINA, "当前 %.1f MB", cacheBytes / 1048576.0),
            () -> {
                deleteRecursive(new java.io.File(getCacheDir(), "images3"));
                deleteRecursive(new java.io.File(getCacheDir(), "lists"));
                deleteRecursive(new java.io.File(getCacheDir(), "thumbs"));
                java.io.File[] dfs = getCacheDir().listFiles();
                if (dfs != null) for (java.io.File f : dfs)
                    if (f.getName().startsWith("detail")) f.delete();
                cache.evictAll();
                blurredCache.evictAll();
                Toast.makeText(this, "缓存已清理", Toast.LENGTH_SHORT).show();
                showSettings();
            }));

        col.addView(sectionTitle("关于"));
        TextView about = new TextView(this);
        about.setText("小果图站 v1.8.1\n模块化图站浏览器");
        about.setTextColor(Color.rgb(180, 180, 180)); about.setTextSize(14);
        col.addView(about);

        scroll.addView(col);
        settingsPage.addView(scroll);
        ((ViewGroup) getWindow().getDecorView()).addView(settingsPage,
            new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
    }

    TextView sectionTitle(String text) {
        TextView t = new TextView(this);
        t.setText(text); t.setTextColor(Color.rgb(150, 150, 160)); t.setTextSize(13);
        t.setPadding(0, dp(20), 0, dp(6));
        return t;
    }

    interface SwitchCallback { void onChange(boolean checked); }

    View switchRow(String title, String desc, boolean checked, SwitchCallback cb) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, dp(8));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title); t.setTextColor(Color.WHITE); t.setTextSize(16);
        TextView d = new TextView(this);
        d.setText(desc); d.setTextColor(Color.rgb(150, 150, 160)); d.setTextSize(12);
        texts.addView(t); texts.addView(d);
        row.addView(texts, new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        android.widget.Switch sw = new android.widget.Switch(this);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener((btn, c) -> cb.onChange(c));
        row.addView(sw);
        return row;
    }

    View actionRow(String title, String desc, Runnable action) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, dp(8));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title); t.setTextColor(Color.WHITE); t.setTextSize(16);
        TextView d = new TextView(this);
        d.setText(desc); d.setTextColor(Color.rgb(150, 150, 160)); d.setTextSize(12);
        texts.addView(t); texts.addView(d);
        row.addView(texts, new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView arrow = new TextView(this);
        arrow.setText("\u203A"); arrow.setTextColor(Color.rgb(150, 150, 160));
        arrow.setTextSize(22);
        row.addView(arrow);
        row.setOnClickListener(v -> action.run());
        return row;
    }

    void selectModule(ModuleEngine.Module m) {
        if (m == null) { status.setText("没有模块，点右上角导入"); return; }
        coverGen++;
        busy = false;
        current = m;
        refreshModules();
        topSpinner.setVisibility(View.VISIBLE);
        catalogPool.execute(() -> {
            try {
                List<String[]> cs = engine.categories(m);
                ui.post(() -> {
                    cats = cs;
                    catBar.removeAllViews();
                    for (String[] c : cs) {
                        Button b = chip(c[1]);
                        b.setOnClickListener(v -> { cat = c[0]; reset(); });
                        catBar.addView(b);
                    }
                    cat = cs.isEmpty() ? "all" : cs.get(0)[0];
                    reset();
                });
            } catch (Exception e) {
                ui.post(() -> {
                    topSpinner.setVisibility(View.GONE);
                    Toast.makeText(this, "模块分类失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    java.io.File listCacheFile(ModuleEngine.Module m, String c, int p) {
        java.io.File dir = new java.io.File(getCacheDir(), "lists");
        dir.mkdirs();
        String key = m.id + "_" + c.replaceAll("[^a-zA-Z0-9_-]", "_") + "_" + p;
        return new java.io.File(dir, key + ".json");
    }

    List<ModuleEngine.Item> readListCache(ModuleEngine.Module m, String c, int p) {
        try {
            java.io.File f = listCacheFile(m, c, p);
            if (!f.exists()) return null;
            String text = new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8");
            org.json.JSONArray arr = new org.json.JSONArray(text);
            List<ModuleEngine.Item> out = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject o = arr.getJSONObject(i);
                ModuleEngine.Item it = new ModuleEngine.Item();
                it.sourceId = o.optString("sourceId");
                it.title = o.optString("title");
                it.cover = o.optString("cover");
                it.intro = o.optString("intro");
                it.referer = o.optString("referer");
                out.add(it);
            }
            return out;
        } catch (Exception e) { return null; }
    }

    void writeListCache(ModuleEngine.Module m, String c, int p,
                        List<ModuleEngine.Item> list) {
        try {
            org.json.JSONArray arr = new org.json.JSONArray();
            for (ModuleEngine.Item it : list) {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("sourceId", it.sourceId); o.put("title", it.title);
                o.put("cover", it.cover); o.put("intro", it.intro);
                o.put("referer", it.referer);
                arr.put(o);
            }
            java.nio.file.Files.write(listCacheFile(m, c, p).toPath(),
                arr.toString().getBytes("UTF-8"));
        } catch (Exception ignored) {}
    }

    boolean sameItems(List<ModuleEngine.Item> a, List<ModuleEngine.Item> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++)
            if (!String.valueOf(a.get(i).sourceId).equals(String.valueOf(b.get(i).sourceId))
                    || !String.valueOf(a.get(i).title).equals(String.valueOf(b.get(i).title)))
                return false;
        return true;
    }

    volatile int listCaptureGen = -1;
    void captureCoversFromList(List<ModuleEngine.Item> list) {
        if (listCaptureGen == coverGen) return;
        listCaptureGen = coverGen;
        final List<ModuleEngine.Item> itemsCopy = new ArrayList<>(list);
        catalogPool.execute(() -> {
            try {
                ui.post(() -> {
                    pageFetcher.measure(
                        View.MeasureSpec.makeMeasureSpec(1080,
                            View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(2400,
                            View.MeasureSpec.EXACTLY));
                    pageFetcher.layout(0, 0, 1080, 2400);
                    pageFetchUrl = "https://tw.8se.me/";
                    pageLoaded = false;
                    pageFetcher.loadUrl("https://tw.8se.me/");
                });
                for (int i = 0; i < 75 && !pageLoaded; i++)
                    Thread.sleep(200);
                Thread.sleep(4000);
                final String id = String.valueOf(System.nanoTime());
                pageChunks.put(id, new StringBuilder());
                java.util.concurrent.CountDownLatch latch =
                    new java.util.concurrent.CountDownLatch(1);
                pageLatches.put(id, latch);
                String js = "(function(){var out=[];"
                    + "document.querySelectorAll('img').forEach(function(im){"
                    + "var r=im.getBoundingClientRect();"
                    + "if(r.width>50&&r.height>50)out.push({src:im.currentSrc||im.src,"
                    + "x:r.x,y:r.y,w:r.width,h:r.height});});"
                    + "PageBridge.chunk('" + id + "',JSON.stringify(out));"
                    + "PageBridge.done('" + id + "');})()";
                ui.post(() -> pageFetcher.evaluateJavascript(js, null));
                latch.await(10, java.util.concurrent.TimeUnit.SECONDS);
                String json = pageChunks.remove(id).toString();
                pageLatches.remove(id);
                org.json.JSONArray arr = new org.json.JSONArray(json);
                final Bitmap[] shot = new Bitmap[1];
                java.util.concurrent.CountDownLatch shotLatch =
                    new java.util.concurrent.CountDownLatch(1);
                ui.post(() -> {
                    shot[0] = Bitmap.createBitmap(1080, 2400,
                        Bitmap.Config.ARGB_8888);
                    pageFetcher.draw(new android.graphics.Canvas(shot[0]));
                    shotLatch.countDown();
                });
                shotLatch.await(10, java.util.concurrent.TimeUnit.SECONDS);
                float scale = 1080f / pageFetcher.getWidth();
                int got = 0;
                for (ModuleEngine.Item it : itemsCopy) {
                    for (int i = 0; i < arr.length(); i++) {
                        org.json.JSONObject o = arr.getJSONObject(i);
                        if (!o.getString("src").equals(it.cover)) continue;
                        int x = Math.max(0, (int)(o.getDouble("x") * scale));
                        int y = Math.max(0, (int)(o.getDouble("y") * scale));
                        int w = Math.min(1080 - x,
                            (int)(o.getDouble("w") * scale));
                        int h = Math.min(2400 - y,
                            (int)(o.getDouble("h") * scale));
                        if (w <= 0 || h <= 0) continue;
                        Bitmap crop = Bitmap.createBitmap(shot[0], x, y, w, h);
                        java.io.File f = cacheFile(it.cover);
                        if (f != null) {
                            java.io.FileOutputStream fos =
                                new java.io.FileOutputStream(f);
                            crop.compress(Bitmap.CompressFormat.JPEG, 90, fos);
                            fos.close();
                        }
                        cache.put(it.cover, crop);
                        got++;
                        break;
                    }
                }
                final int g = got;
                ui.post(() -> {
                    status.setText("封面截取 " + g + "/" + itemsCopy.size());
                    adapter.notifyDataSetChanged();
                });
            } catch (Exception e) {
                ui.post(() -> status.setText("封面截取失败: "
                    + e.getMessage()));
            }
        });
    }

    void preloadCovers(List<ModuleEngine.Item> list) {
        for (ModuleEngine.Item it : list)
            if (it.cover != null && it.cover.contains("xchina.io")) {
                captureCoversFromList(list);
                break;
            }
        for (ModuleEngine.Item it : list) {
            pool.execute(() -> {
                if (it.cover == null || cache.get(it.cover) != null) return;
                try {
                    Bitmap bmp = null;
                    java.io.File tf = thumbFile(it.cover);
                    if (tf != null && tf.exists() && tf.length() > 0) {
                        bmp = BitmapFactory.decodeFile(tf.getPath());
                    } else {
                        java.io.File f = cacheFile(it.cover);
                        if (f != null && f.exists() && f.length() > 0) {
                            bmp = decodeThumb(it.cover,
                                java.nio.file.Files.readAllBytes(f.toPath()));
                        }
                    }
                    if (bmp != null) {
                        cache.put(it.cover, bmp);
                        if (blurCovers && blurredCache.get(it.cover) == null)
                            blurredCache.put(it.cover, blurBitmap(bmp));
                    }
                } catch (Exception ignored) {}
                ui.post(() -> adapter.notifyDataSetChanged());
            });
        }
    }

    void refreshCurrent() {
        if (current == null || busy) return;
        busy = true;
        topSpinner.setVisibility(View.VISIBLE);
        final ModuleEngine.Module m = current; final String c = cat;
        catalogPool.execute(() -> {
            try {
                List<ModuleEngine.Item> list = engine.catalog(m, 1, c);
                writeListCache(m, c, 1, list);
                ui.post(() -> {
                    busy = false; topSpinner.setVisibility(View.GONE);
                    if (m != current || !c.equals(cat)) return;
                    if (!sameItems(items, list)) {
                        items.clear(); items.addAll(list);
                        page = 1; ended = list.isEmpty();
                        adapter.notifyDataSetChanged();
                        status.setText(items.size() + " 个图集");
                    }
                    preloadCovers(list);
                });
            } catch (Exception e) {
                ui.post(() -> {
                    busy = false; topSpinner.setVisibility(View.GONE);
                    Toast.makeText(this, "刷新失败: " + e.getMessage(),
                        Toast.LENGTH_SHORT).show();
                });
            }
        });
    }

    void reset() {
        page = 0; ended = false; busy = false;
        List<ModuleEngine.Item> cached = current == null ? null
            : readListCache(current, cat, 1);
        if (cached != null && !cached.isEmpty()) {
            items.clear(); items.addAll(cached);
            page = 1;
            adapter.notifyDataSetChanged();
            status.setText(items.size() + " 个图集");
            loadBackdrop(items.get(0));
            preloadCovers(cached);
            refreshCurrent();
        } else {
            items.clear(); adapter.notifyDataSetChanged();
            loadMore();
        }
    }

    void loadMore() {
        if (busy || ended || current == null) return;
        busy = true; page++;
        topSpinner.setVisibility(View.VISIBLE);
        final int p = page; final String c = cat;
        final ModuleEngine.Module m = current;
        catalogPool.execute(() -> {
            try {
                List<ModuleEngine.Item> list = engine.catalog(m, p, c);
                writeListCache(m, c, p, list);
                ui.post(() -> {
                    busy = false; topSpinner.setVisibility(View.GONE);
                    if (m != current || !c.equals(cat)) return;
                    if (list.isEmpty()) { ended = true; status.setText("到底了"); return; }
                    items.addAll(list);
                    adapter.notifyDataSetChanged();
                    if (!items.isEmpty()) loadBackdrop(items.get(0));
                    status.setText(items.size() + " 个图集");
                });
            } catch (Exception e) {
                ui.post(() -> {
                    busy = false; topSpinner.setVisibility(View.GONE);
                    status.setText("加载失败");
                    Toast.makeText(this, "加载失败: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                });
            }
        });
    }

    void openAlbum(ModuleEngine.Item it) {
        topSpinner.setVisibility(View.VISIBLE);
        albumTitle = it.title; albumReferer = it.referer;
        albumDetailUrl = it.sourceId != null && it.sourceId.startsWith("http")
            ? it.sourceId : null;
        pool.execute(() -> {
            try {
                java.io.File df = new java.io.File(getCacheDir(),
                    "detail3_" + Integer.toHexString(
                        it.sourceId.hashCode()) + ".txt");
                List<String> urls = new ArrayList<>();
                List<ModuleEngine.Chapter> chs = new ArrayList<>();
                if (df.exists() && df.length() > 0) {
                    for (String line : java.nio.file.Files.readAllLines(
                            df.toPath()))
                        if (!line.trim().isEmpty()) urls.add(line.trim());
                }
                if (urls.isEmpty()) {
                    chs = engine.detail(current, it.sourceId);
                    for (ModuleEngine.Chapter ch : chs)
                        urls.add(engine.resolve(current, ch));
                    if (!urls.isEmpty())
                        java.nio.file.Files.write(df.toPath(),
                            String.join("\n", urls).getBytes("UTF-8"));
                }
                ui.post(() -> {
                    topSpinner.setVisibility(View.GONE);
                    if (urls.isEmpty()) {
                        Toast.makeText(this, "没取到图片", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    viewerUrls = urls; viewerIdx = 0;
                    viewer.setVisibility(View.VISIBLE);
                    showViewer();
                });
            } catch (Exception e) {
                ui.post(() -> {
                    topSpinner.setVisibility(View.GONE);
                    Toast.makeText(this, "打开失败: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                });
            }
        });
    }

    void buildViewer() {
        viewer = new FrameLayout(this);
        viewer.setBackgroundColor(Color.BLACK);
        viewer.setVisibility(View.GONE);
        viewerImg = new ImageView(this);
        viewerImg.setScaleType(ImageView.ScaleType.FIT_CENTER);
        viewer.addView(viewerImg, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        viewerWeb = new WebView(this);
        viewerWeb.getSettings().setJavaScriptEnabled(true);
        viewerWeb.getSettings().setDomStorageEnabled(true);
        viewerWeb.getSettings().setLoadWithOverviewMode(true);
        viewerWeb.getSettings().setUseWideViewPort(true);
        viewerWeb.getSettings().setBuiltInZoomControls(true);
        viewerWeb.getSettings().setDisplayZoomControls(false);
        viewerWeb.getSettings().setUserAgentString(
            "Mozilla/5.0 (Linux; Android 14; Redmi K60 Ultra) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36");
        viewerWeb.setVisibility(View.GONE);
        viewerWeb.setWebViewClient(new android.webkit.WebViewClient() {
            String lastErrorUrl = "";
            public boolean shouldOverrideUrlLoading(WebView view,
                    android.webkit.WebResourceRequest req) {
                String u = req.getUrl().toString();
                return !u.contains("photoShow");
            }
            public void onReceivedError(WebView view,
                    android.webkit.WebResourceRequest req,
                    android.webkit.WebResourceError err) {
                if (req.isForMainFrame()) {
                    String u = req.getUrl().toString();
                    if (!u.equals(lastErrorUrl)) {
                        lastErrorUrl = u;
                        view.postDelayed(() -> view.loadUrl(u), 2500);
                    }
                }
            }
            public void onPageFinished(WebView view, String url) {
                view.postDelayed(() -> {
                    try {
                        if (viewerIdx < 0 || viewerIdx >= viewerUrls.size())
                            return;
                        String cur = viewerUrls.get(viewerIdx);
                        if (!cur.equals(url)) return;
                        int w = view.getWidth(), h = view.getHeight();
                        if (w <= 0 || h <= 0) return;
                        Bitmap bmp = Bitmap.createBitmap(
                            w, h, Bitmap.Config.ARGB_8888);
                        android.graphics.Canvas canvas =
                            new android.graphics.Canvas(bmp);
                        view.draw(canvas);
                        java.io.File f = cacheFile(cur);
                        if (f != null) {
                            java.io.FileOutputStream out =
                                new java.io.FileOutputStream(f);
                            bmp.compress(Bitmap.CompressFormat.JPEG, 92, out);
                            out.close();
                        }
                        cache.put(cur, bmp);
                    } catch (Exception ignored) {}
                }, 1800);
            }
        });
        viewer.addView(viewerWeb, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.VERTICAL);
        topBar.setBackgroundColor(Color.argb(150, 0, 0, 0));
        topBar.setPadding(dp(12), dp(38), dp(12), dp(8));
        viewerTitle = new TextView(this);
        viewerTitle.setTextColor(Color.WHITE); viewerTitle.setTextSize(15);
        viewerTitle.setMaxLines(1);
        viewerCount = new TextView(this);
        viewerCount.setTextColor(Color.rgb(200, 200, 200)); viewerCount.setTextSize(12);
        topBar.addView(viewerTitle); topBar.addView(viewerCount);
        viewer.addView(topBar, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.CENTER);
        bottom.setBackgroundColor(Color.argb(150, 0, 0, 0));
        bottom.setPadding(dp(8), dp(8), dp(8), dp(12));
        Button dlOne = chip("下载本张");
        dlOne.setOnClickListener(v -> download(viewerIdx, viewerIdx));
        Button dlAll = chip("下载全部");
        dlAll.setOnClickListener(v -> download(0, viewerUrls.size() - 1));
        Button pdf = chip("导出PDF");
        pdf.setOnClickListener(v -> exportPdf());
        Button close = chip("关闭");
        close.setOnClickListener(v -> viewer.setVisibility(View.GONE));
        bottom.addView(dlOne); bottom.addView(dlAll);
        bottom.addView(pdf);
        bottom.addView(close);
        viewer.addView(bottom, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        View.OnTouchListener swipe = new View.OnTouchListener() {
            float downX, downY;
            public boolean onTouch(View v, MotionEvent e) {
                if (e.getAction() == MotionEvent.ACTION_DOWN) {
                    downX = e.getX(); downY = e.getY();
                }
                if (e.getAction() == MotionEvent.ACTION_UP) {
                    float dx = e.getX() - downX;
                    float dy = e.getY() - downY;
                    if (Math.abs(dx) > 70 && Math.abs(dx) > Math.abs(dy)) {
                        step(dx < 0 ? 1 : -1);
                        return true;
                    }
                    if (Math.abs(dy) > 70 && Math.abs(dy) > Math.abs(dx)) {
                        step(dy < 0 ? 1 : -1);
                        return true;
                    }
                }
                return v != viewerWeb;
            }
        };
        viewer.setOnTouchListener(swipe);
        viewerImg.setOnTouchListener(swipe);
        viewerWeb.setOnTouchListener(swipe);
        ((ViewGroup) getWindow().getDecorView()).addView(viewer,
            new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
    }

    long lastStepAt = 0;
    void step(int d) {
        long now = System.currentTimeMillis();
        if (now - lastStepAt < 350) return;
        lastStepAt = now;
        int n = viewerIdx + d;
        if (n < 0 || n >= viewerUrls.size()) return;
        viewerIdx = n;
        showViewer();
    }

    void fetchWholeAlbumWeb() {
        if (albumDetailUrl != null && !detailFetchPending) {
            detailFetchPending = true;
            capturedImages.clear();
            ui.post(() -> {
                ensureFetchWebs();
                if (!fetchWebs.isEmpty())
                    fetchWebs.get(0).loadUrl(albumDetailUrl);
            });
            return;
        }
        fetchQueue.clear();
        for (String u : viewerUrls) {
            java.io.File f = cacheFile(u);
            if (f == null || !f.exists() || f.length() == 0)
                fetchQueue.add(u);
        }
        fetchTotal = viewerUrls.size();
        fetchDone = fetchTotal - fetchQueue.size();
        if (fetchQueue.isEmpty()) return;
        ui.post(() -> {
            ensureFetchWebs();
            for (WebView w : fetchWebs) pumpFetchWeb(w);
        });
    }

    void ensureFetchWebs() {
        if (!fetchWebs.isEmpty() || viewer == null) return;
        for (int i = 0; i < 2; i++) {
            WebView w = new WebView(this);
            w.getSettings().setJavaScriptEnabled(true);
            w.getSettings().setDomStorageEnabled(true);
            w.getSettings().setLoadWithOverviewMode(true);
            w.getSettings().setUseWideViewPort(true);
            w.getSettings().setUserAgentString(
                "Mozilla/5.0 (Linux; Android 14; Redmi K60 Ultra) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36");
            w.setVisibility(View.INVISIBLE);
            w.setWebViewClient(new android.webkit.WebViewClient() {
                final java.util.Set<String> retried = new java.util.HashSet<>();
                public android.webkit.WebResourceResponse shouldInterceptRequest(
                        WebView view, android.webkit.WebResourceRequest req) {
                    return interceptCapture(req, albumDetailUrl);
                }
                public void onPageFinished(WebView view, String url) {
                    if (detailFetchPending && url.equals(albumDetailUrl)) {
                        view.postDelayed(() -> view.evaluateJavascript(
                            "(function(){var out=[];"
                            + "document.querySelectorAll('img').forEach("
                            + "function(im){if(im.naturalWidth>200)"
                            + "out.push(im.currentSrc||im.src);});"
                            + "return JSON.stringify(out);})()",
                            v -> {
                                detailFetchPending = false;
                                try {
                                    org.json.JSONArray arr =
                                        new org.json.JSONArray(
                                            String.valueOf(v));
                                    int idx = 0;
                                    for (int i = 0; i < arr.length()
                                            && idx < viewerUrls.size(); i++) {
                                        byte[] d = capturedImages.get(
                                            arr.getString(i));
                                        if (d == null || d.length < 30000)
                                            continue;
                                        String target = viewerUrls.get(idx++);
                                        java.io.File f = cacheFile(target);
                                        if (f != null && !f.exists())
                                            java.nio.file.Files.write(
                                                f.toPath(), d);
                                        cache.put(target, decode(d));
                                    }
                                } catch (Exception ignored) {}
                                fetchWholeAlbumWeb();
                            }), 2500);
                        return;
                    }
                    view.postDelayed(() -> {
                        view.evaluateJavascript(
                            "(function(){var n=0;document.querySelectorAll('img')"
                            + ".forEach(function(im){if(im.naturalWidth>200)n++;});"
                            + "return n;})()",
                            v -> {
                                int n = 0;
                                try { n = Integer.parseInt(
                                    String.valueOf(v).trim()); }
                                catch (Exception ignored) {}
                                if (n == 0 && !retried.contains(url)) {
                                    retried.add(url);
                                    view.postDelayed(
                                        () -> view.loadUrl(url), 2000);
                                    return;
                                }
                                if (n > 0) captureWebToCache(view, url);
                                fetchBusy.remove(url);
                                fetchDone++;
                                ui.post(() -> {
                                    if (viewer.getVisibility()
                                            == View.VISIBLE)
                                        viewerCount.setText(
                                            (viewerIdx + 1) + " / "
                                            + viewerUrls.size()
                                            + "  · 后台取图 " + fetchDone
                                            + "/" + fetchTotal);
                                });
                                pumpFetchWeb(view);
                            });
                    }, 1600);
                }
            });
            viewer.addView(w, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
            fetchWebs.add(w);
        }
    }

    void pumpFetchWeb(WebView w) {
        String u = fetchQueue.poll();
        if (u == null) return;
        fetchBusy.add(u);
        w.loadUrl(u);
    }

    void captureWebToCache(WebView view, String url) {
        try {
            int w = view.getWidth(), h = view.getHeight();
            if (w <= 0 || h <= 0) return;
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            view.draw(new android.graphics.Canvas(bmp));
            java.io.File f = cacheFile(url);
            if (f != null) {
                java.io.FileOutputStream out = new java.io.FileOutputStream(f);
                bmp.compress(Bitmap.CompressFormat.JPEG, 92, out);
                out.close();
            }
            cache.put(url, bmp);
        } catch (Exception ignored) {}
    }

    void preloadNeighbor(int idx) {
        if (idx < 0 || idx >= viewerUrls.size()) return;
        String u = viewerUrls.get(idx);
        if (webHosts.contains(hostOf(u))) return;
        java.io.File f = cacheFile(u);
        if (f != null && f.exists() && f.length() > 0) return;
        pool.execute(() -> {
            try {
                byte[] d = fetchImageSmart(u, albumReferer);
                if (f != null) java.nio.file.Files.write(f.toPath(), d);
            } catch (Exception ignored) {}
        });
    }

    void showViewer() {
        viewerTitle.setText(albumTitle);
        viewerCount.setText((viewerIdx + 1) + " / " + viewerUrls.size()
            + "  · 左右/上下滑切图");
        String url = viewerUrls.get(viewerIdx);
        viewerImg.setTag(url); viewerImg.setImageBitmap(null);
        java.io.File cf = cacheFile(url);
        boolean cached = cf != null && cf.exists() && cf.length() > 0;
        if (!cached && webHosts.contains(hostOf(url))) {
            fetchWholeAlbumWeb();
            // wait for background fetch instead of hammering the site
            viewerCount.setText((viewerIdx + 1) + " / " + viewerUrls.size()
                + "  · 取图中…");
            if (viewerWeb != null) viewerWeb.setVisibility(View.GONE);
            final String waitUrl = url;
            final int waitIdx = viewerIdx;
            pool.execute(() -> {
                for (int i = 0; i < 60; i++) {
                    java.io.File f = cacheFile(waitUrl);
                    if (f != null && f.exists() && f.length() > 0) {
                        ui.post(() -> {
                            if (viewerIdx == waitIdx) showViewer();
                        });
                        return;
                    }
                    try { Thread.sleep(500); } catch (Exception e) { return; }
                }
                ui.post(() -> {
                    if (viewerIdx != waitIdx) return;
                    viewerCount.setText((viewerIdx + 1) + " / "
                        + viewerUrls.size() + "  · 网页模式显示");
                    if (viewerWeb != null) {
                        viewerWeb.setVisibility(View.VISIBLE);
                        viewerWeb.loadUrl(waitUrl);
                    }
                });
            });
            return;
        }
        viewerCount.setText(viewerCount.getText() + "  取图中…");
        if (viewerWeb != null) viewerWeb.setVisibility(View.GONE);
        loadBitmap(url, viewerImg, albumReferer);
        preloadNeighbor(viewerIdx + 1);
        preloadNeighbor(viewerIdx - 1);
    }

    public void onBackPressed() {
        if (settingsPage != null && settingsPage.getVisibility() == View.VISIBLE)
            settingsPage.setVisibility(View.GONE);
        else if (viewer != null && viewer.getVisibility() == View.VISIBLE)
            viewer.setVisibility(View.GONE);
        else super.onBackPressed();
    }

    // ---- download to gallery ----
    void download(int from, int to) {
        if (viewerUrls.isEmpty()) return;
        Toast.makeText(this, "开始下载 " + (to - from + 1) + " 张…", Toast.LENGTH_SHORT).show();
        pool.execute(() -> {
            int ok = 0;
            for (int i = from; i <= to; i++) {
                try {
                    java.io.File cf = cacheFile(viewerUrls.get(i));
                    byte[] data = (cf != null && cf.exists() && cf.length() > 0)
                        ? java.nio.file.Files.readAllBytes(cf.toPath())
                        : fetchImageSmart(viewerUrls.get(i), albumReferer);
                    String name = sanitize(albumTitle) + "_" + (i + 1) + extOf(viewerUrls.get(i));
                    saveToGallery(name, data);
                    ok++;
                } catch (Exception ignored) {}
            }
            final int done = ok;
            ui.post(() -> Toast.makeText(this,
                "下载完成 " + done + " 张，已存相册 Pictures/小果图站",
                Toast.LENGTH_LONG).show());
        });
    }

    void exportPdf() {
        if (viewerUrls.isEmpty()) return;
        Toast.makeText(this, "开始导出 PDF " + viewerUrls.size() + " 张…",
            Toast.LENGTH_SHORT).show();
        pool.execute(() -> {
            int ok = 0;
            try {
                android.graphics.pdf.PdfDocument doc =
                    new android.graphics.pdf.PdfDocument();
                for (int i = 0; i < viewerUrls.size(); i++) {
                    try {
                        java.io.File cf = cacheFile(viewerUrls.get(i));
                        byte[] data = (cf != null && cf.exists()
                                && cf.length() > 0)
                            ? java.nio.file.Files.readAllBytes(cf.toPath())
                            : fetchImageSmart(viewerUrls.get(i), albumReferer);
                        Bitmap bmp = decode(data);
                        if (bmp == null) continue;
                        android.graphics.pdf.PdfDocument.PageInfo info =
                            new android.graphics.pdf.PdfDocument.PageInfo
                                .Builder(bmp.getWidth(), bmp.getHeight(), i + 1)
                                .create();
                        android.graphics.pdf.PdfDocument.Page page =
                            doc.startPage(info);
                        page.getCanvas().drawBitmap(bmp, 0, 0, null);
                        doc.finishPage(page);
                        bmp.recycle();
                        ok++;
                    } catch (Exception ignored) {}
                }
                String name = sanitize(albumTitle) + viewerUrls.size()
                    + "P.pdf";
                android.content.ContentValues cv =
                    new android.content.ContentValues();
                cv.put(android.provider.MediaStore.Downloads.DISPLAY_NAME,
                    name);
                cv.put(android.provider.MediaStore.Downloads.MIME_TYPE,
                    "application/pdf");
                cv.put(android.provider.MediaStore.Downloads.RELATIVE_PATH,
                    android.os.Environment.DIRECTORY_DOWNLOADS);
                android.net.Uri uri = getContentResolver().insert(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    cv);
                try (java.io.OutputStream fos =
                        getContentResolver().openOutputStream(uri)) {
                    doc.writeTo(fos);
                }
                doc.close();
                final int done = ok;
                ui.post(() -> Toast.makeText(this,
                    "PDF 导出完成 " + done + " 页，已保存到 Download/" + name,
                    Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                ui.post(() -> Toast.makeText(this,
                    "PDF 导出失败：" + e.getMessage(),
                    Toast.LENGTH_LONG).show());
            }
        });
    }

    String sanitize(String s) {
        String r = s.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return r.length() > 40 ? r.substring(0, 40) : (r.isEmpty() ? "image" : r);
    }

    String extOf(String url) {
        String u = url.toLowerCase();
        if (u.contains(".avif")) return ".avif";
        if (u.contains(".png")) return ".png";
        if (u.contains(".webp")) return ".webp";
        return ".jpg";
    }

    byte[] fetchBytes(String url, String referer) throws Exception {
        // 图片请求与列表请求用同一套完整浏览器头；被拒时自动换 Referer 有/无重试，
        // 不靠逐版猜。全部失败时把真实状态码抛出来，方便一眼定位。
        String ua = "Mozilla/5.0 (Linux; Android 14; Redmi K60 Ultra) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";
        String[] referers = (referer != null && !referer.isEmpty())
            ? new String[]{referer, null} : new String[]{null};
        int lastStatus = -1;
        for (String ref : referers) {
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestProperty("User-Agent", ua);
            conn.setRequestProperty("Accept", "image/avif,image/webp,image/png,image/jpeg,*/*");
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
            conn.setRequestProperty("sec-ch-ua", "\"Chromium\";v=\"120\", \"Google Chrome\";v=\"120\", \"Not=A?Brand\";v=\"99\"");
            conn.setRequestProperty("sec-ch-ua-mobile", "?1");
            conn.setRequestProperty("sec-ch-ua-platform", "\"Android\"");
            conn.setRequestProperty("Sec-Fetch-Dest", "image");
            conn.setRequestProperty("Sec-Fetch-Mode", "no-cors");
            conn.setRequestProperty("Sec-Fetch-Site", "same-site");
            if (ref != null) conn.setRequestProperty("Referer", ref);
            conn.setConnectTimeout(8000); conn.setReadTimeout(20000);
            conn.setInstanceFollowRedirects(true);
            lastStatus = conn.getResponseCode();
            if (lastStatus >= 200 && lastStatus < 300) {
                InputStream in = conn.getInputStream();
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[16384]; int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                in.close();
                return out.toByteArray();
            }
            conn.disconnect();
        }
        throw new Exception("HTTP " + lastStatus + " " + url);
    }

    void saveToGallery(String name, byte[] data) throws Exception {
        ContentValues v = new ContentValues();
        v.put(MediaStore.Images.Media.DISPLAY_NAME, name);
        v.put(MediaStore.Images.Media.MIME_TYPE,
            name.endsWith(".avif") ? "image/avif" : name.endsWith(".png") ? "image/png" : "image/jpeg");
        if (Build.VERSION.SDK_INT >= 29) {
            v.put(MediaStore.Images.Media.RELATIVE_PATH,
                Environment.DIRECTORY_PICTURES + "/小果图站");
            Uri uri = getContentResolver().insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
            OutputStream o = getContentResolver().openOutputStream(uri);
            o.write(data); o.close();
        } else {
            java.io.File dir = new java.io.File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "小果图站");
            dir.mkdirs();
            java.io.File f = new java.io.File(dir, name);
            OutputStream o = new java.io.FileOutputStream(f);
            o.write(data); o.close();
            v.put(MediaStore.Images.Media.DATA, f.getAbsolutePath());
            getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
        }
    }

    // ---- import module zip ----
    void pickZip() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.setType("application/zip");
        i.addCategory(Intent.CATEGORY_OPENABLE);
        startActivityForResult(i, 42);
    }

    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != 42 || res != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        pool.execute(() -> {
            try {
                InputStream in = getContentResolver().openInputStream(uri);
                ModuleEngine.Module m = engine.importZip(in);
                in.close();
                ui.post(() -> {
                    modules = engine.listModules();
                    Toast.makeText(this, "模块已安装: " + m.name, Toast.LENGTH_SHORT).show();
                    selectModule(m);
                });
            } catch (Exception e) {
                ui.post(() -> Toast.makeText(this,
                    "导入失败: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }

    java.io.File cacheFile(String url) {
        try {
            // photoShow tokens rotate every visit; key album images by
            // album + index so cached images survive re-entry
            String key = url;
            int vi = viewerUrls.indexOf(url);
            if (vi >= 0 && albumDetailUrl != null)
                key = albumDetailUrl + "#" + vi;
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] d = md.digest(key.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            java.io.File dir = new java.io.File(getCacheDir(), "images3");
            dir.mkdirs();
            return new java.io.File(dir, sb.toString());
        } catch (Exception e) { return null; }
    }

    Bitmap decode(byte[] data) {
        Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, data.length);
        if (bmp != null) return bmp;
        try {
            Class<?> dec = Class.forName("org.aomedia.avif.android.AvifDecoder");
            Class<?> infoCls = Class.forName("org.aomedia.avif.android.AvifDecoder$Info");
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocateDirect(data.length);
            buf.put(data); buf.flip();
            Boolean isAvif = (Boolean) dec.getMethod("isAvifImage",
                java.nio.ByteBuffer.class).invoke(null, buf);
            if (isAvif != null && isAvif) {
                Object info = infoCls.getDeclaredConstructor().newInstance();
                buf.rewind();
                Boolean ok = (Boolean) dec.getMethod("getInfo",
                    java.nio.ByteBuffer.class, int.class, infoCls)
                    .invoke(null, buf, data.length, info);
                int w = infoCls.getField("width").getInt(info);
                int h = infoCls.getField("height").getInt(info);
                if (ok != null && ok && w > 0 && h > 0) {
                    Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    buf.rewind();
                    Boolean done = (Boolean) dec.getMethod("decode",
                        java.nio.ByteBuffer.class, int.class, Bitmap.class)
                        .invoke(null, buf, data.length, out);
                    if (done != null && done) return out;
                }
            }
        } catch (Throwable t) { lastError = String.valueOf(t); }
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                android.graphics.ImageDecoder.Source src =
                    android.graphics.ImageDecoder.createSource(java.nio.ByteBuffer.wrap(data));
                return android.graphics.ImageDecoder.decodeBitmap(src,
                    (decoder, info, source) -> decoder.setAllocator(
                        android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE));
            } catch (Exception ignored) {}
        }
        return null;
    }

    void initWebFetcher() {
        webFetcher = new WebView(this);
        webFetcher.getSettings().setJavaScriptEnabled(true);
        webFetcher.getSettings().setUserAgentString(
            "Mozilla/5.0 (Linux; Android 14; Redmi K60 Ultra) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36");
        webFetcher.addJavascriptInterface(new Object() {
            @JavascriptInterface
            public void chunk(String id, String b64) {
                StringBuilder sb = webChunks.get(id);
                if (sb != null) sb.append(b64);
            }
            @JavascriptInterface
            public void done(String id, boolean ok) {
                if (ok) {
                    StringBuilder sb = webChunks.get(id);
                    if (sb != null) {
                        try { webResults.put(id, android.util.Base64.decode(sb.toString(), android.util.Base64.DEFAULT)); }
                        catch (Exception ignored) {}
                    }
                }
                java.util.concurrent.CountDownLatch l = webLatches.get(id);
                if (l != null) l.countDown();
            }
        }, "Bridge");
        webFetcher.setWebViewClient(new android.webkit.WebViewClient() {
            public void onPageFinished(WebView view, String url) { webReady = true; }
        });
        webFetcher.loadUrl("https://coserslove.com/");
    }

    void initPageFetcher() {
        pageFetcher = new WebView(this);
        pageFetcher.getSettings().setJavaScriptEnabled(true);
        pageFetcher.getSettings().setDomStorageEnabled(true);
        pageFetcher.getSettings().setUserAgentString(
            "Mozilla/5.0 (Linux; Android 14; Redmi K60 Ultra) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36");
        pageFetcher.addJavascriptInterface(new Object() {
            @JavascriptInterface
            public void chunk(String id, String part) {
                StringBuilder sb = pageChunks.get(id);
                if (sb != null) sb.append(part);
            }
            @JavascriptInterface
            public void done(String id) {
                java.util.concurrent.CountDownLatch l = pageLatches.get(id);
                if (l != null) l.countDown();
            }
        }, "PageBridge");
        pageFetcher.setWebViewClient(new android.webkit.WebViewClient() {
            public void onPageFinished(WebView view, String url) {
                if (url != null && url.startsWith(pageFetchUrl)) pageLoaded = true;
            }
            public android.webkit.WebResourceResponse shouldInterceptRequest(
                    WebView view, android.webkit.WebResourceRequest req) {
                try {
                    String u = req.getUrl().toString();
                    String accept = req.getRequestHeaders() == null ? ""
                        : String.valueOf(req.getRequestHeaders().get("Accept"));
                    String low = u.toLowerCase();
                    boolean skip = low.contains("challenges.cloudflare.com")
                        || low.contains(".js") || low.contains(".css")
                        || low.contains(".woff") || low.contains(".ttf")
                        || accept.contains("text/html");
                    if (req.isForMainFrame() || skip) return null;
                    HttpURLConnection conn =
                        (HttpURLConnection) new URL(u).openConnection();
                    conn.setRequestProperty("User-Agent",
                        "Mozilla/5.0 (Linux; Android 14; Redmi K60 Ultra) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36");
                    String cookie = android.webkit.CookieManager.getInstance()
                        .getCookie(u);
                    if (cookie != null) conn.setRequestProperty("Cookie", cookie);
                    if (pageFetchUrl != null)
                        conn.setRequestProperty("Referer", pageFetchUrl);
                    conn.setConnectTimeout(8000); conn.setReadTimeout(20000);
                    if (conn.getResponseCode() < 200
                            || conn.getResponseCode() >= 300) return null;
                    InputStream in = conn.getInputStream();
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[16384]; int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    in.close();
                    byte[] data = out.toByteArray();
                    if (!isImageData(data)) return null;
                    capturedImages.put(u, data);
                    String mime = conn.getContentType();
                    if (mime == null || !mime.startsWith("image"))
                        mime = "image/jpeg";
                    return new android.webkit.WebResourceResponse(
                        mime.split(";")[0], null,
                        new java.io.ByteArrayInputStream(data));
                } catch (Exception e) { return null; }
            }
        });
    }

    void initTextFetcher() {
        textFetcher = new WebView(this);
        textFetcher.getSettings().setJavaScriptEnabled(true);
        textFetcher.getSettings().setDomStorageEnabled(true);
        textFetcher.getSettings().setUserAgentString(
            "Mozilla/5.0 (Linux; Android 14; Redmi K60 Ultra) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36");
        textFetcher.addJavascriptInterface(new Object() {
            @JavascriptInterface
            public void chunk(String id, String part) {
                StringBuilder sb = pageChunks.get(id);
                if (sb != null) sb.append(part);
            }
            @JavascriptInterface
            public void done(String id) {
                java.util.concurrent.CountDownLatch l = pageLatches.get(id);
                if (l != null) l.countDown();
            }
        }, "PageBridge");
        textFetcher.setWebViewClient(new android.webkit.WebViewClient() {
            public void onPageFinished(WebView view, String url) {
                String t = view.getTitle();
                boolean challenge = t != null && (t.contains("稍候")
                    || t.contains("moment") || t.contains("验证"));
                view.setAlpha(challenge ? 1f : 0f);
                view.setLayoutParams(new FrameLayout.LayoutParams(
                    challenge ? ViewGroup.LayoutParams.MATCH_PARENT : 1,
                    challenge ? ViewGroup.LayoutParams.MATCH_PARENT : 1));
                if (challenge) view.bringToFront();
                if (t != null && (t.contains("稍候")
                        || t.contains("moment"))) return;
                if (url != null && url.startsWith(textFetchUrl))
                    textLoaded = true;
            }
        });
        textFetcher.setVisibility(View.GONE);
        textFetcher.setAlpha(0f);
        frame.addView(textFetcher, new FrameLayout.LayoutParams(1, 1));
    }

    synchronized String fetchTextViaWebView(String url) throws Exception {
        textFetchUrl = url; textLoaded = false;
        ui.post(() -> {
            textFetcher.setVisibility(View.VISIBLE);
            textFetcher.loadUrl(url);
        });
        for (int i = 0; i < 450 && !textLoaded; i++) Thread.sleep(200);
        ui.post(() -> textFetcher.setVisibility(View.GONE));
        if (!textLoaded) throw new Exception("page load timeout");
        Thread.sleep(1200);
        final String id = String.valueOf(System.nanoTime());
        pageChunks.put(id, new StringBuilder());
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        pageLatches.put(id, latch);
        final String js = "(function(){var h=document.documentElement.outerHTML;"
            + "for(var j=0;j<h.length;j+=50000){PageBridge.chunk('" + id + "',h.slice(j,j+50000));}"
            + "PageBridge.done('" + id + "');})()";
        ui.post(() -> textFetcher.evaluateJavascript(js, null));
        if (!latch.await(20, java.util.concurrent.TimeUnit.SECONDS))
            throw new Exception("page extract timeout");
        String html = pageChunks.remove(id).toString();
        pageLatches.remove(id);
        if (html.contains("Just a moment") || html.contains("请稍候") || html.length() < 200)
            throw new Exception("page blocked");
        return html;
    }

    static boolean isImageData(byte[] d) {
        if (d == null || d.length < 12) return false;
        if ((d[0] & 0xFF) == 0xFF && (d[1] & 0xFF) == 0xD8) return true; // jpeg
        if ((d[0] & 0xFF) == 0x89 && d[1] == 'P' && d[2] == 'N' && d[3] == 'G')
            return true; // png
        if (d[0] == 'G' && d[1] == 'I' && d[2] == 'F') return true; // gif
        if (d[0] == 'R' && d[1] == 'I' && d[2] == 'F' && d[3] == 'F'
                && d[8] == 'W' && d[9] == 'E' && d[10] == 'B' && d[11] == 'P')
            return true; // webp
        String head = new String(d, 4, 8, java.nio.charset.StandardCharsets.US_ASCII);
        return head.contains("ftyp"); // avif/heic
    }

    static final java.util.concurrent.Semaphore fetchGate =
        new java.util.concurrent.Semaphore(4);
    byte[] fetchImageSmart(String url, String referer) throws Exception {
        if (!fetchGate.tryAcquire(25,
                java.util.concurrent.TimeUnit.SECONDS))
            throw new Exception("取图排队超时");
        try {
            return fetchImageSmartInner(url, referer);
        } catch (Exception e) {
            throw e;
        } finally { fetchGate.release(); }
    }
    byte[] fetchCover(String url, String referer) throws Exception {
        return fetchImageSmartInner(url, referer);
    }
    byte[] fetchImageSmartInner(String url, String referer) throws Exception {
        StringBuilder errs = new StringBuilder();
        try {
            byte[] d = fetchBytes(url, referer);
            if (isImageData(d)) return d;
            errs.append("直连非图片(").append(d.length).append("B) ");
        } catch (Exception e1) { errs.append("直连:").append(e1.getMessage()).append(' '); }
        try {
            byte[] d = fetchViaWebView(url);
            if (isImageData(d)) return d;
            errs.append("引擎非图片(").append(d.length).append("B) ");
        } catch (Exception e2) { errs.append("引擎:").append(e2.getMessage()).append(' '); }
        try {
            byte[] d = fetchImageViaPage(url, referer);
            if (isImageData(d)) return d;
            errs.append("同源非图片(").append(d.length).append("B)");
        } catch (Exception e3) { errs.append("同源:").append(e3.getMessage()); }
        throw new Exception(errs.toString());
    }

    // last resort: open the image page itself in the browser engine,
    // let its own scripts render/decrypt, then read the biggest img
    synchronized byte[] fetchImageViaPage(String url, String referer) throws Exception {
        ui.post(() -> {
            pageFetcher.measure(
                View.MeasureSpec.makeMeasureSpec(1080,
                    View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2400,
                    View.MeasureSpec.EXACTLY));
            pageFetcher.layout(0, 0, 1080, 2400);
            pageFetchUrl = url; pageLoaded = false;
            pageFetcher.loadUrl(url);
        });
        for (int i = 0; i < 75 && !pageLoaded; i++) Thread.sleep(200);
        if (!pageLoaded) throw new Exception("image page load timeout");
        // if a verification page rendered instead of the image,
        // show it in front and wait for it to pass; never
        // screenshot the verification page as if it were the image
        for (int w = 0; w < 60; w++) {
            final String[] ttl = new String[1];
            java.util.concurrent.CountDownLatch tl =
                new java.util.concurrent.CountDownLatch(1);
            ui.post(() -> { ttl[0] = pageFetcher.getTitle(); tl.countDown(); });
            tl.await(5, java.util.concurrent.TimeUnit.SECONDS);
            String t = ttl[0] == null ? "" : ttl[0];
            boolean challenge = t.contains("稍候") || t.contains("moment")
                || t.contains("验证") || t.contains("Just a moment");
            if (!challenge) break;
            if (w == 0) ui.post(() -> {
                pageFetcher.setAlpha(1f);
                pageFetcher.setLayoutParams(new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
                pageFetcher.bringToFront();
            });
            if (w == 59) {
                ui.post(() -> {
                    pageFetcher.setAlpha(0f);
                    pageFetcher.setLayoutParams(
                        new FrameLayout.LayoutParams(1, 1));
                });
                throw new Exception("验证未通过");
            }
            Thread.sleep(1000);
        }
        ui.post(() -> {
            pageFetcher.setAlpha(0f);
            pageFetcher.setLayoutParams(new FrameLayout.LayoutParams(1, 1));
            pageFetcher.measure(
                View.MeasureSpec.makeMeasureSpec(1080,
                    View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2400,
                    View.MeasureSpec.EXACTLY));
            pageFetcher.layout(0, 0, 1080, 2400);
        });
        Thread.sleep(1500);
        final Bitmap[] shot = new Bitmap[1];
        java.util.concurrent.CountDownLatch latch =
            new java.util.concurrent.CountDownLatch(1);
        ui.post(() -> {
            shot[0] = Bitmap.createBitmap(1080, 2400,
                Bitmap.Config.ARGB_8888);
            pageFetcher.draw(new android.graphics.Canvas(shot[0]));
            latch.countDown();
        });
        latch.await(10, java.util.concurrent.TimeUnit.SECONDS);
        // trim black bars top/bottom
        int top = 0, bottom = 2399;
        int[] row = new int[1080];
        while (top < 2000) {
            shot[0].getPixels(row, 0, 1080, 0, top, 1080, 1);
            long sum = 0;
            for (int px : row) sum += ((px >> 16) & 255)
                + ((px >> 8) & 255) + (px & 255);
            if (sum / 1080 > 15) break;
            top += 2;
        }
        while (bottom > top + 100) {
            shot[0].getPixels(row, 0, 1080, 0, bottom, 1080, 1);
            long sum = 0;
            for (int px : row) sum += ((px >> 16) & 255)
                + ((px >> 8) & 255) + (px & 255);
            if (sum / 1080 > 15) break;
            bottom -= 2;
        }
        Bitmap crop = Bitmap.createBitmap(shot[0], 0, top, 1080,
            bottom - top);
        java.io.ByteArrayOutputStream out =
            new java.io.ByteArrayOutputStream();
        crop.compress(Bitmap.CompressFormat.JPEG, 90, out);
        return out.toByteArray();
    }

    byte[] fetchViaWebView(String url) throws Exception {
        for (int i = 0; i < 50 && !webReady; i++) Thread.sleep(200);
        if (!webReady) throw new Exception("webview not ready");
        final String id = String.valueOf(System.nanoTime());
        webChunks.put(id, new StringBuilder());
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        webLatches.put(id, latch);
        final String js = "fetch(" + org.json.JSONObject.quote(url) + ")"
            + ".then(r=>{if(!r.ok)throw new Error(r.status);return r.arrayBuffer();})"
            + ".then(buf=>{var bytes=new Uint8Array(buf);var bin='';"
            + "for(var i=0;i<bytes.length;i+=32768){bin+=String.fromCharCode.apply(null,bytes.subarray(i,i+32768));}"
            + "var b64=btoa(bin);"
            + "for(var j=0;j<b64.length;j+=100000){Bridge.chunk('" + id + "',b64.slice(j,j+100000));}"
            + "Bridge.done('" + id + "',true);})"
            + ".catch(e=>Bridge.done('" + id + "',false));";
        ui.post(() -> webFetcher.evaluateJavascript(js, null));
        if (!latch.await(6, java.util.concurrent.TimeUnit.SECONDS))
            throw new Exception("webview fetch timeout");
        byte[] data = webResults.remove(id);
        webChunks.remove(id); webLatches.remove(id);
        if (data == null || data.length == 0) throw new Exception("webview fetch failed");
        return data;
    }

    java.io.File thumbFile(String url) {
        java.io.File f = cacheFile(url);
        if (f == null) return null;
        java.io.File dir = new java.io.File(getCacheDir(), "thumbs");
        dir.mkdirs();
        return new java.io.File(dir, f.getName() + ".jpg");
    }

    Bitmap decodeThumb(String url, byte[] data) {
        Bitmap bmp = decode(data);
        if (bmp == null) return null;
        int w = bmp.getWidth(), h = bmp.getHeight();
        if (w > 360) {
            Bitmap small = Bitmap.createScaledBitmap(bmp, 360, h * 360 / w, true);
            try {
                java.io.File tf = thumbFile(url);
                if (tf != null) {
                    java.io.FileOutputStream out = new java.io.FileOutputStream(tf);
                    small.compress(Bitmap.CompressFormat.JPEG, 80, out);
                    out.close();
                }
            } catch (Exception ignored) {}
            return small;
        }
        return bmp;
    }

    void loadBitmap(String url, ImageView img, String referer) {
        if (url == null || url.isEmpty()) return;
        Object tagTop = img.getTag();
        Bitmap cached = cache.get(url);
        if (cached != null) {
            boolean isCover = tagTop != null && tagTop.toString().contains("|cover|");
            img.setImageBitmap(isCover ? coverBitmap(url, cached) : cached);
            return;
        }
        final int gen = coverGen;
        pool.execute(() -> {
            try {
                if (gen != coverGen) return;
                Object tag0 = img.getTag();
                boolean isCover0 = tag0 != null && tag0.toString().contains("|cover|");
                if (isCover0) {
                    java.io.File tf = thumbFile(url);
                    if (tf != null && tf.exists() && tf.length() > 0) {
                        Bitmap tb = BitmapFactory.decodeFile(tf.getPath());
                        if (tb != null) {
                            cache.put(url, tb);
                            ui.post(() -> {
                                Object tag = img.getTag();
                                if (tag != null && tag.toString().startsWith(url))
                                    img.setImageBitmap(coverBitmap(url, tb));
                            });
                            return;
                        }
                    }
                }
                java.io.File f = cacheFile(url);
                byte[] data = null;
                if (f != null && f.exists() && f.length() > 0) {
                    data = java.nio.file.Files.readAllBytes(f.toPath());
                    if (!isImageData(data)) { f.delete(); data = null; }
                }
                if (data == null) {
                    data = isCover0 ? fetchCover(url, referer)
                        : fetchImageSmart(url, referer);
                    if (f != null) {
                        try { java.nio.file.Files.write(f.toPath(), data); }
                        catch (Exception ignored) {}
                    }
                }
                Object tag1 = img.getTag();
                boolean isCover1 = tag1 != null && tag1.toString().contains("|cover|");
                Bitmap bmp = isCover1 ? decodeThumb(url, data) : decode(data);
                if (!isCover1) {
                    final int len = data == null ? 0 : data.length;
                    final String msg = bmp == null
                        ? "解码失败 " + len + "B"
                        : "已取图 " + len + "B " + bmp.getWidth()
                            + "x" + bmp.getHeight();
                    ui.post(() -> viewerCount.setText(
                        (viewerIdx + 1) + " / " + viewerUrls.size()
                            + "  · " + msg));
                }
                if (bmp != null) {
                    cache.put(url, bmp);
                    ui.post(() -> {
                        Object tag = img.getTag();
                        if (tag != null && tag.toString().startsWith(url)) {
                            boolean isCover = tag.toString().contains("|cover|");
                            img.setImageBitmap(isCover ? coverBitmap(url, bmp) : bmp);
                        }
                    });
                }
            } catch (Exception e) {
                Object tag = img.getTag();
                boolean isCover = tag != null && tag.toString().contains("|cover|");
                if (isCover && !coverDiagShown) {
                    coverDiagShown = true;
                    final String msg = "封面失败: " + e.getMessage()
                        + " | " + url;
                    ui.post(() -> {
                        status.setText(msg);
                        Toast.makeText(this, msg,
                            Toast.LENGTH_LONG).show();
                    });
                }
                if (!isCover) {
                    markWebHost(url);
                    ui.post(() -> {
                        viewerCount.setText((viewerIdx + 1) + " / "
                            + viewerUrls.size() + "  · 网页模式显示");
                        if (viewerWeb != null) {
                            viewerWeb.setVisibility(View.VISIBLE);
                            viewerWeb.loadUrl(url);
                        }
                        fetchWholeAlbumWeb();
                    });
                }
            }
        });
    }
}
