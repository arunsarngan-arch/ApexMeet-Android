package online.apexmeet.app;

import android.Manifest;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.util.Log;
import android.view.View;
import android.webkit.ConsoleMessage;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.widget.ProgressBar;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.List;

public class WebRtcChromeClient extends WebChromeClient {

    private static final String TAG = "ApexMeet-WebRtc";
    private final MainActivity activity;
    private final ProgressBar progressBar;

    private PermissionRequest pendingPermissionRequest;

    public WebRtcChromeClient(MainActivity activity, ProgressBar progressBar) {
        this.activity = activity;
        this.progressBar = progressBar;
    }

    /**
     * Handles WebRTC Camera and Microphone permissions requested by Web pages.
     */
    @Override
    public void onPermissionRequest(final PermissionRequest request) {
        Log.d(TAG, "onPermissionRequest called for origin: " + request.getOrigin());
        Uri originUri = request.getOrigin();
        String scheme = originUri != null ? originUri.getScheme() : null;
        String host = originUri != null ? originUri.getHost() : null;

        // Security: Only grant WebRTC camera/microphone access to official HTTPS apexmeet.online
        boolean isTrustedOrigin = "https".equalsIgnoreCase(scheme)
                && ("apexmeet.online".equalsIgnoreCase(host) || "www.apexmeet.online".equalsIgnoreCase(host));
        if (!isTrustedOrigin) {
            Log.w(TAG, "Permission request rejected for untrusted origin: " + originUri);
            request.deny();
            return;
        }

        List<String> neededAndroidPermissions = new ArrayList<>();
        boolean needsCamera = false;
        boolean needsAudio = false;

        for (String resource : request.getResources()) {
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(resource)) {
                needsCamera = true;
                if (ContextCompat.checkSelfPermission(activity, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    neededAndroidPermissions.add(Manifest.permission.CAMERA);
                }
            } else if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)) {
                needsAudio = true;
                if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    neededAndroidPermissions.add(Manifest.permission.RECORD_AUDIO);
                }
            }
        }

        if (neededAndroidPermissions.isEmpty()) {
            // All native permissions already granted -> grant WebRTC directly
            activity.runOnUiThread(() -> {
                Log.d(TAG, "Granting WebRTC permissions directly");
                request.grant(request.getResources());
            });
        } else {
            // Need native Android runtime permissions -> save request and prompt user
            this.pendingPermissionRequest = request;
            activity.requestNativePermissions(neededAndroidPermissions.toArray(new String[0]));
        }
    }

    public void onNativePermissionsResult(boolean allGranted) {
        if (pendingPermissionRequest != null) {
            if (allGranted) {
                Log.d(TAG, "Native permissions granted -> granting WebRTC request");
                pendingPermissionRequest.grant(pendingPermissionRequest.getResources());
            } else {
                Log.w(TAG, "Native permissions denied by user -> denying WebRTC request");
                pendingPermissionRequest.deny();
                Toast.makeText(activity, R.string.error_camera_mic_denied, Toast.LENGTH_LONG).show();
            }
            pendingPermissionRequest = null;
        }
    }

    /**
     * Handles file chooser for ApexMeet's Peer-to-Peer direct file transfer feature.
     */
    @Override
    public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> filePathCallback, FileChooserParams fileChooserParams) {
        Log.d(TAG, "onShowFileChooser triggered for file transfer upload");
        activity.setUploadMessageCallback(filePathCallback);

        Intent intent = fileChooserParams.createIntent();
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        // Allow selecting all file types for transfer
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);

        try {
            activity.getFilePickerLauncher().launch(intent);
            return true;
        } catch (ActivityNotFoundException e) {
            Log.e(TAG, "File chooser activity not found", e);
            activity.setUploadMessageCallback(null);
            return false;
        }
    }

    @Override
    public void onProgressChanged(WebView view, int newProgress) {
        if (progressBar != null) {
            if (newProgress < 100) {
                progressBar.setVisibility(View.VISIBLE);
                progressBar.setProgress(newProgress);
            } else {
                progressBar.setVisibility(View.GONE);
            }
        }
    }

    @Override
    public boolean onConsoleMessage(ConsoleMessage consoleMessage) {
        Log.d("ApexMeet-Console", "[" + consoleMessage.messageLevel() + "] " +
                consoleMessage.message() + " (" + consoleMessage.sourceId() + ":" + consoleMessage.lineNumber() + ")");
        return true;
    }
}
