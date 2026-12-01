package online.apexmeet.app;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Native Android bridge for selecting a destination folder (SAF) and streaming
 * received P2P files directly to disk without blob URL limitations.
 */
public class AndroidFileSaver {

    private static final String TAG = "ApexMeet-FileSaver";
    static final String KEY_DEST_TREE_URI = "dest_tree_uri";
    static final String KEY_DEST_FOLDER_NAME = "dest_folder_name";

    private final MainActivity activity;
    private final SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Map<String, SaveSession> sessions = new ConcurrentHashMap<>();

    private static class SaveSession {
        String fileName;
        String folderDisplayName;
        Uri docUri;
        Uri mediaStoreUri;
        File legacyFile;
        BufferedOutputStream out;
    }

    public AndroidFileSaver(MainActivity activity, SharedPreferences prefs) {
        this.activity = activity;
        this.prefs = prefs;
    }

    @JavascriptInterface
    public boolean isAndroidApp() {
        return true;
    }

    @JavascriptInterface
    public void setTransferInProgress(final boolean active) {
        mainHandler.post(() -> activity.setTransferActive(active));
    }

    @JavascriptInterface
    public String getDestinationFolderName() {
        String savedUri = prefs.getString(KEY_DEST_TREE_URI, null);
        if (savedUri == null || savedUri.isEmpty()) {
            return "Downloads";
        }
        return prefs.getString(KEY_DEST_FOLDER_NAME, "Selected Folder");
    }

    @JavascriptInterface
    public void pickDestinationFolder() {
        mainHandler.post(() -> activity.launchFolderPicker());
    }

    @JavascriptInterface
    public void clearDestinationFolder() {
        prefs.edit()
                .remove(KEY_DEST_TREE_URI)
                .remove(KEY_DEST_FOLDER_NAME)
                .apply();
        notifyWebFolderChanged("Downloads");
    }

    public void onFolderPicked(Uri treeUri) {
        if (treeUri == null) return;
        try {
            int takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
            activity.getContentResolver().takePersistableUriPermission(treeUri, takeFlags);

            String displayName = extractFolderDisplayName(activity, treeUri);
            prefs.edit()
                    .putString(KEY_DEST_TREE_URI, treeUri.toString())
                    .putString(KEY_DEST_FOLDER_NAME, displayName)
                    .apply();

            Toast.makeText(activity, "Receiving folder set to: " + displayName, Toast.LENGTH_SHORT).show();
            notifyWebFolderChanged(displayName);
        } catch (Exception e) {
            Log.e(TAG, "Failed to persist folder URI permission", e);
            Toast.makeText(activity, "Unable to access selected folder.", Toast.LENGTH_SHORT).show();
        }
    }

    private void notifyWebFolderChanged(String folderName) {
        mainHandler.post(() -> {
            String js = "window.onAndroidDestFolderChanged && window.onAndroidDestFolderChanged(" + JSONObject.quote(folderName) + ");";
            activity.evaluateJs(js);
        });
    }

    @JavascriptInterface
    public String startFileSave(String fileName, String relPath, String mimeType) {
        String safeName = sanitizeName(fileName != null && !fileName.isEmpty() ? fileName : "apexmeet_file");
        String safeMime = (mimeType != null && !mimeType.isEmpty()) ? mimeType : "application/octet-stream";

        SaveSession session = new SaveSession();
        session.fileName = safeName;

        try {
            String treeUriStr = prefs.getString(KEY_DEST_TREE_URI, null);
            if (treeUriStr != null && !treeUriStr.isEmpty()) {
                Uri treeUri = Uri.parse(treeUriStr);
                if (openSafSession(treeUri, relPath, safeName, safeMime, session)) {
                    String id = UUID.randomUUID().toString();
                    sessions.put(id, session);
                    return id;
                }
            }

            // Default fallback: Android Downloads folder
            session.folderDisplayName = "Downloads";
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentResolver resolver = activity.getContentResolver();
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, safeName);
                values.put(MediaStore.Downloads.MIME_TYPE, safeMime);
                values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ApexMeet");
                values.put(MediaStore.Downloads.IS_PENDING, 1);

                Uri itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (itemUri != null) {
                    OutputStream os = resolver.openOutputStream(itemUri);
                    if (os != null) {
                        session.mediaStoreUri = itemUri;
                        session.out = new BufferedOutputStream(os, 262144);
                        String id = UUID.randomUUID().toString();
                        sessions.put(id, session);
                        return id;
                    }
                }
            } else {
                File downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                File apexDir = new File(downloadsDir, "ApexMeet");
                if (!apexDir.exists()) apexDir.mkdirs();
                File target = uniqueFile(apexDir, safeName);
                session.legacyFile = target;
                session.out = new BufferedOutputStream(new FileOutputStream(target), 262144);
                String id = UUID.randomUUID().toString();
                sessions.put(id, session);
                return id;
            }
        } catch (Exception e) {
            Log.e(TAG, "startFileSave failed for " + safeName, e);
        }
        return "";
    }

    @JavascriptInterface
    public boolean appendFileChunk(String sessionId, String base64Chunk) {
        if (sessionId == null || base64Chunk == null) return false;
        SaveSession session = sessions.get(sessionId);
        if (session == null || session.out == null) return false;
        try {
            byte[] bytes = Base64.decode(base64Chunk, Base64.DEFAULT);
            session.out.write(bytes);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "appendFileChunk failed", e);
            return false;
        }
    }

    @JavascriptInterface
    public boolean finishFileSave(String sessionId) {
        if (sessionId == null) return false;
        SaveSession session = sessions.remove(sessionId);
        if (session == null) return false;
        try {
            if (session.out != null) {
                session.out.flush();
                session.out.close();
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && session.mediaStoreUri != null) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.Downloads.IS_PENDING, 0);
                activity.getContentResolver().update(session.mediaStoreUri, done, null, null);
            }
            final String label = session.folderDisplayName != null ? session.folderDisplayName : "Downloads";
            final String name = session.fileName;
            mainHandler.post(() -> Toast.makeText(activity, "Saved to " + label + ": " + name, Toast.LENGTH_SHORT).show());
            return true;
        } catch (Exception e) {
            Log.e(TAG, "finishFileSave failed", e);
            return false;
        }
    }

    @JavascriptInterface
    public void cancelFileSave(String sessionId) {
        if (sessionId == null) return;
        SaveSession session = sessions.remove(sessionId);
        if (session == null) return;
        try {
            if (session.out != null) session.out.close();
        } catch (Exception ignored) {}
        try {
            if (session.docUri != null) {
                DocumentsContract.deleteDocument(activity.getContentResolver(), session.docUri);
            }
            if (session.mediaStoreUri != null) {
                activity.getContentResolver().delete(session.mediaStoreUri, null, null);
            }
            if (session.legacyFile != null && session.legacyFile.exists()) {
                session.legacyFile.delete();
            }
        } catch (Exception ignored) {}
    }

    private boolean openSafSession(Uri treeUri, String relPath, String fileName, String mimeType, SaveSession session) {
        try {
            ContentResolver resolver = activity.getContentResolver();
            String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
            Uri currentDirUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId);

            // Preserve nested folder hierarchy if relPath has subfolders
            if (relPath != null && relPath.contains("/")) {
                String[] parts = relPath.split("/");
                for (int i = 0; i < parts.length - 1; i++) {
                    String folderName = sanitizeName(parts[i]);
                    if (folderName.isEmpty() || ".".equals(folderName) || "..".equals(folderName)) continue;
                    Uri subDir = findOrCreateChildDirectory(resolver, treeUri, currentDirUri, folderName);
                    if (subDir != null) {
                        currentDirUri = subDir;
                    }
                }
            }

            Uri createdUri = DocumentsContract.createDocument(resolver, currentDirUri, mimeType, fileName);
            if (createdUri == null) return false;

            OutputStream os = resolver.openOutputStream(createdUri);
            if (os == null) return false;

            session.docUri = createdUri;
            session.folderDisplayName = prefs.getString(KEY_DEST_FOLDER_NAME, "Selected Folder");
            session.out = new BufferedOutputStream(os, 262144);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "SAF write failed (permission may have expired); falling back to Downloads", e);
            return false;
        }
    }

    private Uri findOrCreateChildDirectory(ContentResolver resolver, Uri treeUri, Uri parentDirUri, String folderName) {
        String parentDocId = DocumentsContract.getDocumentId(parentDirUri);
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId);
        try (Cursor c = resolver.query(childrenUri,
                new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE},
                null, null, null)) {
            if (c != null) {
                while (c.moveToNext()) {
                    String id = c.getString(0);
                    String name = c.getString(1);
                    String mime = c.getString(2);
                    if (folderName.equals(name) && DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                        return DocumentsContract.buildDocumentUriUsingTree(treeUri, id);
                    }
                }
            }
        } catch (Exception ignored) {}

        try {
            return DocumentsContract.createDocument(resolver, parentDirUri, DocumentsContract.Document.MIME_TYPE_DIR, folderName);
        } catch (Exception e) {
            return null;
        }
    }

    private static String extractFolderDisplayName(Context context, Uri treeUri) {
        try {
            String docId = DocumentsContract.getTreeDocumentId(treeUri);
            Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
            try (Cursor c = context.getContentResolver().query(
                    docUri, new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    String name = c.getString(0);
                    if (name != null && !name.isEmpty()) return name;
                }
            }
            if (docId != null && docId.contains(":")) {
                String pathPart = docId.substring(docId.indexOf(':') + 1);
                if (!pathPart.isEmpty()) {
                    int lastSlash = pathPart.lastIndexOf('/');
                    return lastSlash >= 0 ? pathPart.substring(lastSlash + 1) : pathPart;
                }
            }
        } catch (Exception ignored) {}
        return "Selected Folder";
    }

    private static String sanitizeName(String name) {
        return name.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
    }

    private static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        int i = 1;
        while (f.exists()) {
            f = new File(dir, base + " (" + i + ")" + ext);
            i++;
        }
        return f;
    }
}
