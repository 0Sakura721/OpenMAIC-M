package ai.openmaic.mobile;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.activity.ComponentActivity;

import org.json.JSONObject;

import java.io.File;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The app's two surfaces: a native home drawn with Miuix, and a WebView pointed
 * at the OpenMAIC server running in this same process.
 *
 * There is no local HTML here. The WebView loads `http://127.0.0.1:PORT`, the
 * Next.js server {@link NodePayload} starts, exactly as a browser on a desktop
 * would load it — which is what makes the app behave like the web app instead
 * of a reimplementation of it.
 *
 * Both surfaces live in one activity on purpose. Switching is a visibility
 * change, not a navigation: a second activity would destroy the WebView on the
 * way out, and coming back would reload the page and drop the conversation.
 *
 * [ComponentActivity] rather than a plain Activity: a ComposeView needs a
 * lifecycle, saved-state and ViewModel owner, and this is what supplies them.
 * The theme is `android:Theme.Material.*`, so AppCompatActivity (which demands
 * an AppCompat theme) is not an option.
 */
public class MainActivity extends ComponentActivity {

    private static final String TAG = "OpenMAIC";

    /** Sent by the ongoing notification's "数据备份" action. */
    static final String ACTION_DATA_MENU = "ai.openmaic.mobile.DATA_MENU";

    /** Where the in-process server listens. Loopback only: nothing is exposed. */
    static final int SERVER_PORT = 7010;

    /** Name the page calls back on: `openmaicNative.onCourses(json)`. */
    private static final String COURSE_BRIDGE = "openmaicNative";

    private static final String START_URL = "http://127.0.0.1:" + SERVER_PORT + "/";

    /** How long the first boot may take before the app stops waiting. */
    private static final long BOOT_TIMEOUT_MS = 180_000;

    private WebView webView;
    /** The native home, composed above the WebView. */
    private MiuixShellHost shell;
    /** The draggable settings handle that floats above the page. */
    private View settingsHandle;
    private View splash;
    private TextView splashStatus;
    private ProgressBar splashProgress;

    private ValueCallback<Uri[]> fileChooserCallback;
    private static final int FILE_CHOOSER_REQUEST = 4001;
    private static final int NOTIFICATION_PERMISSION_REQUEST = 4002;
    private static final int REQUEST_BACKUP = 4003;
    private static final int REQUEST_RESTORE = 4004;
    /** Where the page's own file (course zip, PPTX, HTML) is written. */
    private static final int REQUEST_SAVE_FILE = 4005;

    private final AtomicBoolean bootStarted = new AtomicBoolean(false);

    /** Set once the port answered; onResume uses it to detect a killed process. */
    private volatile boolean serverWasReady = false;

    /** The latest phase text from the server, shown with an elapsed counter. */
    private volatile String splashPhase = "正在准备…";
    /** When this boot attempt started; -1 before the timer arms it. */
    private volatile long splashStartedAt = -1;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildLayout());
        configureWebView();
        requestNotificationPermission();        // The Node runtime reports each phase on stdout; the JNI log pipe calls
        // back here, and this activity renders the line. Registered before the
        // runtime starts so no early phase is missed.
        NodeRuntime.setStatusListener(this);

        if (savedInstanceState == null && bootStarted.compareAndSet(false, true)) {
            startServerAndLoad();
        }
        // A cold start from the notification's action.
        if (ACTION_DATA_MENU.equals(getIntent() == null ? null : getIntent().getAction())) {
            showDataMenu();
        }
    }

    /**
     * Called from the Node runtime's thread for every {@code OPENMAIC_STATUS}
     * line the server prints (see mobile/runtime/start.mjs).
     *
     * Two rules, both forced by the threading:
     *
     *   - the text must hop to the UI thread before touching the views;
     *   - a phase that has already been superseded is skipped, so a slow line
     *     arriving after success cannot drag the splash back over a working
     *     page.
     */
    public void onNodeStatus(String text) {
        if (text == null || text.isEmpty()) return;
        runOnUiThread(() -> {
            if (serverWasReady) return;
            setStatus(text);
            if (shell != null) shell.updateStatus(text, false);
        });
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // `singleTask`: the notification action re-enters the running activity
        // here rather than creating a second one.
        if (intent != null && ACTION_DATA_MENU.equals(intent.getAction())) {
            showDataMenu();
        }
    }

    /**
     * Android 13+ needs the user's consent for the foreground service's ongoing
     * notification. Declining does not stop the service from running — the
     * notification is simply not shown — so this is requested quietly and the
     * refusal is not treated as an error.
     */
    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return;
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            return;
        }
        requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATION_PERMISSION_REQUEST);
    }

    // ---------------------------------------------------------------- views

    private View buildLayout() {
        FrameLayout root = new FrameLayout(this);

        webView = new WebView(this);
        // The page paints its own background, but there is a gap between this
        // WebView being created and the first frame it draws, and any
        // navigation repaints it. White there produced a visible flash on every
        // page change and a bright box over the splash while the server was
        // still starting. Matched to the page's own surface instead.
        webView.setBackgroundColor(Color.rgb(248, 249, 252));
        // Android 15 (targetSdk 35+) draws edge-to-edge by default: the window
        // extends under the status bar, and the WebView paints behind it. The
        // page is a desktop-oriented web app that knows nothing about notches,
        // so its headers and dialogs render underneath the clock and the camera
        // cutout. Padding the WebView container by the real inset is the fix
        // that needs no upstream change: everything the page draws starts below
        // the system bars, on every page, including dialogs.
        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        applyDisplayCutoutPadding(root);

        // The native home sits directly above the WebView and stays composed for
        // the whole session. Switching is only a visibility change, so returning
        // from the web finds the page exactly as it was left — the JavaScript
        // context, the scroll position and any in-flight conversation included.
        shell = new MiuixShellHost(this);
        shell.setOnOpenWeb(this::showWeb);
        shell.setOnOpenCourse(this::openCourse);
        // Hidden until the first paint: the splash owns the screen while the
        // runtime unpacks, and two loading screens would just compete.
        shell.setVisible(false);
        root.addView(shell.getView(), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout splashGroup = new LinearLayout(this);
        splashGroup.setOrientation(LinearLayout.VERTICAL);
        splashGroup.setGravity(android.view.Gravity.CENTER);
        splashGroup.setBackgroundColor(Color.WHITE);
        splashGroup.setPadding(dp(32), dp(32), dp(32), dp(32));

        TextView title = new TextView(this);
        title.setText("OpenMAIC");
        title.setTextSize(28);
        title.setTextColor(Color.rgb(17, 24, 39));
        title.setGravity(android.view.Gravity.CENTER);
        // A discoverable second route to the data menu, on the screen shown
        // while the runtime unpacks. The notification action is the one that
        // stays available afterwards.
        title.setOnLongClickListener(view -> {
            showDataMenu();
            return true;
        });
        splashGroup.addView(title);

        splashProgress = new ProgressBar(this);
        LinearLayout.LayoutParams progressParams =
                new LinearLayout.LayoutParams(dp(48), dp(48));
        progressParams.topMargin = dp(24);
        splashProgress.setIndeterminate(true);
        splashGroup.addView(splashProgress, progressParams);

        splashStatus = new TextView(this);
        splashPhase = "首次启动：正在解压运行时…";
        splashStatus.setText(splashPhase);
        splashStatus.setTextSize(14);
        splashStatus.setTextColor(Color.rgb(107, 114, 128));
        splashStatus.setGravity(android.view.Gravity.CENTER);
        LinearLayout.LayoutParams statusParams =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        statusParams.topMargin = dp(20);
        splashGroup.addView(splashStatus, statusParams);

        // A labelled button on the splash, where a first-time user is already
        // looking. The long-press and notification routes still exist; this is
        // the one that does not have to be discovered.
        android.widget.Button splashSettings = new android.widget.Button(this);
        splashSettings.setText("应用设置");
        splashSettings.setAllCaps(false);
        splashSettings.setOnClickListener(v -> showSettingsDialog());
        LinearLayout.LayoutParams settingsParams =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        settingsParams.topMargin = dp(32);
        splashGroup.addView(splashSettings, settingsParams);

        splash = splashGroup;
        root.addView(splash, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // A small draggable handle that stays reachable once the page loads.
        //
        // The page owns every touch after that, so an in-shell control has to
        // float above it. It is deliberately small, dimmed most of the time,
        // and draggable: the user can park it wherever it is least in the way,
        // and the position is remembered. Without it the only route in was the
        // notification action (absent until the user grants notifications) or
        // a long press on the splash title (gone once the page loads) — which
        // is exactly how it got to be unfindable.
        settingsHandle = buildSettingsHandle();
        // Hidden while the splash is up: the splash has its own labelled
        // "应用设置" button, and a floating circle over the logo would be noise.
        settingsHandle.setVisibility(View.GONE);
        // An explicit square, not WRAP_CONTENT: the handle is a FrameLayout
        // holding a fixed-size gear, and wrapping would measure against that
        // child with no padding of its own — a gear-sized tap target rather than
        // the 44dp the drag and clamp arithmetic assume.
        int handleSize = dp(HANDLE_SIZE_DP);
        FrameLayout.LayoutParams handleParams = new FrameLayout.LayoutParams(handleSize, handleSize);
        // Bottom-start, not top-end: the page has its own toolbar in the top
        // corners (a menu button on the left, language and display controls on
        // the right), and a floating control parked there reads as part of that
        // toolbar — which is exactly why this one went unnoticed.
        //
        // Lifted well clear of the bottom edge: every page that matters puts its
        // composer there (the home screen's "输入学习主题" field, the chat input,
        // a player's controls), and at 96dp the handle sat on top of that text.
        // 220dp clears a one-line composer plus the navigation bar with room to
        // spare, and the corner above it is empty on the pages checked.
        handleParams.gravity = android.view.Gravity.BOTTOM | android.view.Gravity.START;
        handleParams.bottomMargin = dp(220);
        handleParams.leftMargin = dp(8);
        root.addView(settingsHandle, handleParams);
        restoreHandlePosition(handleParams);

        // A thin strip along the bottom edge that opens the data menu on a long
        // press: the fallback for anyone who drags the handle off screen.
        View menuStrip = new View(this);
        menuStrip.setBackgroundColor(Color.TRANSPARENT);
        menuStrip.setOnLongClickListener(view -> {
            showDataMenu();
            return true;
        });
        FrameLayout.LayoutParams stripParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(24));
        stripParams.gravity = android.view.Gravity.BOTTOM;
        root.addView(menuStrip, stripParams);

        return root;
    }

    /**
     * Pad a full-screen container by the system bar insets.
     *
     * Applied to the root layout so both the WebView and the splash clear the
     * status bar (and, for devices that route bars through cutout insets, the
     * display cutout). The listener re-applies on rotation and on foldables,
     * where the inset height changes.
     *
     * Edge-to-edge is only enforced from Android 15 / targetSdk 35; on older
     * releases the status bar was already opaque and the window did not extend
     * under it, so the insets read as zero and this is a no-op there.
     */
    private void applyDisplayCutoutPadding(FrameLayout container) {
        // WindowInsets.Type and the ime() mask are API 30+. Below that the
        // platform still draws an opaque status bar and resizes for the
        // keyboard (adjustResize), so there is nothing to compensate for.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return;

        final int basePaddingLeft = container.getPaddingLeft();
        final int basePaddingTop = container.getPaddingTop();
        final int basePaddingRight = container.getPaddingRight();
        final int basePaddingBottom = container.getPaddingBottom();

        android.view.View.OnApplyWindowInsetsListener listener = (view, insets) -> {
            android.graphics.Insets bars =
                    insets.getInsets(android.view.WindowInsets.Type.systemBars()
                            | android.view.WindowInsets.Type.displayCutout()
                            // adjustResize is ignored under edge-to-edge; the
                            // keyboard arrives here instead. Padding the bottom
                            // by it keeps the page's own input fields above the
                            // keyboard.
                            | android.view.WindowInsets.Type.ime());
            container.setPadding(
                    basePaddingLeft + bars.left,
                    basePaddingTop + bars.top,
                    basePaddingRight + bars.right,
                    basePaddingBottom + bars.bottom);
            // Consumed: the WebView content is the only thing here, and letting
            // the inset propagate would double-apply it inside the page.
            return insets.inset(bars.left, bars.top, bars.right, bars.bottom);
        };
        container.setOnApplyWindowInsetsListener(listener);

        // Request the insets once now; the listener keeps them fresh afterwards.
        container.requestApplyInsets();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @SuppressLint({"SetJavaScriptEnabled", "deprecation"})
    private void configureWebView() {
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        // The course list crosses this bridge (see CourseBridge): the page runs
        // the fetch because the owner cookie is HttpOnly, and hands the JSON
        // back here. The interface is only reachable from this WebView, which
        // loads loopback only.
        webView.addJavascriptInterface(new CourseBridge(), COURSE_BRIDGE);
        settings.setDomStorageEnabled(true);
        // The app is a single origin on loopback, and the server sets cookies
        // for its anonymous owner; without this every launch is a new owner.
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        // Neither overview mode nor a wide viewport: both make WebView lay the
        // page out at a nominal desktop width and then scale it down, so CSS
        // media queries see a viewport far wider than the phone. The settings
        // dialog is the visible casualty — it picks its `sm:` (≥640px) layout
        // and renders as a half-width panel whose right side is off-screen,
        // which is why the 模型服务 tab could not be reached. The page already
        // declares `width=device-width, initial-scale=1`, so plain device-width
        // layout is what it expects.
        settings.setLoadWithOverviewMode(false);
        settings.setUseWideViewPort(false);
        // Font/webfont and XHR traffic is same-origin over http://127.0.0.1;
        // mixed-content blocking would otherwise drop requests the page makes
        // to absolute http URLs, and the CSP already permits only 'self'.
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);

        // The page is laid out in CSS pixels and its breakpoints assume the
        // device's own scale. Android's system font-size setting is inherited
        // by WebView as text zoom, so a user on 130% sees every label larger
        // than it was designed to be: headings wrap, buttons overflow, and
        // cards overlap. Pinned to 100% because the page's own type scale is
        // the only one that keeps the layout intact; the alternative is a
        // layout that changes shape with a setting the page cannot see.
        settings.setTextZoom(100);

        // Android 12+ can force dark mode onto pages that do not ask for it.
        // The app has its own theme switch (light / dark / follow system) and
        // paints both palettes itself, so an algorithmic inversion on top
        // produces double-inverted text and unreadable colour pairs.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            settings.setAlgorithmicDarkeningAllowed(false);
        } else {
            settings.setForceDark(WebSettings.FORCE_DARK_OFF);
        }

        // Media and course assets are served from the loopback origin, and a
        // large response should not be re-fetched on every navigation.
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(webView, true);

        // The bridge the page saves files through. `file-saver` builds a Blob
        // URL and clicks an anchor, which a WebView silently drops: it has no
        // download manager, and `blob:` never reaches a DownloadListener either.
        // Every export in the app — course zip, PPTX, standalone HTML, script —
        // produced nothing on a phone for exactly that reason.
        webView.addJavascriptInterface(new FileBridge(this), "OpenMAICFiles");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String host = uri.getHost();
                // Anything off loopback is a real external link: hand it to the
                // system browser rather than navigating the app away.
                if (host != null && !host.equals("127.0.0.1") && !host.equals("localhost")) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    } catch (Exception error) {
                        Log.w(TAG, "no handler for " + uri, error);
                    }
                    return true;
                }
                return false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (splash != null && splash.getVisibility() == View.VISIBLE) {
                    splash.setVisibility(View.GONE);
                    // First paint: hand the screen to the native home rather than
                    // the page. The WebView has finished loading underneath, so
                    // "网页版" is instant and shows a rendered page, not a spinner.
                    showShell();
                }
                // Ask for the library on every load: the page navigates after a
                // course is created or deleted, and the shell's list has to
                // follow. The in-page flag makes this a no-op on the same
                // document.
                requestCourses(view);
                injectFileSaveBridge(view);
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage message) {
                // Page errors are otherwise invisible on a device without a
                // remote debugger attached.
                Log.i(TAG, "[web] " + message.message() + " @" + message.lineNumber());
                return true;
            }

            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                // The classroom's media tools ask for the microphone and
                // camera; WebView requires an explicit grant.
                request.grant(request.getResources());
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (fileChooserCallback != null) {
                    fileChooserCallback.onReceiveValue(null);
                }
                fileChooserCallback = callback;
                try {
                    Intent intent = params.createIntent();
                    startActivityForResult(intent, FILE_CHOOSER_REQUEST);
                    return true;
                } catch (Exception error) {
                    Log.w(TAG, "could not open the file chooser", error);
                    fileChooserCallback = null;
                    return false;
                }
            }
        });
    }

    // ------------------------------------------------------------- lifecycle

    private void startServerAndLoad() {
        // Raise the foreground service first, so the runtime is never running
        // inside a process Android is free to freeze.
        ServerKeepAliveService.start(this);
        startElapsedTimer();
        new Thread(() -> {
            try {
                File payload = NodePayload.ensureUnpacked(this);
                Log.i(TAG, "payload at " + payload);
                NodePayload.start(this, payload);
                waitForServerThenLoad();
            } catch (Exception error) {
                Log.e(TAG, "startup failed", error);
                showFailure(error);
            }
        }, "openmaic-boot").start();
    }

    /**
     * Show how long startup has taken, next to the phase text.
     *
     * The phase lines arrive every few seconds at best, and one of them ("打开
     * 本地数据库") can legitimately sit for half a minute on a cold start. A
     * counter is what tells an impatient user the app is alive and roughly how
     * long is left, without anyone having to interpret the phases.
     */
    private void startElapsedTimer() {
        splashStartedAt = System.currentTimeMillis();
        final android.os.Handler handler = new android.os.Handler(getMainLooper());
        final Runnable tick = new Runnable() {
            @Override
            public void run() {
                if (serverWasReady || splash == null || splash.getVisibility() != View.VISIBLE) {
                    return; // Done: stop ticking, leave the last text alone.
                }
                renderSplashStatus();
                handler.postDelayed(this, 1000);
            }
        };
        handler.postDelayed(tick, 1000);
    }

    /**
     * Poll the server until it answers.
     *
     * The runtime is ready when the port accepts connections, and there is no
     * callback from Node to Java here (the JNI call never returns), so polling
     * is the whole handshake. It also tolerates the runtime being slow to warm
     * up — the first request compiles the route graph, which on a phone is
     * seconds, not milliseconds.
     */
    private void waitForServerThenLoad() throws InterruptedException {
        long deadline = System.currentTimeMillis() + BOOT_TIMEOUT_MS;
        // The progress text comes from the server itself (OPENMAIC_STATUS lines
        // via onNodeStatus); this loop only watches for the port and hands over.
        while (System.currentTimeMillis() < deadline) {
            if (portAcceptsConnections()) {
                serverWasReady = true;
                runOnUiThread(() -> {
                    if (shell != null) shell.updateStatus("本地服务已就绪", true);
                    webView.loadUrl(START_URL);
                });
                maybeCheckForUpdatesOnLaunch();
                return;
            }
            Thread.sleep(400);
        }
        showFailure(new IllegalStateException("服务在 " + (BOOT_TIMEOUT_MS / 1000) + " 秒内没有启动"));
    }

    /**
     * Launch-time update check, when the user asked for one.
     *
     * Silent on failure and on "nothing newer": a check nobody asked to see
     * should not interrupt a course. Only an actual newer build opens a
     * dialog, and it opens once per launch.
     */
    private void maybeCheckForUpdatesOnLaunch() {
        if (!DeviceSettings.readAutoCheckUpdates(this)) return;
        String channel = DeviceSettings.readUpdateChannel(this);
        checkForUpdates(channel, false);
    }

    /**
     * Teach the page to hand its downloads to the shell.
     *
     * `file-saver` ends in an anchor with a `download` attribute and a `blob:`
     * href, then clicks it. A WebView drops that on the floor: it has no
     * download manager, and `blob:` never reaches a DownloadListener — so every
     * export (course zip, PPTX, standalone HTML, script) looked like it worked
     * and produced no file.
     *
     * The script below listens in the capture phase, before the anchor's own
     * handler navigates, reads the Blob as base64 and hands it to
     * {@link FileBridge}. It is injected per page because it has to survive a
     * reload, and it is idempotent so a second injection is harmless.
     *
     * A `data:` href is handled the same way: `file-saver` falls back to one
     * when `URL.createObjectURL` is unavailable, and it has the same outcome.
     */
    private void injectFileSaveBridge(WebView view) {
        view.evaluateJavascript(FILE_SAVE_BRIDGE_JS, null);
    }

    /**
     * The injected script.
     *
     * Deliberately plain ES5-era JavaScript with no optional chaining or arrow
     * functions: it runs in whatever WebView the device ships, and a syntax
     * error would take the whole save path down silently.
     */
    private static final String FILE_SAVE_BRIDGE_JS =
            "(function () {\n"
                    + "  if (window.__openmaicFileBridge) return;\n"
                    + "  if (!window.OpenMAICFiles) return;\n"
                    + "  window.__openmaicFileBridge = true;\n"
                    + "\n"
                    + "  function reportError(message) {\n"
                    + "    if (window.console && console.warn) console.warn('[openmaic] save:', message);\n"
                    + "  }\n"
                    + "\n"
                    + "  function base64FromBlob(blob, done) {\n"
                    + "    var reader = new FileReader();\n"
                    + "    reader.onloadend = function () {\n"
                    + "      var result = reader.result || '';\n"
                    + "      var comma = result.indexOf(',');\n"
                    + "      done(comma >= 0 ? result.slice(comma + 1) : '');\n"
                    + "    };\n"
                    + "    reader.onerror = function () { done(''); };\n"
                    + "    reader.readAsDataURL(blob);\n"
                    + "  }\n"
                    + "\n"
                    + "  function handOff(blob, name, mime) {\n"
                    + "    if (!blob) return false;\n"
                    + "    base64FromBlob(blob, function (encoded) {\n"
                    + "      if (!encoded) { reportError('read failed'); return; }\n"
                    + "      var ok = false;\n"
                    + "      try {\n"
                    + "        ok = window.OpenMAICFiles.save(encoded, name || 'download', mime || blob.type || 'application/octet-stream');\n"
                    + "      } catch (error) {\n"
                    + "        reportError(String(error));\n"
                    + "        return;\n"
                    + "      }\n"
                    + "      if (!ok) {\n"
                    + "        try { reportError(window.OpenMAICFiles.lastError()); } catch (ignored) {}\n"
                    + "      }\n"
                    + "    });\n"
                    + "    return true;\n"
                    + "  }\n"
                    + "\n"
                    + "  // file-saver resolves the Blob through a temporary object URL. Cache\n"
                    + "  // it here so the click handler can recover the bytes from the href.\n"
                    + "  var nativeCreate = URL.createObjectURL;\n"
                    + "  if (nativeCreate) {\n"
                    + "    URL.createObjectURL = function (blob) {\n"
                    + "      var url = nativeCreate.call(URL, blob);\n"
                    + "      try { window.__openmaicBlobs = window.__openmaicBlobs || {}; window.__openmaicBlobs[url] = blob; } catch (ignored) {}\n"
                    + "      return url;\n"
                    + "    };\n"
                    + "  }\n"
                    + "\n"
                    + "  document.addEventListener('click', function (event) {\n"
                    + "    var node = event.target;\n"
                    + "    while (node && node !== document && !(node.tagName && node.tagName.toLowerCase() === 'a')) {\n"
                    + "      node = node.parentNode;\n"
                    + "    }\n"
                    + "    if (!node || node === document || !node.getAttribute) return;\n"
                    + "    if (!node.hasAttribute('download')) return;\n"
                    + "    var href = node.getAttribute('href') || '';\n"
                    + "    var name = node.getAttribute('download') || 'download';\n"
                    + "    var blob = null;\n"
                    + "    if (window.__openmaicBlobs && window.__openmaicBlobs[href]) {\n"
                    + "      blob = window.__openmaicBlobs[href];\n"
                    + "    }\n"
                    + "    if (!blob) return; // Not one of ours: let WebView do what it does.\n"
                    + "    event.preventDefault();\n"
                    + "    event.stopPropagation();\n"
                    + "    handOff(blob, name, blob.type);\n"
                    + "  }, true);\n"
                    + "})();";

    private boolean portAcceptsConnections() {
        try (java.net.Socket socket = new java.net.Socket()) {
            socket.connect(new java.net.InetSocketAddress("127.0.0.1", SERVER_PORT), 500);            return true;
        } catch (Exception notYet) {
            return false;
        }
    }

    // ------------------------------------------------------- surface switching

    /**
     * Show the native home, keeping the WebView alive underneath.
     *
     * INVISIBLE rather than GONE on the WebView: GONE re-measures it to zero,
     * and some WebView builds suspend timers and media while the view has no
     * size — which would break the "the conversation is still running" promise
     * this whole arrangement exists for. INVISIBLE keeps the layout intact.
     */
    private void showShell() {
        if (shell != null) shell.setVisible(true);
        if (webView != null) webView.setVisibility(View.INVISIBLE);
        // The handle floats above everything; over the home it would look like
        // part of the shell and compete with the "网页版" action.
        if (settingsHandle != null) settingsHandle.setVisibility(View.GONE);
    }

    /** Reveal the page. The shell stays composed, so coming back is instant. */
    private void showWeb() {
        if (shell != null) shell.setVisible(false);
        if (webView != null) webView.setVisibility(View.VISIBLE);
        if (settingsHandle != null) settingsHandle.setVisibility(View.VISIBLE);
    }

    // ------------------------------------------------------------ course library

    /**
     * Receives the course library from the page.
     *
     * `@JavascriptInterface` callbacks arrive on a binder thread, so the state
     * write hops to the UI thread — Compose snapshot state is not safe to touch
     * from anywhere else.
     */
    private final class CourseBridge {
        @JavascriptInterface
        public void onCourses(String json) {
            if (json == null) return;
            runOnUiThread(() -> {
                if (shell != null) shell.onCoursesJson(json);
            });
        }
    }

    /**
     * Ask the page for the library, once per document load.
     *
     * The page performs the request rather than this app: the owner cookie is
     * HttpOnly, so `CookieManager.getCookie()` cannot see it and a native HTTP
     * client would come back with an empty library. The flag lives on `window`,
     * so it resets on navigation — after the user creates or deletes a course in
     * the web app, the next load refreshes the list.
     */
    private void requestCourses(WebView view) {
        view.evaluateJavascript(
                "(function(){"
                        + "if(window.__openmaicCoursesAsked)return 'skip';"
                        + "window.__openmaicCoursesAsked=true;"
                        + "fetch('/api/stages',{credentials:'same-origin'})"
                        + ".then(function(r){return r.ok?r.json():{stages:[]}})"
                        + ".then(function(d){openmaicNative.onCourses(JSON.stringify(d))})"
                        + ".catch(function(){openmaicNative.onCourses('{\"stages\":[]}')});"
                        + "return 'asked';"
                        + "})()",
                null);
    }

    /**
     * Open one course in the web surface.
     *
     * A same-origin navigation from the library page the WebView already holds,
     * so the runtime, the owner cookie and the session all stay.
     */
    private void openCourse(String courseId) {
        if (webView == null || courseId == null || courseId.isEmpty()) return;
        showWeb();
        webView.loadUrl(START_URL + "classroom/" + Uri.encode(courseId));
    }

    private void setStatus(String text) {
        runOnUiThread(() -> {
            splashPhase = text == null ? "" : text;
            renderSplashStatus();
        });
    }

    /**
     * Phase text plus elapsed seconds.
     *
     * The phase line comes from the server and changes a few times per boot; the
     * seconds come from a timer and change every second. Showing both together
     * answers both questions an impatient user has — what is it doing, and is it
     * stuck.
     */
    private void renderSplashStatus() {
        if (splashStatus == null) return;
        if (splashStartedAt < 0) {
            splashStatus.setText(splashPhase);
            return;
        }
        long seconds = (System.currentTimeMillis() - splashStartedAt) / 1000;
        splashStatus.setText(splashPhase + "（已等待 " + seconds + " 秒）");
    }

    private void showFailure(Throwable error) {
        runOnUiThread(() -> {
            // Freezes both the phase callback and the elapsed timer: whatever
            // failed has to stay on screen until the user acts on it.
            serverWasReady = true;
            if (splash == null) return;
            splash.setVisibility(View.VISIBLE);
            if (splashProgress != null) splashProgress.setVisibility(View.GONE);
            if (splashStatus != null) {
                splashStatus.setText("启动失败：\n" + error
                        + "\n\n请查看 logcat（OpenMAICNode / OpenMAIC）中的详细日志。");
            }
        });
    }

    // ------------------------------------------------------------ back/exit

    /**
     * The backup/restore entry.
     *
     * Reached from the ongoing notification's action — the one surface that
     * stays available while the app runs, since the WebView owns every touch
     * once the page loads. The splash title is a second, discoverable route for
     * the first launch.
     */
    private void showDataMenu() {
        new android.app.AlertDialog.Builder(this)
                .setTitle("数据")
                .setItems(new String[] {"导出数据…", "恢复数据…", "应用设置…"}, (dialog, which) -> {
                    if (which == 0) startBackup();
                    else if (which == 1) startRestore();
                    else showSettingsDialog();
                })
                .show();
    }

    /**
     * The app's own switches.
     *
     * Deliberately minimal: everything the web UI configures (providers, model
     * settings) already has a screen; this is only for switches that belong to
     * the shell around it.
     */
    /**
     * The always-available settings handle: a small dimmed circle that opens the
     * settings dialog on tap and can be dragged.
     *
     * Dimmed at rest so it does not compete with the page, opaque while
     * touched. Dragging uses raw deltas and writes the final position into the
     * layout params, so the page underneath never sees the gesture.
     *
     * The gear is drawn rather than set as the `⚙` character. That codepoint
     * comes from whichever emoji or symbol font the device maps it to, and on a
     * phone it rendered as anything from a tiny outline to a colour emoji to a
     * missing-glyph box. A vector drawable looks the same everywhere.
     */
    private View buildSettingsHandle() {
        FrameLayout handle = new FrameLayout(this);
        int size = HANDLE_SIZE_DP;

        android.graphics.drawable.GradientDrawable background =
                new android.graphics.drawable.GradientDrawable();
        background.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        background.setColor(Color.argb(242, 255, 255, 255));
        // A stronger outline plus a drop shadow: the earlier version was a
        // white circle at 55% opacity, which vanished against the page's own
        // white toolbars.
        background.setStroke(dp(2), Color.argb(90, 0, 0, 0));
        handle.setBackground(background);
        handle.setElevation(dp(4));
        handle.setAlpha(RESTING_ALPHA);
        handle.setContentDescription("应用设置");

        android.widget.ImageView gear = new android.widget.ImageView(this);
        gear.setImageDrawable(new GearDrawable(dp(20), Color.rgb(31, 41, 55)));
        gear.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        FrameLayout.LayoutParams gearParams = new FrameLayout.LayoutParams(dp(20), dp(20));
        gearParams.gravity = android.view.Gravity.CENTER;
        handle.addView(gear, gearParams);

        handle.setOnClickListener(v -> showSettingsDialog());

        handle.setOnTouchListener(new View.OnTouchListener() {
            private float downRawX, downRawY;
            private int downLeft, downTop;
            private boolean dragging;

            @Override
            public boolean onTouch(View view, android.view.MotionEvent event) {
                FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) view.getLayoutParams();
                switch (event.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN:
                        downRawX = event.getRawX();
                        downRawY = event.getRawY();
                        // Measure where the handle actually is rather than
                        // trusting the margins: while gravity-anchored the
                        // margins are zero and the view sits at its anchor.
                        int[] location = new int[2];
                        view.getLocationInWindow(location);
                        downLeft = location[0];
                        downTop = location[1];
                        dragging = false;
                        view.setAlpha(1f);
                        // Consume the down. Returning false here ended the
                        // gesture before it started: the parent keeps the
                        // stream, no ACTION_MOVE ever arrives, and dragging did
                        // nothing at all. A tap is distinguished on release
                        // instead — see below.
                        view.getParent().requestDisallowInterceptTouchEvent(true);
                        return true;
                    case android.view.MotionEvent.ACTION_MOVE: {
                        float dx = event.getRawX() - downRawX;
                        float dy = event.getRawY() - downRawY;
                        if (!dragging && Math.hypot(dx, dy) < dp(8)) return true;
                        dragging = true;
                        params.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
                        int[] clamped = clampToScreen(downLeft + Math.round(dx), downTop + Math.round(dy));
                        params.leftMargin = clamped[0];
                        params.topMargin = clamped[1];
                        view.setLayoutParams(params);
                        return true;
                    }
                    case android.view.MotionEvent.ACTION_UP:
                    case android.view.MotionEvent.ACTION_CANCEL:
                        view.setAlpha(RESTING_ALPHA);
                        // Hand the stream back, or the parent keeps skipping
                        // interception for the rest of the session.
                        view.getParent().requestDisallowInterceptTouchEvent(false);
                        if (event.getActionMasked() == android.view.MotionEvent.ACTION_UP
                                && Math.hypot(event.getRawX() - downRawX, event.getRawY() - downRawY) < dp(8)) {
                            // A press that never travelled: treat it as the tap
                            // it was meant to be.
                            view.performClick();
                            return true;
                        }
                        if (dragging) {
                            // Settle against the nearer side, so the handle
                            // stops being something the user has to place and
                            // becomes something parked out of the way.
                            int[] snapped = snapToEdge(params.leftMargin, params.topMargin);
                            params.leftMargin = snapped[0];
                            params.topMargin = snapped[1];
                            view.setLayoutParams(params);
                            rememberHandlePosition(params.leftMargin, params.topMargin);
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });
        return handle;
    }

    /** Size of the handle in dp. Also its tap target. */
    private static final int HANDLE_SIZE_DP = 44;

    /** Opacity at rest: visible against the page without shouting. */
    private static final float RESTING_ALPHA = 0.82f;

    /**
     * Keep the handle fully on screen.
     *
     * The old drag only clamped at zero, so a gesture toward the edge could park
     * the handle past the right or bottom boundary — still present in the
     * hierarchy, invisible, and impossible to grab again. The limits are the
     * parent's measured size, and they are recomputed on every move so a
     * rotation mid-drag cannot leave it outside.
     */
    private int[] clampToScreen(int left, int top) {
        View parent = settingsHandle != null ? (View) settingsHandle.getParent() : null;
        int width = parent != null ? parent.getWidth() : getResources().getDisplayMetrics().widthPixels;
        int height = parent != null ? parent.getHeight() : getResources().getDisplayMetrics().heightPixels;
        int size = dp(HANDLE_SIZE_DP);
        int margin = dp(4);
        int maxLeft = Math.max(margin, width - size - margin);
        int maxTop = Math.max(margin, height - size - margin);
        return new int[] {
            Math.min(Math.max(left, margin), maxLeft),
            Math.min(Math.max(top, margin), maxTop),
        };
    }

    /**
     * Move the handle to whichever side edge is nearer, keeping its height.
     *
     * Leaves the page's middle column — the part being read — uncovered, and
     * makes the handle's position predictable instead of wherever a finger
     * happened to lift.
     */
    private int[] snapToEdge(int left, int top) {
        View parent = settingsHandle != null ? (View) settingsHandle.getParent() : null;
        int width = parent != null ? parent.getWidth() : getResources().getDisplayMetrics().widthPixels;
        int size = dp(HANDLE_SIZE_DP);
        int margin = dp(8);
        int centre = left + size / 2;
        int snappedLeft = centre < width / 2 ? margin : Math.max(margin, width - size - margin);
        int[] clamped = clampToScreen(snappedLeft, top);
        return clamped;
    }

    /**
     * A gear, drawn.
     *
     * Eight teeth around a ring with a hollow centre. Drawn rather than loaded
     * from a resource so it inherits the handle's size and colour and needs no
     * density-specific asset, and drawn rather than set as `⚙` because that
     * codepoint resolves to an emoji font on many phones — different shape,
     * different colour, sometimes a missing-glyph box.
     */
    private static final class GearDrawable extends android.graphics.drawable.Drawable {
        private final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path path = new android.graphics.Path();

        GearDrawable(int size, int colour) {
            paint.setColor(colour);
            paint.setStyle(android.graphics.Paint.Style.FILL);
            setBounds(0, 0, size, size);
            build(size);
        }

        private void build(int size) {
            float centre = size / 2f;
            float outer = size * 0.5f;
            float inner = size * 0.34f;
            int teeth = 8;
            path.reset();
            // Alternating radii around a circle produce the teeth: eight points
            // at the outer radius, eight at the inner one between them.
            for (int i = 0; i < teeth * 2; i += 1) {
                float angle = (float) (Math.PI * i / teeth);
                float radius = (i % 2 == 0) ? outer : inner;
                float x = centre + radius * (float) Math.cos(angle);
                float y = centre + radius * (float) Math.sin(angle);
                if (i == 0) path.moveTo(x, y);
                else path.lineTo(x, y);
            }
            path.close();
            // Hollow centre, so it reads as a gear rather than a flower.
            float hole = size * 0.17f;
            path.addCircle(centre, centre, hole, android.graphics.Path.Direction.CCW);
        }

        @Override
        public void draw(android.graphics.Canvas canvas) {
            canvas.drawPath(path, paint);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
            invalidateSelf();
        }

        @Override
        public void setColorFilter(android.graphics.ColorFilter filter) {
            paint.setColorFilter(filter);
            invalidateSelf();
        }

        @Override
        public int getOpacity() {
            return android.graphics.PixelFormat.OPAQUE;
        }
    }

    /**
     * Restore where the user last parked the handle, if they moved it.
     *
     * A remembered position wins over the default, with two exceptions:
     *
     *   - a spot that lands on the bottom composer is ignored. The default moved
     *     up from 96dp to 220dp precisely because that area is occupied on every
     *     page that matters, so a position saved against the old default — or
     *     one dragged there by accident — would reintroduce the problem.
     *   - a spot outside the current screen is clamped back in. A saved value
     *     comes from whatever orientation it was saved in, so rotating to
     *     landscape and back, or a differently sized window, can leave the
     *     coordinates past the edge — where the handle is invisible and
     *     unreachable.
     */
    private void restoreHandlePosition(FrameLayout.LayoutParams params) {
        android.content.SharedPreferences prefs = getSharedPreferences("openmaic", MODE_PRIVATE);
        int left = prefs.getInt("handleLeft", -1);
        int top = prefs.getInt("handleTop", -1);
        if (left < 0 || top < 0) return;

        int screenHeight = getResources().getDisplayMetrics().heightPixels;
        int handleHeight = dp(HANDLE_SIZE_DP);
        if (top + handleHeight > screenHeight - dp(200)) {
            // Landed in the composer strip: forget it and keep the new default.
            prefs.edit().remove("handleLeft").remove("handleTop").apply();
            return;
        }

        int[] clamped = clampToScreen(left, top);
        params.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
        params.leftMargin = clamped[0];
        params.topMargin = clamped[1];
        if (clamped[0] != left || clamped[1] != top) {
            // The view hierarchy has no width yet during layout, so the clamp
            // above used the display metrics; persist the corrected value so the
            // next launch starts from somewhere reachable.
            rememberHandlePosition(clamped[0], clamped[1]);
        }
    }

    private void rememberHandlePosition(int left, int top) {
        getSharedPreferences("openmaic", MODE_PRIVATE)
                .edit()
                .putInt("handleLeft", left)
                .putInt("handleTop", top)
                .apply();
    }

    private void showSettingsDialog() {
        android.widget.LinearLayout panel = new android.widget.LinearLayout(this);
        panel.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = dp(20);
        panel.setPadding(pad, dp(8), pad, dp(8));

        panel.addView(sectionLabel("本地服务"));

        android.widget.CheckBox allowLocal = new android.widget.CheckBox(this);
        allowLocal.setText("允许访问局域网模型服务");
        allowLocal.setChecked(DeviceSettings.readAllowLocalNetworks(this));
        panel.addView(allowLocal);

        panel.addView(
                hint(
                        "勾选后，模型服务商可以填写局域网地址（如 LM Studio、Ollama 的 http://192.168.x.x:端口）。\n\n修改在下次启动应用后生效。\n\n仅在你信任所在网络时开启。"));

        panel.addView(sectionLabel("更新"));

        android.widget.CheckBox autoCheck = new android.widget.CheckBox(this);
        autoCheck.setText("每次启动检查更新");
        autoCheck.setChecked(DeviceSettings.readAutoCheckUpdates(this));
        panel.addView(autoCheck);

        panel.addView(
                hint(
                        "开启后，启动时向 GitHub 查询是否有新版本；关闭时只在下面手动检查。\n\n"
                                + "检查只读取公开发布信息，不需要账号，也不会发送任何使用数据。"));

        android.widget.TextView channelLabel = new android.widget.TextView(this);
        channelLabel.setText("接收哪个版本");
        channelLabel.setTextSize(14);
        channelLabel.setPadding(0, dp(12), 0, dp(6));
        panel.addView(channelLabel);

        android.widget.RadioGroup channels = new android.widget.RadioGroup(this);
        channels.setOrientation(android.widget.RadioGroup.VERTICAL);

        android.widget.RadioButton release = new android.widget.RadioButton(this);
        release.setId(View.generateViewId());
        release.setText("正式版（只提示正式发布）");
        channels.addView(release);

        android.widget.RadioButton preview = new android.widget.RadioButton(this);
        preview.setId(View.generateViewId());
        preview.setText("预览版（含预发布构建）");
        channels.addView(preview);

        boolean wantsPreview =
                DeviceSettings.CHANNEL_PREVIEW.equals(DeviceSettings.readUpdateChannel(this));
        if (wantsPreview) preview.setChecked(true);
        else release.setChecked(true);
        panel.addView(channels);

        panel.addView(
                hint(
                        "目前所有已发布的构建都是预发布版，所以「正式版」暂时查不到任何更新——"
                                + "它要等第一个正式版发布后才有内容。想跟进最新修复就选「预览版」。"));

        android.widget.TextView current = new TextView(this);
        current.setText("当前版本：" + UpdateChecker.installedVersion(this));
        current.setTextSize(13);
        current.setTextColor(Color.rgb(107, 114, 128));
        current.setPadding(0, dp(12), 0, 0);
        panel.addView(current);

        android.widget.Button checkNow = new android.widget.Button(this);
        checkNow.setText("立即检查更新");
        checkNow.setAllCaps(false);
        panel.addView(checkNow);

        // The dialog body can exceed the screen once all of this is in it.
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(panel);

        android.app.AlertDialog dialog =
                new android.app.AlertDialog.Builder(this)
                        .setTitle("应用设置")
                        .setView(scroll)
                        .setNegativeButton("取消", null)
                        .setPositiveButton("保存", null)
                        .create();

        checkNow.setOnClickListener(
                view -> {
                    String channel =
                            channels.getCheckedRadioButtonId() == preview.getId()
                                    ? DeviceSettings.CHANNEL_PREVIEW
                                    : DeviceSettings.CHANNEL_RELEASE;
                    checkForUpdates(channel, true);
                });

        dialog.setOnShowListener(
                ignored -> {
                    // Set the listener after showing so validation can keep the
                    // dialog open instead of dismissing on a failed save.
                    dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
                            .setOnClickListener(
                                    view -> {
                                        boolean localChecked = allowLocal.isChecked();
                                        boolean autoChecked = autoCheck.isChecked();
                                        String channel =
                                                channels.getCheckedRadioButtonId() == preview.getId()
                                                        ? DeviceSettings.CHANNEL_PREVIEW
                                                        : DeviceSettings.CHANNEL_RELEASE;
                                        if (localChecked == DeviceSettings.readAllowLocalNetworks(this)
                                                && autoChecked == DeviceSettings.readAutoCheckUpdates(this)
                                                && channel.equals(DeviceSettings.readUpdateChannel(this))) {
                                            dialog.dismiss();
                                            return;
                                        }
                                        try {
                                            JSONObject changes = new JSONObject();
                                            changes.put(DeviceSettings.KEY_ALLOW_LOCAL_NETWORKS, localChecked);
                                            changes.put(DeviceSettings.KEY_AUTO_CHECK_UPDATES, autoChecked);
                                            changes.put(DeviceSettings.KEY_UPDATE_CHANNEL, channel);
                                            DeviceSettings.write(this, changes);
                                            toast(
                                                    localChecked
                                                                    != DeviceSettings.readAllowLocalNetworks(this)
                                                            ? "设置已保存"
                                                            : "设置已保存，局域网开关下次启动生效");
                                            dialog.dismiss();
                                        } catch (Exception error) {
                                            Log.e(TAG, "save settings failed", error);
                                            toast("保存失败：" + error.getMessage());
                                        }
                                    });
                });
        dialog.show();
    }

    private android.widget.TextView sectionLabel(String text) {
        android.widget.TextView label = new android.widget.TextView(this);
        label.setText(text);
        label.setTextSize(13);
        label.setTextColor(Color.rgb(55, 65, 81));
        label.setPadding(0, dp(16), 0, dp(4));
        return label;
    }

    private android.widget.TextView hint(String text) {
        android.widget.TextView view = new android.widget.TextView(this);
        view.setText(text);
        view.setTextSize(13);
        view.setTextColor(Color.rgb(107, 114, 128));
        view.setPadding(0, dp(6), 0, dp(4));
        return view;
    }

    /**
     * Ask GitHub for the newest build this channel accepts.
     *
     * @param manual true when the user pressed the button, which is when an
     *               error or a "nothing newer" has to be reported; a launch-time
     *               check stays silent unless it finds something.
     */
    private void checkForUpdates(String channel, boolean manual) {
        if (manual) toast("正在检查更新…");
        new Thread(
                        () -> {
                            UpdateChecker.Result result = UpdateChecker.check(this, channel);
                            runOnUiThread(
                                    () -> {
                                        if (result.error != null) {
                                            if (manual) {
                                                new android.app.AlertDialog.Builder(this)
                                                        .setTitle("检查更新失败")
                                                        .setMessage(result.error)
                                                        .setPositiveButton("知道了", null)
                                                        .show();
                                            }
                                            return;
                                        }
                                        if (!result.available) {
                                            if (manual) {
                                                new android.app.AlertDialog.Builder(this)
                                                        .setTitle("已是最新")
                                                        .setMessage(
                                                                "当前版本 "
                                                                        + UpdateChecker.installedVersion(this)
                                                                        + " 没有更新。\n\n"
                                                                        + (DeviceSettings.CHANNEL_RELEASE.equals(channel)
                                                                                ? "你选的是「正式版」通道；预发布构建不会在这里提示。"
                                                                                : "预览通道也还没有更新的构建。"))
                                                        .setPositiveButton("知道了", null)
                                                        .show();
                                            }
                                            return;
                                        }
                                        showUpdateAvailable(result);
                                    });
                        },
                        "openmaic-update")
                .start();
    }

    private void showUpdateAvailable(UpdateChecker.Result result) {
        String notes = plainText(result.notes);
        if (notes.length() > 1200) notes = notes.substring(0, 1200) + "…";
        new android.app.AlertDialog.Builder(this)
                .setTitle("有新版本 " + result.version)
                .setMessage(notes.isEmpty() ? "打开下载页获取新版本。" : notes)
                .setNegativeButton("以后", null)
                .setPositiveButton(
                        "去下载",
                        (dialog, which) -> {
                            try {
                                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(result.apkUrl)));
                            } catch (Exception noBrowser) {
                                Log.w(TAG, "cannot open download url", noBrowser);
                                toast("没有可用的浏览器");
                            }
                        })
                .show();
    }

    /**
     * Strip the Markdown the release notes are written in.
     *
     * An AlertDialog renders plain text, so headings arrived as literal `###`
     * and bold text as `**`, which reads like a transmission error rather than
     * a changelog. Only the constructs that actually appear in these notes are
     * handled; this is not a general Markdown renderer and should not pretend to
     * be one.
     */
    private static String plainText(String markdown) {
        if (markdown == null) return "";
        String text = markdown;
        // Links: keep the label, drop the URL, unless the label is the URL.
        text = text.replaceAll("\\[([^\\]]+)\\]\\((https?://[^)]+)\\)", "$1");
        // Headings and emphasis markers.
        text = text.replaceAll("(?m)^#{1,6}\\s*", "");
        text = text.replaceAll("\\*\\*([^*]+)\\*\\*", "$1");
        text = text.replaceAll("(?m)^\\s*[-*]\\s+", "· ");
        // Table separator rows carry no meaning once the pipes are gone.
        text = text.replaceAll("(?m)^\\s*\\|?[\\s:|-]+\\|\\s*$", "");
        text = text.replace('|', ' ');
        return text.trim();
    }

    /**
     * Ask where to put a file the page produced.
     *
     * `ACTION_CREATE_DOCUMENT` rather than a fixed directory: the user picks the
     * location (Downloads, Drive, an SD card) and Android grants this app write
     * access to exactly that file, so nothing needs a storage permission.
     *
     * Called on the UI thread from the bridge.
     */
    void startSavePicker() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(FileBridge.mimeType())
                .putExtra(Intent.EXTRA_TITLE, FileBridge.suggestedName());
        try {
            startActivityForResult(intent, REQUEST_SAVE_FILE);
        } catch (Exception error) {
            Log.w(TAG, "no document provider to save into", error);
            toast("没有可用的文件保存位置");
            FileBridge.clearPending();
        }
    }

    private void startBackup() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/zip")
                .putExtra(Intent.EXTRA_TITLE, DataBackup.suggestedFileName());
        try {
            startActivityForResult(intent, REQUEST_BACKUP);
        } catch (Exception error) {
            Log.w(TAG, "no document provider for backup", error);
            toast("没有可用的文件选择器");
        }
    }

    private void startRestore() {
        new android.app.AlertDialog.Builder(this)
                .setTitle("恢复数据")
                .setMessage("这会用备份文件替换当前的课程与设置。\n当前数据会在替换前保留一份，成功后才删除。")
                .setNegativeButton("取消", null)
                .setPositiveButton("选择文件", (dialog, which) -> {
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                            .addCategory(Intent.CATEGORY_OPENABLE)
                            .setType("application/zip");
                    try {
                        startActivityForResult(intent, REQUEST_RESTORE);
                    } catch (Exception error) {
                        Log.w(TAG, "no document provider for restore", error);
                        toast("没有可用的文件选择器");
                    }
                })
                .show();
    }

    /** Run a backup operation off the UI thread and report the outcome. */
    private void runDataTask(String working, java.util.concurrent.Callable<String> task) {
        toast(working);
        new Thread(() -> {
            try {
                String summary = task.call();
                runOnUiThread(() -> toast("完成：" + summary));
            } catch (Exception error) {
                Log.e(TAG, "data task failed", error);
                runOnUiThread(() -> toast("失败：" + error.getMessage()));
            }
        }, "openmaic-data").start();
    }

    private void toast(String message) {
        runOnUiThread(() -> android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show());
    }

    @Override
    public void onBackPressed() {
        // In the web surface, back first unwinds the page's own history. Once
        // there is nowhere left to go it lands on the native home rather than
        // leaving the app — before this, a user who entered the web had no way
        // back to the shell at all.
        if (webView != null && webView.getVisibility() == View.VISIBLE) {
            if (webView.canGoBack()) {
                webView.goBack();
                return;
            }
            showShell();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == FILE_CHOOSER_REQUEST && fileChooserCallback != null) {
            fileChooserCallback.onReceiveValue(
                    WebChromeClient.FileChooserParams.parseResult(resultCode, data));
            fileChooserCallback = null;
            return;
        }
        if (requestCode == REQUEST_BACKUP) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                Uri target = data.getData();
                runDataTask("正在导出…", () -> DataBackup.exportTo(this, target));
            }
            return;
        }
        if (requestCode == REQUEST_RESTORE) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                Uri source = data.getData();
                runDataTask("正在恢复…", () -> {
                    String summary = DataBackup.importFrom(this, source);
                    // The running server holds the old database open; the new
                    // files only take effect on a fresh launch.
                    return summary + "\n请重启 OpenMAIC 使恢复的数据生效。";
                });
            }
            return;
        }
        if (requestCode == REQUEST_SAVE_FILE) {
            Uri target = (resultCode == RESULT_OK && data != null) ? data.getData() : null;
            if (target == null) {
                // The user backed out of the picker. Nothing to write, and no
                // error worth a toast: cancelling is not a failure.
                FileBridge.clearPending();
                return;
            }
            runDataTask("正在保存…", () -> {
                FileBridge.put(this, target);
                return "文件已保存";
            });
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // The runtime lives in this process, so a process kill takes the server
        // with it and the WebView is left holding a page whose backend is gone.
        // Rather than let the user click into dead buttons, re-check the port
        // and say so. A restart is not attempted: node::Start can only run once
        // per process, so reviving it would need a fresh process.
        if (serverWasReady && webView != null) {
            new Thread(() -> {
                if (portAcceptsConnections()) return;
                runOnUiThread(this::showServerGone);
            }, "openmaic-health").start();
        }
    }

    private void showServerGone() {
        if (splash == null) return;
        splash.setVisibility(View.VISIBLE);
        if (splashProgress != null) splashProgress.setVisibility(View.GONE);
        if (splashStatus != null) {
            splashStatus.setText("本地服务已停止（应用被系统回收）。\n请重新启动 OpenMAIC。");
        }
    }

    @Override
    protected void onDestroy() {
        // The native side holds a global reference to this activity; dropping it
        // here is what lets a destroyed activity be collected, and stops
        // callbacks into an object whose views are gone.
        NodeRuntime.setStatusListener(null);
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        // Only stop the service when the activity is finishing: a rotation or a
        // configuration change also destroys it, and tearing the service down
        // then would leave the runtime unprotected for the recreated activity.
        if (isFinishing()) {
            ServerKeepAliveService.stop(this);
        }
        super.onDestroy();
    }
}
