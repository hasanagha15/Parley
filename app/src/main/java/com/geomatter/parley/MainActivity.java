package com.geomatter.parley;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import androidx.core.content.FileProvider;
import java.io.File;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.CookieManager;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Claude Vision (fork of Parley): a full-window wrapper around the Claude web app (claude.ai) for Meta Quest.
 * Adds a "Снимок" button: captures the current view and offers it to claude.ai
 * through the page's own file picker. The user still presses Send.
 * Not affiliated with or endorsed by Anthropic.
 */
public class MainActivity extends Activity {

    private static final String START_URL = "https://claude.ai/new";
    private static final int FILE_CHOOSER_REQUEST = 1001;
    private static final int MIC_PERMISSION_REQUEST = 1002;
    private static final int CAPTURE_REQUEST = 1003;

    // The release workflow publishes version.txt (the build number) next to each APK.
    private static final String LATEST_VERSION_URL =
            "https://github.com/hasanagha15/Parley/releases/latest/download/version.txt";
    private static final String RELEASES_PAGE_URL =
            "https://github.com/hasanagha15/Parley/releases/latest";

    // Domains that stay inside the app. Everything else opens in the Quest browser.
    private static final String[] INTERNAL_DOMAINS = {
            "claude.ai", "claude.com", "anthropic.com", "claudeusercontent.com",
            "challenges.cloudflare.com"
    };

    private WebView webView;
    private ValueCallback<Uri[]> filePathCallback;
    private PermissionRequest pendingMicRequest;
    private Button snapButton;
    private final Handler ui = new Handler(Looper.getMainLooper());
    // Snapshot waiting to be handed to the next file picker the page opens.
    private Uri pendingSnapshot;
    private boolean snapAfterGrant;
    private Runnable pickerHint;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#1F1E1D"));
        FrameLayout root = new FrameLayout(this);
        root.addView(webView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        snapButton = makeSnapButton();
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        int m = dp(12);
        lp.setMargins(m, dp(64), m, m);
        root.addView(snapButton, lp);
        setContentView(root);

        CaptureService.listener = (running, error) -> {
            if (error != null) {
                snapAfterGrant = false;
                toast(error);
            } else if (running && snapAfterGrant) {
                snapAfterGrant = false;
                ui.postDelayed(this::takeSnapshot, 600); // let the first frames arrive
            }
        };

        configureWebView();

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState);
        } else {
            Uri incoming = getIntent() != null ? getIntent().getData() : null;
            webView.loadUrl(incoming != null && isInternal(incoming) ? incoming.toString() : START_URL);
            checkForUpdate();
            showVersion();
        }
    }

    /** Shows the installed version for a couple of seconds on launch. */
    private void showVersion() {
        Toast.makeText(this, "Claude Vision " + BuildConfig.VERSION_NAME + " (build " + BuildConfig.VERSION_CODE + ")",
                Toast.LENGTH_SHORT).show();
    }

    private void configureWebView() {
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportMultipleWindows(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);

        // Present as desktop Chrome (same engine version) for the full desktop layout.
        s.setUserAgentString(desktopUserAgent(s.getUserAgentString()));

        // Keep you signed in between launches.
        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(webView, true);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (!request.isForMainFrame()) {
                    return false; // embedded frames load normally
                }
                Uri uri = request.getUrl();
                String scheme = uri.getScheme();
                if (("https".equals(scheme) || "http".equals(scheme)) && isInternal(uri)) {
                    return false; // load in-app
                }
                if (isGoogleSignIn(uri)) {
                    showGoogleSignInTip(); // Google blocks sign-in inside apps
                    return true;
                }
                openExternally(uri);
                return true;
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                if (pendingSnapshot != null) {
                    // The page opened its picker right after "Снимок": hand it the snapshot.
                    if (pickerHint != null) ui.removeCallbacks(pickerHint);
                    Uri snap = pendingSnapshot;
                    pendingSnapshot = null;
                    filePathCallback.onReceiveValue(new Uri[]{snap});
                    filePathCallback = null;
                    toast("Снимок прикреплён. Напишите вопрос и отправьте.");
                    return true;
                }
                try {
                    startActivityForResult(params.createIntent(), FILE_CHOOSER_REQUEST);
                } catch (ActivityNotFoundException e) {
                    filePathCallback = null;
                    return false;
                }
                return true;
            }

            // Voice input: the page asks for the mic, we ask Android, then pass the answer back.
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> handlePermissionRequest(request));
            }

            @Override
            public void onPermissionRequestCanceled(PermissionRequest request) {
                if (request == pendingMicRequest) {
                    pendingMicRequest = null;
                }
            }
        });

        // Hand downloads to the Quest browser, which handles them properly.
        webView.setDownloadListener((url, userAgent, contentDisposition, mimeType, length) ->
                openExternally(Uri.parse(url)));
    }

    private void handlePermissionRequest(PermissionRequest request) {
        boolean wantsMic = false;
        for (String resource : request.getResources()) {
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)) {
                wantsMic = true;
                break;
            }
        }
        // Only the mic, and only for Claude's own pages. Camera and anything else are refused.
        if (!wantsMic || !isInternal(request.getOrigin())) {
            request.deny();
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            request.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
        } else {
            if (pendingMicRequest != null) {
                pendingMicRequest.deny();
            }
            pendingMicRequest = request;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MIC_PERMISSION_REQUEST);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == MIC_PERMISSION_REQUEST && pendingMicRequest != null) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                pendingMicRequest.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
            } else {
                pendingMicRequest.deny();
            }
            pendingMicRequest = null;
        }
    }

    // ---- Snapshot ("Снимок") ----

    private Button makeSnapButton() {
        Button b = new Button(this);
        b.setText("\uD83D\uDCF7  Снимок");
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(16);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#D97757"));
        bg.setCornerRadius(dp(22));
        b.setBackground(bg);
        b.setPadding(dp(18), dp(8), dp(18), dp(8));
        b.setElevation(dp(6));
        b.setOnClickListener(v -> onSnapClicked());
        return b;
    }

    private void onSnapClicked() {
        if (CaptureService.instance != null) {
            takeSnapshot();
            return;
        }
        // First use in this session: Android asks once for screen-capture consent.
        snapAfterGrant = true;
        try {
            MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
            startActivityForResult(mpm.createScreenCaptureIntent(), CAPTURE_REQUEST);
        } catch (ActivityNotFoundException e) {
            snapAfterGrant = false;
            toast("Захват экрана недоступен на этом устройстве.");
        }
    }

    private void takeSnapshot() {
        CaptureService svc = CaptureService.instance;
        if (svc == null) {
            toast("Захват экрана не запущен.");
            return;
        }
        // Hide the button so it doesn't appear in the shot.
        snapButton.setVisibility(View.INVISIBLE);
        ui.postDelayed(() -> svc.snapshot(new File(getCacheDir(), "snapshots"), file -> {
            snapButton.setVisibility(View.VISIBLE);
            if (file == null) {
                toast("Кадр ещё не получен, попробуйте снова.");
                return;
            }
            pendingSnapshot = FileProvider.getUriForFile(this, getPackageName() + ".files", file);
            openPagePicker();
        }), 250);
    }

    /** Asks claude.ai to open its own file input; the picker then receives the snapshot. */
    private void openPagePicker() {
        webView.evaluateJavascript(
                "(function(){var i=document.querySelector('input[type=file]');"
                        + "if(!i)return 'none';i.click();return 'ok';})()", null);
        pickerHint = () -> {
            if (pendingSnapshot != null) {
                toast("Снимок готов. Нажмите «+» / скрепку → «Добавить файлы» — он подставится сам.");
            }
        };
        ui.postDelayed(pickerHint, 1500);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }

    /** Quietly checks GitHub for a newer build and offers it. Any failure is ignored. */
    private void checkForUpdate() {
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(LATEST_VERSION_URL).openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(5000);
                conn.setInstanceFollowRedirects(true);
                if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) return;

                String text;
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    text = reader.readLine();
                }
                if (text == null) return;
                int latest = Integer.parseInt(text.trim());
                if (latest > BuildConfig.VERSION_CODE) {
                    runOnUiThread(this::showUpdateDialog);
                }
            } catch (Exception ignored) {
                // Offline, no release yet, or bad data: skip silently.
            } finally {
                if (conn != null) conn.disconnect();
            }
        }).start();
    }

    private void showUpdateDialog() {
        if (isFinishing() || isDestroyed()) return;
        new AlertDialog.Builder(this)
                .setTitle("Update available")
                .setMessage("A newer version of Claude Vision is out. You have " + BuildConfig.VERSION_NAME
                        + " (build " + BuildConfig.VERSION_CODE + "). Update it through SideQuest, or download it from the release page.")
                .setPositiveButton("View release", (d, w) -> openExternally(Uri.parse(RELEASES_PAGE_URL)))
                .setNegativeButton("Later", null)
                .show();
    }

    private static String desktopUserAgent(String defaultUa) {
        String chromeVersion = "131.0.0.0";
        Matcher m = Pattern.compile("Chrome/([\\d.]+)").matcher(defaultUa);
        if (m.find()) {
            chromeVersion = m.group(1);
        }
        return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/"
                + chromeVersion + " Safari/537.36";
    }

    private static boolean isGoogleSignIn(Uri uri) {
        String host = uri.getHost();
        return host != null && host.equalsIgnoreCase("accounts.google.com");
    }

    private void showGoogleSignInTip() {
        if (isFinishing() || isDestroyed()) return;
        new AlertDialog.Builder(this)
                .setTitle("Use email to sign in")
                .setMessage("Google sign-in doesn't work inside apps. Tap 'Continue with email' and use your Gmail address. It's the same account.")
                .setPositiveButton("Got it", null)
                .show();
    }

    private static boolean isInternal(Uri uri) {
        if (uri == null) return false;
        String host = uri.getHost();
        if (host == null) return false;
        host = host.toLowerCase();
        for (String domain : INTERNAL_DOMAINS) {
            if (host.equals(domain) || host.endsWith("." + domain)) {
                return true;
            }
        }
        return false;
    }

    private void openExternally(Uri uri) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri));
        } catch (ActivityNotFoundException ignored) {
            // No app can open it; ignore.
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == CAPTURE_REQUEST) {
            if (resultCode == RESULT_OK && data != null) {
                startForegroundService(new Intent(this, CaptureService.class)
                        .putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
                        .putExtra(CaptureService.EXTRA_RESULT_DATA, data));
            } else {
                snapAfterGrant = false;
                toast("Без разрешения на захват экрана снимок сделать нельзя.");
            }
            return;
        }
        if (requestCode == FILE_CHOOSER_REQUEST && filePathCallback != null) {
            filePathCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data));
            filePathCallback = null;
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        Uri data = intent.getData();
        if (data != null && isInternal(data)) {
            webView.loadUrl(data.toString());
        }
    }

    @Override
    public void onBackPressed() {
        if (webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        CookieManager.getInstance().flush();
        webView.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        webView.onResume();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        webView.saveState(outState);
    }

    @Override
    protected void onDestroy() {
        CaptureService.listener = null;
        if (isFinishing() && CaptureService.instance != null) {
            CaptureService.instance.stopCapture();
        }
        if (pendingMicRequest != null) {
            pendingMicRequest.deny();
            pendingMicRequest = null;
        }
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }
}
