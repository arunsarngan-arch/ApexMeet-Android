package online.apexmeet.app;

import android.Manifest;
import android.app.DownloadManager;
import android.app.PictureInPictureParams;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.util.Log;
import android.util.Rational;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ProgressBar;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

public class MainActivity extends AppCompatActivity {

    private static final String TAG = "ApexMeet-Main";
    private static final String PREFS_NAME = "ApexMeetPrefs";

    private WebView webView;
    private ProgressBar progressBar;
    private SwipeRefreshLayout swipeRefreshLayout;
    private boolean isTransferActive = false;

    private WebRtcChromeClient chromeClient;
    private GitHubUpdateManager updateManager;
    private AndroidFileSaver fileSaver;
    private SharedPreferences prefs;

    // File Picker Callback for Peer-to-Peer file transfers
    private ValueCallback<Uri[]> uploadMessageCallback;
    private ActivityResultLauncher<Intent> filePickerLauncher;
    private ActivityResultLauncher<String[]> permissionLauncher;
    private ActivityResultLauncher<Intent> installPermissionLauncher;
    private ActivityResultLauncher<Uri> folderPickerLauncher;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        // Ensure any prior dev server override is cleared so app always connects to official website
        prefs.edit().remove("server_url").apply();
        fileSaver = new AndroidFileSaver(this, prefs);

        webView = findViewById(R.id.webView);
        progressBar = findViewById(R.id.progressBar);
        swipeRefreshLayout = findViewById(R.id.swipeRefreshLayout);

        setupLaunchers();
        setupWebView();
        setupSwipeRefresh();
        setupBackNavigation();

        // Always connect directly to official ApexMeet website
        loadUrl(getString(R.string.default_server_url));

        // Check GitHub Releases for optional app updates when online
        updateManager = new GitHubUpdateManager(this);
        updateManager.checkForUpdatesOnLaunch();
    }

    private void setupLaunchers() {
        // File picker result launcher
        filePickerLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (uploadMessageCallback != null) {
                        Uri[] results = null;
                        if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                            if (result.getData().getClipData() != null) {
                                int count = result.getData().getClipData().getItemCount();
                                results = new Uri[count];
                                for (int i = 0; i < count; i++) {
                                    results[i] = result.getData().getClipData().getItemAt(i).getUri();
                                }
                            } else if (result.getData().getData() != null) {
                                results = new Uri[]{result.getData().getData()};
                            }
                        }
                        uploadMessageCallback.onReceiveValue(results);
                        uploadMessageCallback = null;
                    }
                }
        );

        // Native Camera & Mic permission launcher
        permissionLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestMultiplePermissions(),
                permissions -> {
                    boolean allGranted = true;
                    for (Boolean granted : permissions.values()) {
                        if (!granted) {
                            allGranted = false;
                            break;
                        }
                    }
                    if (chromeClient != null) {
                        chromeClient.onNativePermissionsResult(allGranted);
                    }
                }
        );

        // Unknown-sources install permission settings launcher (Android 8.0+)
        installPermissionLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (updateManager != null) {
                        updateManager.onInstallPermissionResult();
                    }
                }
        );

        // Destination folder picker for received P2P files
        folderPickerLauncher = registerForActivityResult(
                new ActivityResultContracts.OpenDocumentTree(),
                treeUri -> {
                    if (treeUri != null && fileSaver != null) {
                        fileSaver.onFolderPicked(treeUri);
                    }
                }
        );
    }

    private void setupWebView() {
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setLoadsImagesAutomatically(true);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setSupportZoom(true);
        settings.setBuiltInZoomControls(false);

        // CRITICAL FOR WEBRTC: Allow media streams without manual user gestures
        settings.setMediaPlaybackRequiresUserGesture(false);

        // Enforce strict HTTPS without mixed content
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
            CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);
        }

        // Custom User-Agent tag to identify Android app client
        String defaultUa = settings.getUserAgentString();
        settings.setUserAgentString(defaultUa + " ApexMeet-Android/" + BuildConfig.VERSION_NAME);

        // WebRTC & Chrome Client
        chromeClient = new WebRtcChromeClient(this, progressBar);
        webView.setWebChromeClient(chromeClient);
        webView.addJavascriptInterface(fileSaver, "ApexMeetAndroid");

        // WebView Client with meeting room detection
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                handleMeetingState(url);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                swipeRefreshLayout.setRefreshing(false);
                handleMeetingState(url);
                injectAndroidFolderUiIfNeeded(view);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (request.isForMainFrame()) {
                    Log.e(TAG, "Connection error: " + error.getDescription());
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String scheme = uri != null ? uri.getScheme() : null;
                String host = uri != null ? uri.getHost() : null;
                // Keep official HTTPS ApexMeet pages inside WebView
                if ("https".equalsIgnoreCase(scheme)
                        && ("apexmeet.online".equalsIgnoreCase(host) || "www.apexmeet.online".equalsIgnoreCase(host))) {
                    return false;
                }
                // External links (e.g. documentation, terms) open in system browser
                try {
                    Intent intent = new Intent(Intent.ACTION_VIEW, uri);
                    startActivity(intent);
                    return true;
                } catch (Exception e) {
                    return false;
                }
            }
        });

        // Native Download Listener for Peer-to-Peer file transfers
        webView.setDownloadListener((url, userAgent, contentDisposition, mimetype, contentLength) -> {
            try {
                DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
                request.setMimeType(mimetype);
                String cookies = CookieManager.getInstance().getCookie(url);
                request.addRequestHeader("cookie", cookies);
                request.addRequestHeader("User-Agent", userAgent);
                request.setDescription("Downloading file from ApexMeet transfer...");
                request.setTitle(URLUtil.guessFileName(url, contentDisposition, mimetype));
                request.allowScanningByMediaScanner();
                request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, URLUtil.guessFileName(url, contentDisposition, mimetype));

                DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
                if (dm != null) {
                    dm.enqueue(request);
                    Toast.makeText(MainActivity.this, "Download started: " + URLUtil.guessFileName(url, contentDisposition, mimetype), Toast.LENGTH_SHORT).show();
                }
            } catch (Exception e) {
                Log.e(TAG, "Failed to download file via DownloadManager", e);
                // Fallback: Intent open
                try {
                    Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                    startActivity(intent);
                } catch (Exception ignored) {}
            }
        });
    }

    private void handleMeetingState(String url) {
        boolean isInMeeting = url != null && url.contains("/meeting/");
        // In an active video conference or active file transfer:
        // 1. Disable pull-to-refresh to prevent accidental disconnect
        // 2. Keep screen on continuously
        boolean keepAlive = isInMeeting || isTransferActive;
        swipeRefreshLayout.setEnabled(!keepAlive);
        webView.setKeepScreenOn(keepAlive);
    }

    public void setTransferActive(boolean active) {
        this.isTransferActive = active;
        handleMeetingState(webView != null ? webView.getUrl() : null);
    }

    private void setupSwipeRefresh() {
        swipeRefreshLayout.setColorSchemeColors(
                ContextCompat.getColor(this, R.color.primary_navy),
                ContextCompat.getColor(this, R.color.accent_blue),
                ContextCompat.getColor(this, R.color.accent_gold)
        );
        // Only allow pull-to-refresh when WebView is scrolled to top AND no meeting/transfer is active
        swipeRefreshLayout.setOnChildScrollUpCallback((parent, child) -> {
            if (isTransferActive || isInMeeting()) return true;
            return webView != null && webView.getScrollY() > 0;
        });
        swipeRefreshLayout.setOnRefreshListener(() -> webView.reload());
    }

    private void setupBackNavigation() {
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                String currentUrl = webView.getUrl();
                if (currentUrl != null && currentUrl.contains("/meeting/")) {
                    new AlertDialog.Builder(MainActivity.this)
                            .setTitle("Leave Meeting?")
                            .setMessage("Are you sure you want to leave this video meeting?")
                            .setPositiveButton("Leave", (dialog, which) -> {
                                if (webView.canGoBack()) {
                                    webView.goBack();
                                } else {
                                    loadUrl(getString(R.string.default_server_url));
                                }
                            })
                            .setNegativeButton("Stay", null)
                            .show();
                } else if (webView.canGoBack()) {
                    webView.goBack();
                } else {
                    finish();
                }
            }
        });
    }

    public void loadUrl(String url) {
        if (url != null && !url.isEmpty()) {
            Log.d(TAG, "Loading URL: " + url);
            webView.loadUrl(url);
        }
    }

    public void requestNativePermissions(String[] permissions) {
        permissionLauncher.launch(permissions);
    }

    public ActivityResultLauncher<Intent> getFilePickerLauncher() {
        return filePickerLauncher;
    }

    public void setUploadMessageCallback(ValueCallback<Uri[]> callback) {
        this.uploadMessageCallback = callback;
    }

    public boolean isInMeeting() {
        String currentUrl = webView != null ? webView.getUrl() : null;
        return currentUrl != null && currentUrl.contains("/meeting/");
    }

    public void launchInstallPermissionSettings(Intent intent) {
        if (installPermissionLauncher != null) {
            installPermissionLauncher.launch(intent);
        }
    }

    public void launchFolderPicker() {
        if (folderPickerLauncher != null) {
            folderPickerLauncher.launch(null);
        }
    }

    public void evaluateJs(String script) {
        if (webView != null && script != null) {
            webView.evaluateJavascript(script, null);
        }
    }

    /**
     * Ensures the Data Transfer destination folder button & native blob download saving work
     * even before the live website server is re-deployed with the latest HTML/JS updates.
     */
    private void injectAndroidFolderUiIfNeeded(WebView view) {
        if (view == null) return;
        String js = "(function(){"
                + "if(!window.ApexMeetAndroid) return;"
                + "try{ if('showDirectoryPicker' in window){ delete window.showDirectoryPicker; } }catch(e){}"
                + "var card = document.querySelector('.card-data-transfer');"
                + "var folderName = 'Downloads';"
                + "try { folderName = window.ApexMeetAndroid.getDestinationFolderName() || 'Downloads'; } catch(e){}"
                + "var isCustom = folderName && folderName !== 'Downloads';"
                + "var existingBtn = document.getElementById('btn-dt-dest-folder');"
                + "if(!existingBtn && card){"
                + "  if(!document.getElementById('apexmeet-android-folder-style')){"
                + "    var st = document.createElement('style');"
                + "    st.id = 'apexmeet-android-folder-style';"
                + "    st.textContent = '.dt-dest-folder-btn{position:absolute;top:12px;right:12px;z-index:5;display:inline-flex;align-items:center;gap:5px;padding:6px 8px;border-radius:9px;background:rgba(30,58,138,0.08);border:1px solid rgba(30,58,138,0.22);color:#1E3A8A;cursor:pointer;font-size:0.72rem;font-weight:500;line-height:1;} .dt-dest-folder-btn.has-custom{background:rgba(16,185,129,0.12);border-color:rgba(16,185,129,0.4);color:#047857;} .dt-dest-folder-label{max-width:72px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;} .dt-dest-folder-label:empty{display:none;}';"
                + "    document.head.appendChild(st);"
                + "  }"
                + "  card.style.position = 'relative';"
                + "  var btn = document.createElement('button');"
                + "  btn.type = 'button';"
                + "  btn.id = 'btn-dt-dest-folder';"
                + "  btn.className = 'dt-dest-folder-btn' + (isCustom ? ' has-custom' : '');"
                + "  btn.title = 'Receiving folder: ' + folderName + ' (tap to change)';"
                + "  btn.setAttribute('aria-label', 'Choose destination folder for received files');"
                + "  btn.innerHTML = '<svg width=\"16\" height=\"16\" viewBox=\"0 0 24 24\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"2\" stroke-linecap=\"round\" stroke-linejoin=\"round\"><path d=\"M4 20h16a2 2 0 0 0 2-2V8a2 2 0 0 0-2-2h-7.93a2 2 0 0 1-1.66-.9l-.82-1.2A2 2 0 0 0 7.93 3H4a2 2 0 0 0-2 2v13c0 1.1.9 2 2 2Z\"/></svg><span class=\"dt-dest-folder-label\" id=\"dt-dest-folder-label\">' + (isCustom ? folderName : '') + '</span>';"
                + "  btn.addEventListener('click', function(e){ e.stopPropagation(); try{ window.ApexMeetAndroid.pickDestinationFolder(); }catch(err){} });"
                + "  card.insertBefore(btn, card.firstChild);"
                + "  existingBtn = btn;"
                + "} else if(existingBtn) {"
                + "  existingBtn.style.display = 'inline-flex';"
                + "  existingBtn.classList.toggle('has-custom', !!isCustom);"
                + "  existingBtn.title = 'Receiving folder: ' + folderName + ' (tap to change)';"
                + "  var lbl = document.getElementById('dt-dest-folder-label');"
                + "  if(lbl) lbl.textContent = isCustom ? folderName : '';"
                + "}"
                + "if(!window.onAndroidDestFolderChanged){"
                + "  window.onAndroidDestFolderChanged = function(name){"
                + "    var b = document.getElementById('btn-dt-dest-folder');"
                + "    var l = document.getElementById('dt-dest-folder-label');"
                + "    var d = (name || 'Downloads').trim();"
                + "    var c = d && d !== 'Downloads';"
                + "    if(b){ b.classList.toggle('has-custom', !!c); b.title = 'Receiving folder: ' + d + ' (tap to change)'; }"
                + "    if(l){ l.textContent = c ? d : ''; }"
                + "  };"
                + "}"
                + "if(!window.__apexMeetAndroidBlobHook){"
                + "  window.__apexMeetAndroidBlobHook = true;"
                + "  var origClick = HTMLAnchorElement.prototype.click;"
                + "  HTMLAnchorElement.prototype.click = function(){"
                + "    if(this && this.download && this.href && this.href.indexOf('blob:') === 0 && window.ApexMeetAndroid && window.ApexMeetAndroid.startFileSave){"
                + "      var blobUrl = this.href; var fname = this.download || 'apexmeet_file';"
                + "      fetch(blobUrl).then(function(r){ return r.blob(); }).then(async function(blob){"
                + "        var sid = window.ApexMeetAndroid.startFileSave(fname, fname, blob.type || 'application/octet-stream');"
                + "        if(!sid) return;"
                + "        var step = 262144; var off = 0;"
                + "        while(off < blob.size){"
                + "          var buf = await blob.slice(off, off + step).arrayBuffer();"
                + "          var bytes = new Uint8Array(buf); var bin = '';"
                + "          for(var i=0;i<bytes.length;i+=32768){ bin += String.fromCharCode.apply(null, bytes.subarray(i, i+32768)); }"
                + "          if(!window.ApexMeetAndroid.appendFileChunk(sid, btoa(bin))){ window.ApexMeetAndroid.cancelFileSave(sid); return; }"
                + "          off += step;"
                + "        }"
                + "        window.ApexMeetAndroid.finishFileSave(sid);"
                + "      }).catch(function(){});"
                + "      return;"
                + "    }"
                + "    return origClick.apply(this, arguments);"
                + "  };"
                + "}"
                + "})();";
        view.evaluateJavascript(js, null);
    }

    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        // Automatic Picture-in-Picture mode during active video meetings (Android 8.0+)
        String currentUrl = webView.getUrl();
        if (currentUrl != null && currentUrl.contains("/meeting/")) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    Rational aspectRatio = new Rational(16, 9);
                    PictureInPictureParams params = new PictureInPictureParams.Builder()
                            .setAspectRatio(aspectRatio)
                            .build();
                    enterPictureInPictureMode(params);
                } catch (Exception e) {
                    Log.e(TAG, "Failed to enter Picture-in-Picture", e);
                }
            }
        }
    }

    @Override
    protected void onDestroy() {
        if (updateManager != null) {
            updateManager.shutdown();
        }
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }
}
