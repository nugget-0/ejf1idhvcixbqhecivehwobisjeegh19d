package com.nugget.aegis;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Built-in browser. Aegis never blocks its own package, so this screen enforces the rules itself:
 * it asks AegisService whether browsing is allowed (limits, lock, downtime, blocked apps) and
 * whether each site is allowed. If the service is off, the browser stays shut.
 */
public class BrowserActivity extends Activity {

    static final int BG = Color.parseColor("#0b1221"), YELLOW = Color.parseColor("#7aa7ff"),
            TEXT = Color.WHITE, DIM = Color.parseColor("#8fa2c6"), CARD = Color.parseColor("#1a2540");

    /** True while the browser is on screen; AegisService counts that time as "Aegis Browser". */
    static volatile boolean visible;

    static final String KEY_SAVED = "browser_saved";
    static final String KEY_HISTORY = "browser_history";
    static final String KEY_TABS = "browser_tabs";
    static final String KEY_TAB = "browser_tab";
    static final int MAX_HISTORY = 200;
    static final int PICK_FILE = 7;

    // Not a real site: shouldInterceptRequest answers it with our own homepage.
    static final String HOME_HOST = "home.aegis.invalid";
    static final String HOME = "https://" + HOME_HOST + "/";

    static class Tab {
        WebView web;            // null until the tab is first looked at
        String url = HOME, title = "Home";
        boolean desktop;
    }

    SharedPreferences prefs;
    final List<Tab> tabs = new ArrayList<>();
    int cur;
    LinearLayout root;
    FrameLayout holder;
    EditText address;
    ProgressBar progress;
    Button tabsBtn;
    LinearLayout blockScreen;
    TextView blockReason;
    Button askBtn;
    boolean blocked;
    volatile boolean refuseAll;   // read by WebView's network thread
    final Handler timer = new Handler(Looper.getMainLooper());
    final Runnable ruleCheck = new Runnable() {
        @Override
        public void run() {
            applyRules();
            timer.postDelayed(this, 2000);
        }
    };
    View fullView;
    WebChromeClient.CustomViewCallback fullCallback;
    ValueCallback<Uri[]> fileCallback;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("aegis_browser", MODE_PRIVATE);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        address = new EditText(this);
        address.setHint("Search or type a link");
        address.setHintTextColor(DIM);
        address.setTextColor(TEXT);
        address.setTextSize(15);
        address.setSingleLine(true);
        address.setSelectAllOnFocus(true);
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setImeOptions(EditorInfo.IME_ACTION_GO);
        address.setBackground(rounded(CARD, dp(20)));
        address.setPadding(dp(16), dp(10), dp(16), dp(10));
        address.setOnEditorActionListener((v, id, e) -> {
            go(address.getText().toString());
            return true;
        });
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.setMargins(dp(8), dp(6), dp(8), dp(6));
        root.addView(address, alp);

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setProgressTintList(android.content.res.ColorStateList.valueOf(YELLOW));
        progress.setVisibility(View.INVISIBLE);
        root.addView(progress, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)));

        holder = new FrameLayout(this);
        // Takes focus on launch so the keyboard doesn't pop up by itself
        holder.setFocusableInTouchMode(true);
        root.addView(holder, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        barButton(bar, "◀", "Back", v -> { if (web().canGoBack()) web().goBack(); });
        barButton(bar, "▶", "Forward", v -> { if (web().canGoForward()) web().goForward(); });
        barButton(bar, "⟳", "Reload", v -> web().reload());
        barButton(bar, "⌂", "Home", v -> web().loadUrl(HOME));
        tabsBtn = barButton(bar, "1", "Tabs", v -> showTabs());
        barButton(bar, "⋮", "Menu", v -> showMenu());
        root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)));

        FrameLayout screen = new FrameLayout(this);
        screen.addView(root);
        screen.addView(makeBlockScreen());
        setContentView(screen);
        refuseAll = reasonNow() != null;
        restoreTabs();
        applyRules();
        holder.requestFocus();
    }

    // ---------------- Aegis rules ----------------

    View makeBlockScreen() {
        blockScreen = new LinearLayout(this);
        blockScreen.setOrientation(LinearLayout.VERTICAL);
        blockScreen.setGravity(Gravity.CENTER);
        blockScreen.setBackgroundColor(BG);
        blockScreen.setPadding(dp(24), dp(24), dp(24), dp(24));
        blockScreen.setClickable(true);   // taps must not reach the page underneath
        blockScreen.setVisibility(View.GONE);

        TextView title = new TextView(this);
        title.setText("🛡️\nBlocked by Aegis");
        title.setTextColor(TEXT);
        title.setTextSize(26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        blockScreen.addView(title);

        blockReason = new TextView(this);
        blockReason.setTextColor(DIM);
        blockReason.setTextSize(17);
        blockReason.setGravity(Gravity.CENTER);
        blockReason.setPadding(0, dp(10), 0, dp(20));
        blockScreen.addView(blockReason);

        askBtn = new Button(this);
        askBtn.setText("Ask for more time");
        askBtn.setOnClickListener(v -> {
            String token = getSharedPreferences("aegis", MODE_PRIVATE).getString("deviceToken", null);
            if (token == null) { toast("Not set up yet"); return; }
            askBtn.setEnabled(false);
            new Thread(() -> {
                boolean ok = Net.INSTANCE.requestTime(token, AegisService.BROWSER_PKG,
                        AegisService.BROWSER_LABEL, 15).optInt("_status", -1) == 200;
                runOnUiThread(() -> {
                    toast(ok ? "Asked for 15 more minutes" : "Couldn't reach the server");
                    if (!ok) askBtn.setEnabled(true);
                });
            }).start();
        });
        blockScreen.addView(askBtn);

        Button close = new Button(this);
        close.setText("Close");
        close.setOnClickListener(v -> finish());
        blockScreen.addView(close);
        return blockScreen;
    }

    /** Null = browsing is allowed right now. */
    static String reasonNow() {
        AegisService s = AegisService.instance;
        return s == null ? "Turn on blocking (Accessibility) in Aegis to use the browser" : s.browserReason();
    }

    void applyRules() {
        String why = reasonNow();
        refuseAll = why != null;
        if (why != null) {
            blockReason.setText(why);
            // Extra time can't switch the browser on, so don't offer it then
            askBtn.setVisibility(AegisService.instance == null || why.equals(AegisService.BROWSER_OFF)
                    ? View.GONE : View.VISIBLE);
            if (!blocked) {
                blocked = true;
                exitFullscreen();
                hideKeyboard();
                askBtn.setEnabled(true);
                web().onPause();
                root.setVisibility(View.GONE);
                blockScreen.setVisibility(View.VISIBLE);
            }
            return;
        }
        if (blocked) {
            blocked = false;
            blockScreen.setVisibility(View.GONE);
            root.setVisibility(View.VISIBLE);
            web().onResume();
            web().reload();   // requests made while blocked were refused
        }
        // A site added to the block list while it's already open
        String site = blockedSite(tab().url);
        if (site != null) kickToHome(tab(), site);
    }

    /** The block-list entry a page matches, or null. Same "contains" rule as for other browsers. */
    static String blockedSite(String url) {
        AegisService s = AegisService.instance;
        if (s == null || url == null || isHome(url)) return null;
        String hit = s.blockedSite(url);
        return hit != null ? hit : s.blockedSite(Uri.decode(url));
    }

    void kickToHome(Tab t, String site) {
        t.url = HOME;
        t.title = "Home";
        if (t.web != null) {
            t.web.stopLoading();
            t.web.loadUrl(HOME);
        }
        toast("“" + site + "” is blocked by Aegis");
    }

    static WebResourceResponse refused() {
        return new WebResourceResponse("text/plain", "utf-8", 403, "Blocked by Aegis", null,
                new ByteArrayInputStream(new byte[0]));
    }

    // ---------------- tabs ----------------

    Tab tab() { return tabs.get(cur); }

    WebView web() { return tab().web; }

    void restoreTabs() {
        JSONArray a = array(KEY_TABS);
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) continue;
            Tab t = new Tab();
            t.url = o.optString("u", HOME);
            t.title = o.optString("t", "Tab");
            tabs.add(t);
        }
        if (tabs.isEmpty()) tabs.add(new Tab());
        select(Math.max(0, Math.min(prefs.getInt(KEY_TAB, 0), tabs.size() - 1)));
    }

    void saveTabs() {
        JSONArray a = new JSONArray();
        for (Tab t : tabs) a.put(entry(t.title, t.url));
        prefs.edit().putString(KEY_TABS, a.toString()).putInt(KEY_TAB, cur).apply();
    }

    void newTab(String url) {
        Tab t = new Tab();
        t.url = url;
        tabs.add(t);
        select(tabs.size() - 1);
    }

    void select(int i) {
        if (cur < tabs.size() && tab().web != null) tab().web.onPause();
        cur = i;
        Tab t = tab();
        holder.removeAllViews();
        progress.setVisibility(View.INVISIBLE);
        if (t.web == null) {
            t.web = makeWeb(t);
            t.web.loadUrl(t.url);
        }
        holder.addView(t.web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (!blocked) t.web.onResume();
        showAddress();
        tabsBtn.setText(String.valueOf(tabs.size()));
        saveTabs();
    }

    void closeTab(int i) {
        Tab t = tabs.remove(i);
        if (t.web != null) {
            holder.removeView(t.web);
            t.web.destroy();
            t.web = null;
        }
        if (tabs.isEmpty()) tabs.add(new Tab());
        int next = i < cur ? cur - 1 : cur;
        select(Math.max(0, Math.min(next, tabs.size() - 1)));
    }

    void showTabs() {
        String[] names = new String[tabs.size()];
        for (int i = 0; i < names.length; i++) names[i] = (i == cur ? "● " : "") + tabs.get(i).title;
        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle("Tabs (hold one to close it)")
                .setItems(names, (x, which) -> select(which))
                .setPositiveButton("New tab", (x, w) -> newTab(HOME))
                .setNegativeButton("Close this tab", (x, w) -> closeTab(cur))
                .create();
        d.show();
        d.getListView().setOnItemLongClickListener((p, v, pos, id) -> {
            d.dismiss();
            closeTab(pos);
            return true;
        });
    }

    // ---------------- web view ----------------

    WebView makeWeb(Tab t) {
        WebView w = new WebView(this);
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);

        w.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                if (r.isForMainFrame() && HOME_HOST.equals(r.getUrl().getHost())) {
                    return new WebResourceResponse("text/html", "utf-8",
                            new ByteArrayInputStream(homeHtml().getBytes(StandardCharsets.UTF_8)));
                }
                if (refuseAll) return refused();
                // Pages are checked by full link; things inside a page (embeds etc.) by site name
                String check = r.isForMainFrame() ? r.getUrl().toString() : r.getUrl().getHost();
                return blockedSite(check) != null ? refused() : null;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                String site = r.isForMainFrame() ? blockedSite(r.getUrl().toString()) : null;
                if (site != null) {
                    toast("“" + site + "” is blocked by Aegis");
                    return true;
                }
                String scheme = r.getUrl().getScheme();
                if ("http".equals(scheme) || "https".equals(scheme) || "about".equals(scheme)
                        || "blob".equals(scheme) || "data".equals(scheme)) return false;
                // Links meant for other apps (tel:, mailto:, intent:…) only work if you tapped them
                if (r.hasGesture()) openOutside(r.getUrl());
                return true;
            }

            @Override
            public void onPageStarted(WebView v, String url, Bitmap icon) {
                String site = blockedSite(url);
                if (site != null) { kickToHome(t, site); return; }
                t.url = url;
                if (isCurrent(t)) showAddress();
            }

            @Override
            public void doUpdateVisitedHistory(WebView v, String url, boolean reload) {
                String site = blockedSite(url);
                if (site != null) { kickToHome(t, site); return; }
                t.url = url;   // also catches sites that change pages without reloading
                if (isCurrent(t)) showAddress();
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                if (blockedSite(url) != null) return;
                t.url = url;
                t.title = isHome(url) ? "Home" : TextUtils.isEmpty(v.getTitle()) ? url : v.getTitle();
                if (url.startsWith("http") && !isHome(url)) addHistory(t.title, url);
                saveTabs();
            }

            @Override
            public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) {
                // The page crashed or ran out of memory: drop that page, not the whole app
                holder.removeView(v);
                v.destroy();
                t.web = null;
                if (isCurrent(t)) {
                    t.url = HOME;
                    toast("That page crashed");
                    select(cur);
                }
                return true;
            }
        });

        w.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView v, int p) {
                if (!isCurrent(t)) return;
                progress.setProgress(p);
                progress.setVisibility(p >= 100 ? View.INVISIBLE : View.VISIBLE);
            }

            @Override
            public void onShowCustomView(View v, CustomViewCallback cb) {
                if (fullView != null || blocked) { cb.onCustomViewHidden(); return; }
                fullView = v;
                fullCallback = cb;
                v.setBackgroundColor(Color.BLACK);
                addContentView(v, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                root.setVisibility(View.GONE);
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN
                        | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
            }

            @Override
            public void onHideCustomView() { exitFullscreen(); }

            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                try {
                    Intent i = params.createIntent();
                    if (params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    }
                    startActivityForResult(i, PICK_FILE);
                    return true;
                } catch (Exception e) {
                    fileCallback = null;
                    toast("Can't open the file picker");
                    return false;
                }
            }
        });

        w.setDownloadListener((url, ua, disposition, mime, size) -> askDownload(url, ua, disposition, mime));

        w.setOnLongClickListener(v -> {
            WebView.HitTestResult hit = w.getHitTestResult();
            if (hit.getType() != WebView.HitTestResult.SRC_ANCHOR_TYPE) return false;
            String link = hit.getExtra();
            if (link == null || !link.startsWith("http")) return false;
            new AlertDialog.Builder(this)
                    .setTitle(link)
                    .setItems(new String[]{"Open in new tab", "Share link"}, (d, which) -> {
                        if (which == 0) newTab(link); else share(link);
                    }).show();
            return true;
        });
        return w;
    }

    boolean isCurrent(Tab t) { return cur < tabs.size() && tab() == t; }

    static boolean isHome(String url) { return url != null && url.startsWith(HOME); }

    void showAddress() {
        if (address.hasFocus()) return;   // don't overwrite what's being typed
        address.setText(isHome(tab().url) ? "" : tab().url);
    }

    void go(String raw) {
        String s = raw.trim();
        hideKeyboard();
        if (s.isEmpty()) return;
        if (s.regionMatches(true, 0, "javascript:", 0, 11)) { runBookmarklet(s); return; }
        web().loadUrl(toUrl(s));
    }

    static String toUrl(String s) {
        String low = s.toLowerCase(java.util.Locale.ROOT);
        if (low.startsWith("http://") || low.startsWith("https://")) return s;
        boolean link = !s.contains(" ")
                && s.matches("(?i)(localhost|\\d{1,3}(\\.\\d{1,3}){3}|([\\p{L}\\p{N}-]+\\.)+\\p{L}{2,})(:\\d+)?([/?#].*)?");
        if (!link) return "https://www.google.com/search?q=" + Uri.encode(s);
        boolean local = low.startsWith("localhost") || s.matches("\\d{1,3}(\\.\\d{1,3}){3}.*");
        return (local ? "http://" : "https://") + s;
    }

    void runBookmarklet(String js) {
        String code = js.substring(11);
        // Bookmarklets are often %-encoded; Uri.decode leaves "+" alone, unlike URLDecoder
        if (code.matches("(?s).*%[0-9a-fA-F]{2}.*")) code = Uri.decode(code);
        web().evaluateJavascript(code, null);
        showAddress();
    }

    void openOutside(Uri u) {
        try {
            if ("intent".equals(u.getScheme())) {
                // Never launch what a page packed into an intent: link, just use its web fallback
                String back = Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME)
                        .getStringExtra("browser_fallback_url");
                if (back != null && back.startsWith("http")) web().loadUrl(back);
                else toast("That link needs another app");
                return;
            }
            startActivity(new Intent(Intent.ACTION_VIEW, u).addCategory(Intent.CATEGORY_BROWSABLE));
        } catch (Exception e) {
            toast("No app can open that link");
        }
    }

    void askDownload(String url, String ua, String disposition, String mime) {
        if (!url.startsWith("http")) { toast("Can't download this kind of file (blob/data) yet"); return; }
        String name = URLUtil.guessFileName(url, disposition, mime);
        new AlertDialog.Builder(this)
                .setTitle("Download?")
                .setMessage(name)
                .setPositiveButton("Download", (d, w) -> {
                    try {
                        DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
                        r.setMimeType(mime);
                        r.addRequestHeader("User-Agent", ua);
                        String cookie = CookieManager.getInstance().getCookie(url);
                        if (cookie != null) r.addRequestHeader("Cookie", cookie);
                        r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                        r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
                        ((DownloadManager) getSystemService(DOWNLOAD_SERVICE)).enqueue(r);
                        toast("Downloading to your Downloads folder");
                    } catch (Exception e) {
                        toast("Download failed to start");
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ---------------- menu ----------------

    void showMenu() {
        String[] items = {"➕  New tab", "⭐  Save this page", "📚  Saved sites & bookmarklets",
                "🔖  Add a bookmarklet", "🕘  History", "🔍  Find in page",
                (tab().desktop ? "📱  Mobile site" : "🖥️  Desktop site"), "📤  Share link",
                "🧹  Clear browsing data", "✖  Close browser"};
        new AlertDialog.Builder(this).setItems(items, (d, which) -> {
            switch (which) {
                case 0: newTab(HOME); break;
                case 1:
                    if (isHome(tab().url)) toast("Open a page first");
                    else editSaved(tab().title, tab().url);
                    break;
                case 2: showSaved(); break;
                case 3: editSaved("", "javascript:"); break;
                case 4: showHistory(); break;
                case 5: findInPage(); break;
                case 6: toggleDesktop(); break;
                case 7:
                    if (isHome(tab().url)) toast("Open a page first"); else share(tab().url);
                    break;
                case 8: clearData(); break;
                case 9: finish(); break;
            }
        }).show();
    }

    void editSaved(String name, String url) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        EditText n = new EditText(this);
        n.setHint("Name");
        n.setSingleLine(true);
        n.setText(name);
        EditText u = new EditText(this);
        u.setHint("Link or javascript:…");
        u.setMaxLines(5);
        u.setText(url);
        box.addView(n);
        box.addView(u);
        new AlertDialog.Builder(this)
                .setTitle("Save")
                .setView(box)
                .setPositiveButton("Save", (d, w) -> {
                    String link = u.getText().toString().trim();
                    if (link.isEmpty() || link.equalsIgnoreCase("javascript:")) { toast("Nothing to save"); return; }
                    if (!link.regionMatches(true, 0, "javascript:", 0, 11)) link = toUrl(link);
                    String label = n.getText().toString().trim();
                    JSONArray a = array(KEY_SAVED);
                    a.put(entry(label.isEmpty() ? link : label, link));
                    prefs.edit().putString(KEY_SAVED, a.toString()).apply();
                    toast("Saved ⭐");
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    void showSaved() {
        JSONArray a = array(KEY_SAVED);
        if (a.length() == 0) { toast("Nothing saved yet"); return; }
        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle("Saved (hold one to delete it)")
                .setItems(names(a), (x, which) -> go(a.optJSONObject(which).optString("u")))
                .create();
        d.show();
        d.getListView().setOnItemLongClickListener((p, v, pos, id) -> {
            a.remove(pos);
            prefs.edit().putString(KEY_SAVED, a.toString()).apply();
            d.dismiss();
            toast("Deleted");
            return true;
        });
    }

    void showHistory() {
        JSONArray a = array(KEY_HISTORY);
        if (a.length() == 0) { toast("No history yet"); return; }
        new AlertDialog.Builder(this)
                .setTitle("History")
                .setItems(names(a), (x, which) -> web().loadUrl(a.optJSONObject(which).optString("u")))
                .show();
    }

    /** Newest first, no repeats in a row, capped so it can't grow forever. */
    void addHistory(String title, String url) {
        JSONArray old = array(KEY_HISTORY), out = new JSONArray();
        out.put(entry(title, url));
        for (int i = 0; i < old.length() && out.length() < MAX_HISTORY; i++) {
            JSONObject o = old.optJSONObject(i);
            if (o == null || (i == 0 && url.equals(o.optString("u")))) continue;
            out.put(o);
        }
        prefs.edit().putString(KEY_HISTORY, out.toString()).apply();
    }

    void findInPage() {
        EditText q = new EditText(this);
        q.setSingleLine(true);
        q.setHint("Find…");
        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle("Find in page")
                .setView(q)
                .setPositiveButton("Next", null)
                .setNegativeButton("Done", null)
                .create();
        d.setOnDismissListener(x -> { if (web() != null) web().clearMatches(); });
        d.show();
        d.getWindow().setGravity(android.view.Gravity.BOTTOM);
        d.getWindow().setDimAmount(0f);
        String[] last = {""};
        // Set after show() so tapping Next doesn't close the box
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String s = q.getText().toString();
            if (s.equals(last[0])) web().findNext(true);
            else { last[0] = s; web().findAllAsync(s); }
        });
    }

    void toggleDesktop() {
        Tab t = tab();
        t.desktop = !t.desktop;
        String ua = WebSettings.getDefaultUserAgent(this);
        t.web.getSettings().setUserAgentString(t.desktop
                ? ua.replaceFirst("\\([^)]*\\)", "(X11; Linux x86_64)").replace(" Mobile", "") : null);
        t.web.reload();
    }

    void share(String url) {
        startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND)
                .setType("text/plain").putExtra(Intent.EXTRA_TEXT, url), "Share link"));
    }

    void clearData() {
        new AlertDialog.Builder(this)
                .setTitle("Clear browsing data?")
                .setMessage("Deletes history, cookies (you'll be signed out of sites) and site data. "
                        + "Saved sites stay.")
                .setPositiveButton("Clear", (d, w) -> {
                    prefs.edit().remove(KEY_HISTORY).apply();
                    CookieManager.getInstance().removeAllCookies(null);
                    WebStorage.getInstance().deleteAllData();
                    for (Tab t : tabs) if (t.web != null) t.web.clearHistory();
                    web().clearCache(true);
                    toast("Cleared 🧹");
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ---------------- homepage ----------------

    String homeHtml() {
        StringBuilder tiles = new StringBuilder();
        JSONArray a = array(KEY_SAVED);
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null || !o.optString("u").startsWith("http")) continue; // bookmarklets live in the menu
            tiles.append("<a href=\"").append(TextUtils.htmlEncode(o.optString("u"))).append("\">")
                    .append(TextUtils.htmlEncode(o.optString("t"))).append("</a>");
        }
        return "<!DOCTYPE html><meta charset=utf-8><meta name=viewport content='width=device-width'>"
                + "<title>Home</title><style>"
                + "body{background:#0b1221;color:#fff;font-family:sans-serif;margin:0;padding:18vh 18px 24px;text-align:center}"
                + "h1{color:#7aa7ff;font-size:26px;margin:0 0 22px;overflow-wrap:anywhere}"
                + "input{width:100%;box-sizing:border-box;padding:14px 20px;border:0;border-radius:26px;"
                + "background:#1a2540;color:#fff;font-size:16px}"
                + "div{display:grid;grid-template-columns:1fr 1fr;gap:8px;margin-top:22px}"
                + "a{background:#141d33;color:#fff;text-decoration:none;padding:14px 10px;border-radius:12px;"
                + "overflow:hidden;text-overflow:ellipsis;white-space:nowrap}</style>"
                + "<h1>AEGIS</h1>"
                + "<form action='https://www.google.com/search'>"
                + "<input name=q placeholder='Search Google' autocomplete=off></form>"
                + "<div>" + tiles + "</div>";
    }

    // ---------------- lifecycle ----------------

    void exitFullscreen() {
        if (fullView == null) return;
        ((ViewGroup) fullView.getParent()).removeView(fullView);
        fullView = null;
        if (!blocked) root.setVisibility(View.VISIBLE);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN
                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        if (fullCallback != null) fullCallback.onCustomViewHidden();
        fullCallback = null;
    }

    @Override
    public void onBackPressed() {
        if (fullView != null) exitFullscreen();
        else if (blocked) super.onBackPressed();
        else if (web().canGoBack()) web().goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != PICK_FILE || fileCallback == null) return;
        Uri[] picked = null;
        if (res == RESULT_OK && data != null) {
            if (data.getClipData() != null) {
                picked = new Uri[data.getClipData().getItemCount()];
                for (int i = 0; i < picked.length; i++) picked[i] = data.getClipData().getItemAt(i).getUri();
            } else if (data.getData() != null) picked = new Uri[]{data.getData()};
        }
        fileCallback.onReceiveValue(picked);
        fileCallback = null;
    }

    @Override
    protected void onPause() {
        super.onPause();
        timer.removeCallbacks(ruleCheck);
        setBrowsing(false);
        web().onPause();
        saveTabs();
        CookieManager.getInstance().flush();
    }

    @Override
    protected void onResume() {
        super.onResume();
        setBrowsing(true);
        if (!blocked) web().onResume();
        timer.post(ruleCheck);
    }

    /** Bank the time so far against the right app before switching over. */
    void setBrowsing(boolean now) {
        AegisService s = AegisService.instance;
        if (s != null) s.countNow();
        visible = now;
    }

    @Override
    protected void onDestroy() {
        holder.removeAllViews();
        for (Tab t : tabs) if (t.web != null) t.web.destroy();
        super.onDestroy();
    }

    // ---------------- helpers ----------------

    JSONArray array(String key) {
        try { return new JSONArray(prefs.getString(key, "[]")); }
        catch (Exception e) { return new JSONArray(); }
    }

    static JSONObject entry(String title, String url) {
        JSONObject o = new JSONObject();
        try { o.put("t", title); o.put("u", url); } catch (Exception ignored) { }
        return o;
    }

    static String[] names(JSONArray a) {
        String[] out = new String[a.length()];
        for (int i = 0; i < out.length; i++) out[i] = a.optJSONObject(i).optString("t");
        return out;
    }

    Button barButton(LinearLayout bar, String text, String label, View.OnClickListener click) {
        Button b = new Button(this, null, android.R.attr.borderlessButtonStyle);
        b.setText(text);
        b.setContentDescription(label);
        b.setTextSize(19);
        b.setTextColor(TEXT);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(0, 0, 0, 0);
        b.setOnClickListener(click);
        bar.addView(b, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1));
        return b;
    }

    void hideKeyboard() {
        address.clearFocus();
        holder.requestFocus();
        ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
                .hideSoftInputFromWindow(address.getWindowToken(), 0);
    }

    GradientDrawable rounded(int color, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius);
        return g;
    }

    int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
}
