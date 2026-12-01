package online.apexmeet.app;

import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Checks public GitHub Releases for newer ApexMeet APK versions and manages
 * optional in-app download and installation without requiring Google Play.
 */
public class GitHubUpdateManager {

    private static final String TAG = "ApexMeet-Updater";
    private static final int TIMEOUT_MS = 8000;

    private final MainActivity activity;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private String pendingApkUrl;
    private String pendingVersion;
    private boolean hasCheckedThisSession = false;

    public GitHubUpdateManager(MainActivity activity) {
        this.activity = activity;
        cleanupOldDownloads();
    }

    /**
     * Checks GitHub Releases once per app session when online.
     */
    public void checkForUpdatesOnLaunch() {
        if (hasCheckedThisSession) {
            return;
        }
        hasCheckedThisSession = true;
        checkForUpdates(false);
    }

    /**
     * Triggers an update check. When manual is true, gives feedback if already up to date or unconfigured.
     */
    public void checkForUpdates(boolean manual) {
        String repo = activity.getString(R.string.github_repo).trim();
        if (repo.isEmpty() || repo.contains("YOUR_USERNAME")) {
            if (manual) {
                Toast.makeText(activity, "Configure github_repo in strings.xml first.", Toast.LENGTH_LONG).show();
            }
            return;
        }

        if (!isNetworkAvailable()) {
            if (manual) {
                Toast.makeText(activity, "No internet connection available.", Toast.LENGTH_SHORT).show();
            }
            return;
        }

        executor.execute(() -> {
            try {
                String apiUrl = "https://api.github.com/repos/" + repo + "/releases/latest";
                HttpURLConnection conn = (HttpURLConnection) new URL(apiUrl).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(TIMEOUT_MS);
                conn.setReadTimeout(TIMEOUT_MS);
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("User-Agent", "ApexMeet-Android/" + BuildConfig.VERSION_NAME);

                int code = conn.getResponseCode();
                if (code != HttpURLConnection.HTTP_OK) {
                    Log.w(TAG, "GitHub release check returned HTTP " + code);
                    if (manual) {
                        mainHandler.post(() -> Toast.makeText(activity,
                                "Unable to check updates (HTTP " + code + "). Ensure repo is public with a published release.",
                                Toast.LENGTH_LONG).show());
                    }
                    conn.disconnect();
                    return;
                }

                StringBuilder sb = new StringBuilder();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream()))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        sb.append(line);
                    }
                }
                conn.disconnect();

                JSONObject release = new JSONObject(sb.toString());
                String tagName = release.optString("tag_name", "").trim();
                String latestVersion = normalizeVersion(tagName);
                String currentVersion = normalizeVersion(BuildConfig.VERSION_NAME);

                if (latestVersion.isEmpty() || compareVersions(latestVersion, currentVersion) <= 0) {
                    if (manual) {
                        mainHandler.post(() -> Toast.makeText(activity,
                                "You are on the latest version (v" + currentVersion + ").",
                                Toast.LENGTH_SHORT).show());
                    }
                    return;
                }

                String releaseNotes = release.optString("body", "").trim();
                String htmlUrl = release.optString("html_url", "https://github.com/" + repo + "/releases/latest");
                String apkUrl = findApkAssetUrl(release.optJSONArray("assets"));

                mainHandler.post(() -> showUpdateDialog(latestVersion, currentVersion, releaseNotes, apkUrl, htmlUrl));
            } catch (Exception e) {
                Log.w(TAG, "Update check failed: " + e.getMessage());
                if (manual) {
                    mainHandler.post(() -> Toast.makeText(activity,
                            "Update check failed: " + e.getMessage(),
                            Toast.LENGTH_SHORT).show());
                }
            }
        });
    }

    private void showUpdateDialog(String latestVersion, String currentVersion, String releaseNotes, String apkUrl, String htmlUrl) {
        if (activity.isFinishing() || activity.isDestroyed() || activity.isInMeeting()) {
            return;
        }

        StringBuilder msg = new StringBuilder();
        msg.append("A new version of ApexMeet is available.\n\n")
                .append("Installed: v").append(currentVersion).append("\n")
                .append("Latest: v").append(latestVersion);

        if (!releaseNotes.isEmpty()) {
            String trimmedNotes = releaseNotes.length() > 400
                    ? releaseNotes.substring(0, 397) + "..."
                    : releaseNotes;
            msg.append("\n\nWhat's New:\n").append(trimmedNotes);
        }

        new AlertDialog.Builder(activity)
                .setTitle("Update Available (v" + latestVersion + ")")
                .setMessage(msg.toString())
                .setPositiveButton("Update Now", (dialog, which) -> {
                    if (apkUrl != null && !apkUrl.isEmpty()) {
                        startUpdateFlow(apkUrl, latestVersion);
                    } else {
                        // Fallback if a GitHub release was created without an attached APK asset
                        Intent browserIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(htmlUrl));
                        activity.startActivity(browserIntent);
                    }
                })
                .setNegativeButton("Later", null)
                .show();
    }

    private void startUpdateFlow(String apkUrl, String version) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.getPackageManager().canRequestPackageInstalls()) {
            this.pendingApkUrl = apkUrl;
            this.pendingVersion = version;

            new AlertDialog.Builder(activity)
                    .setTitle("Allow App Installs")
                    .setMessage("To install updates directly from GitHub, please enable \"Allow from this source\" for ApexMeet on the next screen.")
                    .setPositiveButton("Open Settings", (d, w) -> {
                        Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + activity.getPackageName()));
                        activity.launchInstallPermissionSettings(intent);
                    })
                    .setNegativeButton("Cancel", (d, w) -> {
                        pendingApkUrl = null;
                        pendingVersion = null;
                    })
                    .show();
            return;
        }

        downloadAndInstallApk(apkUrl, version);
    }

    /**
     * Resumes pending update download after user returns from Android unknown-sources settings.
     */
    public void onInstallPermissionResult() {
        if (pendingApkUrl == null) {
            return;
        }
        String url = pendingApkUrl;
        String version = pendingVersion;
        pendingApkUrl = null;
        pendingVersion = null;

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || activity.getPackageManager().canRequestPackageInstalls()) {
            downloadAndInstallApk(url, version);
        } else {
            Toast.makeText(activity, "Install permission denied. Update cancelled.", Toast.LENGTH_LONG).show();
        }
    }

    private void downloadAndInstallApk(String apkUrl, String version) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }

        int pad = Math.round(20 * activity.getResources().getDisplayMetrics().density);
        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(pad, pad, pad, pad);

        TextView statusLabel = new TextView(activity);
        statusLabel.setText("Downloading ApexMeet v" + version + "...");
        statusLabel.setPadding(0, 0, 0, pad / 2);

        ProgressBar progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setIndeterminate(true);
        progressBar.setMax(100);
        progressBar.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        container.addView(statusLabel);
        container.addView(progressBar);

        final boolean[] cancelled = {false};
        AlertDialog progressDialog = new AlertDialog.Builder(activity)
                .setTitle("Updating ApexMeet")
                .setView(container)
                .setCancelable(false)
                .setNegativeButton("Cancel", (d, w) -> cancelled[0] = true)
                .create();
        progressDialog.show();

        executor.execute(() -> {
            HttpURLConnection conn = null;
            try {
                conn = openFollowingRedirects(apkUrl, 5);
                int status = conn.getResponseCode();
                if (status != HttpURLConnection.HTTP_OK) {
                    throw new IllegalStateException("Download failed with HTTP " + status);
                }

                long totalBytes = conn.getContentLengthLong();
                File updatesDir = new File(activity.getCacheDir(), "updates");
                if (!updatesDir.exists()) {
                    updatesDir.mkdirs();
                }
                File apkFile = new File(updatesDir, "ApexMeet-v" + version + ".apk");
                if (apkFile.exists()) {
                    apkFile.delete();
                }

                try (InputStream in = conn.getInputStream();
                     FileOutputStream out = new FileOutputStream(apkFile)) {
                    byte[] buffer = new byte[16 * 1024];
                    long downloaded = 0;
                    int read;
                    int lastPercent = -1;

                    while ((read = in.read(buffer)) != -1) {
                        if (cancelled[0]) {
                            apkFile.delete();
                            return;
                        }
                        out.write(buffer, 0, read);
                        downloaded += read;

                        if (totalBytes > 0) {
                            int percent = (int) ((downloaded * 100L) / totalBytes);
                            if (percent != lastPercent) {
                                lastPercent = percent;
                                final int p = percent;
                                mainHandler.post(() -> {
                                    progressBar.setIndeterminate(false);
                                    progressBar.setProgress(p);
                                    statusLabel.setText("Downloading ApexMeet v" + version + "... " + p + "%");
                                });
                            }
                        }
                    }
                    out.flush();
                }

                mainHandler.post(() -> {
                    if (progressDialog.isShowing()) {
                        progressDialog.dismiss();
                    }
                    installApkFile(apkFile);
                });
            } catch (Exception e) {
                Log.e(TAG, "Failed to download APK", e);
                mainHandler.post(() -> {
                    if (progressDialog.isShowing()) {
                        progressDialog.dismiss();
                    }
                    if (!cancelled[0]) {
                        Toast.makeText(activity, "Update download failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
                    }
                });
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        });
    }

    private void installApkFile(File apkFile) {
        try {
            Uri contentUri = FileProvider.getUriForFile(
                    activity,
                    BuildConfig.APPLICATION_ID + ".fileprovider",
                    apkFile
            );
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(contentUri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (Exception e) {
            Log.e(TAG, "Failed to launch APK installer", e);
            Toast.makeText(activity, "Could not launch installer: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private HttpURLConnection openFollowingRedirects(String urlString, int maxRedirects) throws Exception {
        String currentUrl = urlString;
        for (int i = 0; i < maxRedirects; i++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(currentUrl).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setRequestProperty("User-Agent", "ApexMeet-Android/" + BuildConfig.VERSION_NAME);

            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307
                    || code == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.isEmpty()) {
                    throw new IllegalStateException("Redirect without Location header");
                }
                currentUrl = new URL(new URL(currentUrl), location).toExternalForm();
                continue;
            }
            return conn;
        }
        throw new IllegalStateException("Too many redirects while downloading update");
    }

    private String findApkAssetUrl(JSONArray assets) {
        if (assets == null) {
            return null;
        }
        String fallbackApk = null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null) continue;
            String name = asset.optString("name", "").toLowerCase();
            String url = asset.optString("browser_download_url", "");
            if (name.endsWith(".apk") && !url.isEmpty()) {
                if (!name.contains("debug")) {
                    return url;
                }
                if (fallbackApk == null) {
                    fallbackApk = url;
                }
            }
        }
        return fallbackApk;
    }

    private boolean isNetworkAvailable() {
        ConnectivityManager cm = (ConnectivityManager) activity.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return false;
        Network network = cm.getActiveNetwork();
        if (network == null) return false;
        NetworkCapabilities caps = cm.getNetworkCapabilities(network);
        return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    private void cleanupOldDownloads() {
        executor.execute(() -> {
            File updatesDir = new File(activity.getCacheDir(), "updates");
            if (updatesDir.exists() && updatesDir.isDirectory()) {
                File[] files = updatesDir.listFiles();
                if (files != null) {
                    for (File file : files) {
                        file.delete();
                    }
                }
            }
        });
    }

    static String normalizeVersion(String raw) {
        if (raw == null) return "";
        String cleaned = raw.trim();
        if (cleaned.startsWith("v") || cleaned.startsWith("V")) {
            cleaned = cleaned.substring(1);
        }
        int suffixIdx = cleaned.indexOf('-');
        if (suffixIdx > 0) {
            cleaned = cleaned.substring(0, suffixIdx);
        }
        return cleaned;
    }

    static int compareVersions(String remote, String local) {
        String[] rParts = remote.split("\\.");
        String[] lParts = local.split("\\.");
        int len = Math.max(rParts.length, lParts.length);
        for (int i = 0; i < len; i++) {
            int r = i < rParts.length ? parseIntSafe(rParts[i]) : 0;
            int l = i < lParts.length ? parseIntSafe(lParts[i]) : 0;
            if (r != l) {
                return Integer.compare(r, l);
            }
        }
        return 0;
    }

    private static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s.replaceAll("[^0-9]", ""));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    public void shutdown() {
        executor.shutdownNow();
    }
}
