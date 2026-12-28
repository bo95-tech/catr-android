package com.bo95tech.catr;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.text.InputType;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {

    public static final String DEFAULT_URL = "https://bo95-tech.github.io/catr-diag/";
    private static final String TAG = "CatrApp";
    private static final String PREFS = "catr_prefs";
    private static final String KEY_URL = "start_url";

    private WebView webView;
    private ProgressBar progress;
    private UsbBridge bridge;
    private String startUrl;
    private String shim = "";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        shim = readAsset("catr-usb-shim.js");

        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        startUrl = prefs.getString(KEY_URL, DEFAULT_URL);
        if (getIntent() != null) {
            String extra = getIntent().getStringExtra("url");
            if (extra != null && extra.startsWith("http")) {
                startUrl = extra;
                prefs.edit().putString(KEY_URL, extra).apply();
            }
        }

        FrameLayout root = new FrameLayout(this);

        webView = new WebView(this);
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setLoadWithOverviewMode(true);
        ws.setUseWideViewPort(true);

        bridge = new UsbBridge(this, webView);
        webView.addJavascriptInterface(bridge, "CatrUSB");

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage cm) {
                Log.i(TAG + "/console", cm.message() + " @" + cm.lineNumber());
                return true;
            }

            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                if (progress == null) return;
                progress.setProgress(newProgress);
                progress.setVisibility(newProgress >= 100 ? View.GONE : View.VISIBLE);
            }
        });

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                try {
                    if (request.isForMainFrame()
                            && "GET".equalsIgnoreCase(request.getMethod())
                            && shim != null && !shim.isEmpty()) {
                        String url = request.getUrl().toString();
                        if (url.startsWith("http")) {
                            String html = fetchText(url);
                            if (html != null && !html.isEmpty()) {
                                String injected = injectShim(html);
                                return new WebResourceResponse("text/html", "utf-8",
                                        new ByteArrayInputStream(injected.getBytes(StandardCharsets.UTF_8)));
                            }
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "inject failed: " + t);
                }
                return null;
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                installShim(view);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                installShim(view);
            }
        });

        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(3));
        plp.gravity = Gravity.TOP;
        root.addView(progress, plp);

        TextView gear = new TextView(this);
        gear.setText("⚙");
        gear.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        gear.setTextColor(Color.WHITE);
        gear.setGravity(Gravity.CENTER);
        gear.setAlpha(0.35f);
        FrameLayout.LayoutParams glp = new FrameLayout.LayoutParams(dp(34), dp(34));
        glp.gravity = Gravity.TOP | Gravity.START;
        glp.leftMargin = dp(4);
        glp.topMargin = dp(4);
        gear.setOnClickListener(v -> showSettings());
        root.addView(gear, glp);

        setContentView(root);
        webView.loadUrl(startUrl);
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (bridge != null) bridge.destroy();
        if (webView != null) {
            try {
                webView.destroy();
            } catch (Throwable ignored) {
            }
        }
        super.onDestroy();
    }

    private void installShim(WebView view) {
        if (shim == null || shim.isEmpty()) return;
        view.evaluateJavascript(shim, null);
    }

    private void showSettings() {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setText(prefs.getString(KEY_URL, DEFAULT_URL));
        input.setSelection(input.getText().length());

        new AlertDialog.Builder(this)
                .setTitle("عنوان الموقع")
                .setView(input)
                .setPositiveButton("فتح", (d, w) -> {
                    String url = input.getText().toString().trim();
                    if (!url.startsWith("http")) {
                        Toast.makeText(this, "العنوان لازم يبدأ بـ http", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    prefs.edit().putString(KEY_URL, url).apply();
                    webView.loadUrl(url);
                })
                .setNeutralButton("إعادة تحميل", (d, w) -> webView.reload())
                .setNegativeButton("الافتراضي", (d, w) -> {
                    prefs.edit().putString(KEY_URL, DEFAULT_URL).apply();
                    webView.loadUrl(DEFAULT_URL);
                })
                .show();
    }

    private String injectShim(String html) {
        if (html.contains("__catrUsbShimInstalled")) return html;
        String tag = "<script>/*catr-usb-shim*/" + shim + "</script>";
        int head = indexOfIgnoreCase(html, "<head", 0);
        if (head >= 0) {
            int close = html.indexOf('>', head);
            if (close > 0) {
                return html.substring(0, close + 1) + tag + html.substring(close + 1);
            }
        }
        return tag + html;
    }

    private static int indexOfIgnoreCase(String haystack, String needle, int from) {
        int max = haystack.length() - needle.length();
        for (int i = Math.max(0, from); i <= max; i++) {
            boolean match = true;
            for (int j = 0; j < needle.length(); j++) {
                char a = haystack.charAt(i + j);
                char b = needle.charAt(j);
                if (a >= 'A' && a <= 'Z') a = (char) (a + 32);
                if (b >= 'A' && b <= 'Z') b = (char) (b + 32);
                if (a != b) {
                    match = false;
                    break;
                }
            }
            if (match) return i;
        }
        return -1;
    }

    private String fetchText(String url) {
        HttpURLConnection conn = null;
        try {
            URL u = new URL(url);
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setRequestProperty("Cache-Control", "no-cache");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            return out.toString("UTF-8");
        } catch (Throwable t) {
            Log.w(TAG, "fetch failed: " + t);
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private String readAsset(String name) {
        try {
            InputStream in = getAssets().open(name);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            return out.toString("UTF-8");
        } catch (Throwable t) {
            Log.e(TAG, "asset " + name + " missing: " + t);
            return "";
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
