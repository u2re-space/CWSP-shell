/*
 * Filename: CwsStorageHost.java
 * FullPath: apps/CWSP-shell/src/java/space/u2re/cwsp/CwsStorageHost.java
 * FIND:file-markdown
 * Change date: 17.40.00_09.09.2026
 * Reason: Open-document / Open-with: PFD stream + resolve the Capacitor PluginCall.
 */
package space.u2re.cwsp;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.util.Log;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;

import android.util.Base64;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.util.ArrayList;
import java.util.List;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Native storage for Explorer: {@code /sdcard/} via {@code MANAGE_EXTERNAL_STORAGE}
 * and {@code /saf/} via a persisted {@link DocumentsContract} tree.
 */
public final class CwsStorageHost {
    private static final String TAG = "CwsStorageHost";
    static final int REQ_SAF = 0x5341;
    static final int REQ_CREATE = 0x5343;
    static final int REQ_OPEN = 0x534F;
    private static final String PREFS = "cwsp_storage";
    private static final String KEY_SAF = "saf_tree_uri";
    private static final String KEY_SAF_MOUNTS = "saf_mounts_json";
    private static final long MAX_WRITE_BYTES = 16L * 1024 * 1024;

    /** One persisted SAF tree. `id` is stable and used by `/saf-mounts/<id>/`. */
    private static final class SafMount {
        final String id;
        final String uri;
        final String label;

        SafMount(String id, String uri, String label) {
            this.id = id;
            this.uri = uri;
            this.label = label;
        }
    }

    private static CwsStorageHost instance;

    static boolean dispatchActivityResult(int requestCode, int resultCode, Intent data) {
        if (instance == null) return false;
        if (requestCode == REQ_SAF) {
            instance.onActivityResult(requestCode, resultCode, data);
            return true;
        }
        /* WHY: Capacitor 8 may still deliver CREATE via Activity.onActivityResult. */
        if (requestCode == REQ_CREATE) {
            instance.onCreateDocumentResult(requestCode, resultCode, data);
            return true;
        }
        if (requestCode == REQ_OPEN) {
            instance.onOpenDocumentResult(requestCode, resultCode, data);
            return true;
        }
        return false;
    }

    private final Plugin plugin;
    private PluginCall pendingPick;
    private PluginCall pendingCreate;
    private PluginCall pendingOpen;
    private JSObject pendingCreatePayload;

    CwsStorageHost(Plugin plugin) {
        this.plugin = plugin;
        instance = this;
    }

    void pickSaf(PluginCall call) {
        Activity activity = plugin.getActivity();
        if (activity == null) {
            call.resolve(fail("storage:pick-saf", "no activity"));
            return;
        }
        pendingPick = call;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        try {
            /* WHY: Capacitor 8 Activity Result API — raw startActivityForResult may not
             * deliver OPEN_DOCUMENT_TREE back to handleOnActivityResult (same as Save/Open). */
            if (plugin instanceof CwsLauncherBridgePlugin) {
                ((CwsLauncherBridgePlugin) plugin).startStoragePickSaf(call, intent);
            } else {
                activity.startActivityForResult(intent, REQ_SAF);
            }
        } catch (Exception e) {
            Log.w(TAG, "OPEN_DOCUMENT_TREE failed", e);
            pendingPick = null;
            call.resolve(fail("storage:pick-saf", "picker failed"));
        }
    }

    void onActivityResult(int requestCode, int resultCode, Intent data) {
        finishPickSaf(pendingPick, resultCode, data);
    }

    /** Finish ACTION_OPEN_DOCUMENT_TREE; resolve the Activity Result PluginCall directly. */
    void finishPickSaf(PluginCall call, int resultCode, Intent data) {
        if (call == null) call = pendingPick;
        pendingPick = null;
        if (call == null) return;
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            call.resolve(fail("storage:pick-saf", "cancelled"));
            return;
        }
        Uri tree = data.getData();
        Context ctx = plugin.getContext();
        String uri = tree.toString();
        SafMount mount = makeSafMount(uri);
        if (ctx != null) {
            int flags = data.getFlags()
                    & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            if (flags == 0) {
                flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
            }
            try {
                ctx.getContentResolver().takePersistableUriPermission(tree, flags);
            } catch (Exception e) {
                Log.w(TAG, "takePersistableUriPermission failed", e);
            }
            List<SafMount> mounts = readSafMounts();
            mounts.removeIf(m -> uri.equals(m.uri));
            mounts.add(0, mount);
            persistSafMounts(mounts);
        }
        JSObject r = base(true, "storage:pick-saf");
        JSObject echo = new JSObject();
        echo.put("uri", uri);
        echo.put("treeUri", uri);
        echo.put("incomingDir", uri);
        echo.put("id", mount.id);
        echo.put("label", mount.label);
        echo.put("path", "/saf-mounts/" + mount.id + "/");
        r.put("echo", echo);
        call.resolve(r);
    }

    /** Provider display names may be full remote paths (SFTP-documents etc.). */
    private static String safLeafName(String raw) {
        if (raw == null) return "";
        String s = raw.trim().replace('\\', '/');
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.isEmpty()) return "";
        int slash = s.lastIndexOf('/');
        if (slash >= 0) s = s.substring(slash + 1);
        return s.trim();
    }

    private static String safSlug(String raw) {
        String s = raw != null ? raw.toLowerCase(java.util.Locale.US) : "";
        s = s.replaceAll("[^a-z0-9]+", "-");
        while (s.startsWith("-")) s = s.substring(1);
        while (s.endsWith("-")) s = s.substring(0, s.length() - 1);
        if (s.isEmpty()) s = "mount";
        if (s.length() > 24) s = s.substring(0, 24);
        while (s.endsWith("-")) s = s.substring(0, s.length() - 1);
        return s.isEmpty() ? "mount" : s;
    }

    private static String legacySafId(String uri) {
        String raw = uri != null ? uri.trim() : "";
        return "saf-" + Integer.toHexString(raw.hashCode() & 0x7fffffff);
    }

    private static boolean safNameMatches(String wanted, String display) {
        String w = wanted != null ? wanted.trim() : "";
        String d = display != null ? display.trim() : "";
        if (w.isEmpty() || d.isEmpty()) return false;
        if (w.equals(d)) return true;
        String wl = safLeafName(w);
        String dl = safLeafName(d);
        return !wl.isEmpty() && wl.equals(dl);
    }

    private static boolean safMimeIsDirectory(String mime) {
        if (mime == null) return false;
        String m = mime.trim().toLowerCase(java.util.Locale.US);
        return DocumentsContract.Document.MIME_TYPE_DIR.equalsIgnoreCase(m)
                || "resource/folder".equals(m)
                || "inode/directory".equals(m)
                || m.endsWith("/directory");
    }

    /** Read by column name — some providers (SFTP-documents) ignore projection order. */
    private static String cursorText(Cursor cursor, String column) {
        if (cursor == null || column == null) return "";
        int idx = cursor.getColumnIndex(column);
        if (idx < 0) return "";
        try {
            if (cursor.isNull(idx)) return "";
            String value = cursor.getString(idx);
            return value != null ? value : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private static long cursorLong(Cursor cursor, String column, long fallback) {
        if (cursor == null || column == null) return fallback;
        int idx = cursor.getColumnIndex(column);
        if (idx < 0) return fallback;
        try {
            if (cursor.isNull(idx)) return fallback;
            return cursor.getLong(idx);
        } catch (Exception ignored) {
            try {
                String raw = cursor.getString(idx);
                if (raw != null && !raw.trim().isEmpty()) return Long.parseLong(raw.trim());
            } catch (Exception ignored2) {
                /* optional column */
            }
            return fallback;
        }
    }

    private SafMount makeSafMount(String uri) {
        String raw = uri != null ? uri.trim() : "";
        String leaf = "";
        String label = "";
        try {
            Uri tree = Uri.parse(raw);
            String docId = DocumentsContract.getTreeDocumentId(tree);
            if (docId != null && !docId.isEmpty()) {
                if (docId.startsWith("primary:") || docId.startsWith("home:")) {
                    String rel = docId.substring(docId.indexOf(':') + 1);
                    while (rel.startsWith("/")) rel = rel.substring(1);
                    while (rel.endsWith("/")) rel = rel.substring(0, rel.length() - 1);
                    leaf = safLeafName(rel);
                    label = !leaf.isEmpty()
                            ? leaf
                            : ("primary".equalsIgnoreCase(docId.substring(0, docId.indexOf(':')))
                                    || "home".equalsIgnoreCase(docId.substring(0, docId.indexOf(':')))
                                    ? "Internal storage" : "SAF folder");
                } else {
                    int slash = docId.indexOf('/');
                    boolean remoteLike = docId.contains("@") && docId.contains(":");
                    String hostPart = slash > 0 ? docId.substring(0, slash) : (remoteLike && slash < 0 ? docId : "");
                    String tail = slash >= 0 ? docId.substring(slash + 1) : (remoteLike && slash < 0 ? "" : docId);
                    while (tail.startsWith("/")) tail = tail.substring(1);
                    while (tail.endsWith("/")) tail = tail.substring(0, tail.length() - 1);
                    leaf = safLeafName(tail);
                    if (leaf.isEmpty() && remoteLike && slash < 0) leaf = safLeafName(docId);
                    boolean remote = !hostPart.isEmpty()
                            && (hostPart.contains("@") || hostPart.contains(":"));
                    if (remote) {
                        String remotePath = tail.isEmpty() ? "" : "/" + tail;
                        if (leaf.isEmpty()) {
                            label = hostPart;
                        } else if (remotePath.isEmpty()) {
                            label = hostPart + " · " + leaf;
                        } else {
                            label = hostPart + " · " + remotePath;
                        }
                        if (label.length() > 72) label = label.substring(0, 69) + "...";
                    } else {
                        int colon = docId.indexOf(':');
                        String volume = colon >= 0 ? docId.substring(0, colon) : "";
                        String rel = colon >= 0 ? docId.substring(colon + 1) : docId;
                        while (rel.startsWith("/")) rel = rel.substring(1);
                        while (rel.endsWith("/")) rel = rel.substring(0, rel.length() - 1);
                        leaf = safLeafName(rel);
                        if (!leaf.isEmpty()) {
                            label = leaf;
                        } else if ("primary".equalsIgnoreCase(volume) || "home".equalsIgnoreCase(volume)) {
                            label = "Internal storage";
                        } else {
                            label = !volume.isEmpty() ? volume : "SAF folder";
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            /* label fallback below */
        }
        if (label == null || label.isEmpty()) label = "SAF folder";
        String slug = safSlug(!leaf.isEmpty() ? leaf : label);
        String hash = Integer.toHexString(raw.hashCode() & 0x7fffffff);
        if (hash.length() > 4) hash = hash.substring(0, 4);
        String id = "saf-" + slug + "-" + hash;
        return new SafMount(id, raw, label);
    }

    private List<SafMount> readSafMounts() {
        List<SafMount> out = new ArrayList<>();
        Context ctx = plugin.getContext();
        if (ctx == null) return out;
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String raw = prefs.getString(KEY_SAF_MOUNTS, "");
        boolean changed = false;
        if (raw != null && !raw.trim().isEmpty()) {
            try {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject row = arr.optJSONObject(i);
                    if (row == null) continue;
                    String uri = row.optString("uri", "").trim();
                    if (uri.isEmpty()) continue;
                    String id = row.optString("id", "").trim();
                    String label = row.optString("label", "").trim();
                    int version = row.optInt("v", 0);
                    if (version < 2) {
                        SafMount fresh = makeSafMount(uri);
                        id = fresh.id;
                        label = fresh.label;
                        changed = true;
                    } else {
                        if (id.isEmpty()) {
                            id = makeSafMount(uri).id;
                            changed = true;
                        }
                        if (label.isEmpty()) {
                            label = makeSafMount(uri).label;
                            changed = true;
                        }
                    }
                    out.add(new SafMount(id, uri, label));
                }
            } catch (Exception e) {
                Log.w(TAG, "readSafMounts failed", e);
            }
        }
        if (out.isEmpty()) {
            String legacy = prefs.getString(KEY_SAF, "");
            if (legacy != null && !legacy.trim().isEmpty()) {
                out.add(makeSafMount(legacy.trim()));
                persistSafMounts(out);
            }
        } else if (changed) {
            persistSafMounts(out);
        }
        return out;
    }

    private void persistSafMounts(List<SafMount> mounts) {
        Context ctx = plugin.getContext();
        if (ctx == null) return;
        JSONArray arr = new JSONArray();
        if (mounts != null) {
            for (SafMount m : mounts) {
                if (m == null || m.uri == null || m.uri.isEmpty()) continue;
                try {
                    JSONObject row = new JSONObject();
                    row.put("id", m.id);
                    row.put("uri", m.uri);
                    row.put("label", m.label);
                    row.put("v", 2);
                    arr.put(row);
                } catch (Exception ignored) {
                    /* skip malformed */
                }
            }
        }
        SharedPreferences.Editor ed = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
        ed.putString(KEY_SAF_MOUNTS, arr.toString());
        if (mounts != null && !mounts.isEmpty()) {
            ed.putString(KEY_SAF, mounts.get(0).uri);
        } else {
            ed.remove(KEY_SAF);
        }
        ed.apply();
    }

    /** Resolve the SAF tree for a payload (mountId/tree or legacy primary). */
    private String resolveSafTree(JSObject payload) {
        String mountId = payload != null ? payload.getString("mountId", "") : "";
        if (mountId == null) mountId = "";
        mountId = mountId.trim();
        if (mountId.isEmpty() && payload != null) {
            mountId = String.valueOf(payload.optString("treeId", "")).trim();
        }
        String treeUri = payload != null ? payload.getString("tree", "") : "";
        if (treeUri == null) treeUri = "";
        treeUri = treeUri.trim();
        if (treeUri.isEmpty() && payload != null) {
            treeUri = String.valueOf(payload.optString("treeUri", "")).trim();
        }
        List<SafMount> mounts = readSafMounts();
        if (!mountId.isEmpty()) {
            for (SafMount m : mounts) {
                if (mountId.equals(m.id)) return m.uri;
            }
            for (SafMount m : mounts) {
                if (mountId.equals(legacySafId(m.uri))) return m.uri;
            }
            return "";
        }
        if (!treeUri.isEmpty()) {
            for (SafMount m : mounts) {
                if (treeUri.equals(m.uri)) return m.uri;
            }
            return "";
        }
        return readSafUri();
    }

    /** List persisted SAF mounts for Explorer settings/mounts root. */
    JSObject safMounts() {
        JSObject r = base(true, "storage:saf-mounts");
        JSObject echo = new JSObject();
        JSArray arr = new JSArray();
        List<SafMount> mounts = readSafMounts();
        for (int i = 0; i < mounts.size(); i++) {
            SafMount m = mounts.get(i);
            JSObject row = new JSObject();
            row.put("id", m.id);
            row.put("label", m.label);
            row.put("uri", m.uri);
            row.put("path", "/saf-mounts/" + m.id + "/");
            row.put("primary", i == 0);
            arr.put(row);
        }
        echo.put("mounts", arr);
        r.put("echo", echo);
        return r;
    }

    /** Forget one persisted SAF mount and release its persistable URI grant. */
    JSObject removeSafMount(JSObject payload) {
        String id = payload != null ? payload.getString("id", "") : "";
        if (id == null) id = "";
        id = id.trim();
        String uri = payload != null ? payload.getString("uri", "") : "";
        if (uri == null) uri = "";
        uri = uri.trim();
        List<SafMount> mounts = readSafMounts();
        SafMount removed = null;
        for (int i = mounts.size() - 1; i >= 0; i--) {
            SafMount m = mounts.get(i);
            if ((!id.isEmpty() && id.equals(m.id)) || (!uri.isEmpty() && uri.equals(m.uri))) {
                removed = m;
                mounts.remove(i);
            }
        }
        if (removed == null) return fail("storage:remove-saf-mount", "not found");
        persistSafMounts(mounts);
        Context ctx = plugin.getContext();
        if (ctx != null) {
            try {
                ctx.getContentResolver().releasePersistableUriPermission(
                        Uri.parse(removed.uri),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) {
                /* permission may not be persistable or already released */
            }
        }
        JSObject r = base(true, "storage:remove-saf-mount");
        JSObject echo = new JSObject();
        echo.put("removed", true);
        echo.put("id", removed.id);
        r.put("echo", echo);
        return r;
    }

    /**
     * Android stand-in for {@code showSaveFilePicker}: ACTION_CREATE_DOCUMENT, then write UTF-8.
     * WHY: Capacitor WebView has no File System Access picker; the path bar write is preferred.
     */
    void createDocument(PluginCall call, JSObject payload) {
        Activity activity = plugin.getActivity();
        if (activity == null) {
            call.resolve(fail("storage:create-document", "no activity"));
            return;
        }
        pendingCreate = call;
        pendingCreatePayload = payload != null ? payload : new JSObject();
        String name = pendingCreatePayload.getString("name", "document.md");
        if (name == null || name.trim().isEmpty()) name = "document.md";
        String mime = pendingCreatePayload.getString("mimeType", "text/markdown");
        if (mime == null || mime.trim().isEmpty()) mime = "text/markdown";
        mime = sanitizeCreateDocumentMime(name, mime);
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(mime);
        intent.putExtra(Intent.EXTRA_TITLE, name);
        intent.addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            /* WHY: Capacitor 8 Activity Result API — raw startActivityForResult
             * never reaches handleOnActivityResult, so Save hung after the sheet. */
            if (plugin instanceof CwsLauncherBridgePlugin) {
                ((CwsLauncherBridgePlugin) plugin).startStorageCreateDocument(call, intent);
            } else {
                activity.startActivityForResult(intent, REQ_CREATE);
            }
        } catch (Exception e) {
            Log.w(TAG, "CREATE_DOCUMENT failed", e);
            pendingCreate = null;
            pendingCreatePayload = null;
            call.resolve(fail("storage:create-document", "picker failed"));
        }
    }

    void onCreateDocumentResult(int requestCode, int resultCode, Intent data) {
        PluginCall call = pendingCreate;
        JSObject payload = pendingCreatePayload;
        pendingCreate = null;
        pendingCreatePayload = null;
        if (call == null) return;
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            call.resolve(fail("storage:create-document", "cancelled"));
            return;
        }
        Uri uri = data.getData();
        Context ctx = plugin.getContext();
        if (ctx == null) {
            call.resolve(fail("storage:create-document", "no context"));
            return;
        }
        int flags = data.getFlags()
                & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        if (flags == 0) {
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        }
        try {
            ctx.getContentResolver().takePersistableUriPermission(uri, flags);
        } catch (Exception e) {
            Log.w(TAG, "takePersistableUriPermission create failed", e);
        }
        byte[] bytes = decodeWritePayload(payload);
        JSObject written = writeBytesToUri(uri, bytes, "storage:create-document");
        try {
            JSObject echo = written.getJSObject("echo");
            if (echo == null) {
                echo = new JSObject();
                written.put("echo", echo);
            }
            echo.put("uri", uri.toString());
        } catch (Exception ignored) {
            /* uri still on a successful write echo */
        }
        call.resolve(written);
    }

    /**
     * ACTION_OPEN_DOCUMENT — persist read/write and return uri + {@code /sdcard/…} when mappable.
     * WHY: {@code <input type=file>} gives bytes with no path; Save cannot write back.
     */
    void openDocument(PluginCall call, JSObject payload) {
        Activity activity = plugin.getActivity();
        if (activity == null) {
            call.resolve(fail("storage:open-document", "no activity"));
            return;
        }
        pendingOpen = call;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[] {
                "text/*", "text/markdown", "text/plain", "application/json", "*/*"
        });
        intent.addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            if (plugin instanceof CwsLauncherBridgePlugin) {
                ((CwsLauncherBridgePlugin) plugin).startStorageOpenDocument(call, intent);
            } else {
                activity.startActivityForResult(intent, REQ_OPEN);
            }
        } catch (Exception e) {
            Log.w(TAG, "OPEN_DOCUMENT failed", e);
            pendingOpen = null;
            call.resolve(fail("storage:open-document", "picker failed"));
        }
    }

    void onOpenDocumentResult(int requestCode, int resultCode, Intent data) {
        finishOpenDocument(pendingOpen, resultCode, data);
    }

    /**
     * Finish ACTION_OPEN_DOCUMENT. INVARIANT: resolve the Capacitor {@link PluginCall}
     * from the Activity callback — not a stale {@code pendingOpen}.
     */
    void finishOpenDocument(PluginCall call, int resultCode, Intent data) {
        if (call == null) call = pendingOpen;
        pendingOpen = null;
        if (call == null) return;
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            call.resolve(fail("storage:open-document", "cancelled"));
            return;
        }
        final Uri uri = data.getData();
        final Context ctx = plugin.getContext();
        if (ctx == null || uri == null) {
            call.resolve(fail("storage:open-document", "no context"));
            return;
        }
        int flags = data.getFlags()
                & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        if (flags == 0) {
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        }
        try {
            ctx.getContentResolver().takePersistableUriPermission(uri, flags);
        } catch (Exception e) {
            Log.w(TAG, "takePersistableUriPermission open failed", e);
        }
        final PluginCall resolveCall = call;
        new Thread(() -> resolveCall.resolve(readOpenDocumentEcho(ctx, uri)), "cwsp-open-doc").start();
    }

    private JSObject readOpenDocumentEcho(Context ctx, Uri uri) {
        JSObject r = base(true, "storage:open-document");
        JSObject echo = new JSObject();
        echo.put("uri", uri.toString());
        String virtual = uriToSdcardVirtualFile(uri);
        if (!virtual.isEmpty()) echo.put("virtualPath", virtual);
        String name = queryDisplayName(ctx, uri);
        if (name == null || name.isEmpty()) {
            String os = unwrapEmbeddedFileOsPath(uri);
            if (!os.isEmpty()) name = lastPathSegment(os);
        }
        if (name == null || name.isEmpty()) name = uri.getLastPathSegment();
        if (name == null || name.isEmpty() || name.toLowerCase().startsWith("file:")) {
            name = !virtual.isEmpty() ? lastPathSegment(virtual) : "document.md";
        }
        echo.put("name", name);
        try (InputStream in = openReadableStream(ctx, uri)) {
            if (in == null) {
                echo.put("error", "unreadable");
                r.put("ok", false);
            } else {
                fillReadEcho(echo, in, name, guessMime(name), -1);
            }
        } catch (Exception e) {
            Log.w(TAG, "open-document read failed", e);
            echo.put("error", String.valueOf(e.getMessage()));
            r.put("ok", false);
        }
        r.put("echo", echo);
        return r;
    }

    /**
     * Material Files FileProvider: last segment is {@code file:///storage/emulated/0/…}
     * (sometimes double-encoded). Open-with grants often do not survive; the OS path does.
     */
    static String unwrapEmbeddedFileOsPath(Uri uri) {
        if (uri == null) return "";
        String fromSeg = unwrapEmbeddedFileOsPath(uri.getLastPathSegment());
        if (!fromSeg.isEmpty()) return fromSeg;
        String fromPath = unwrapEmbeddedFileOsPath(uri.getPath());
        if (!fromPath.isEmpty()) return fromPath;
        return unwrapEmbeddedFileOsPath(uri.toString());
    }

    static String unwrapEmbeddedFileOsPath(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String cur = raw.trim();
        for (int i = 0; i < 4; i++) {
            String next = Uri.decode(cur);
            if (next == null || next.equals(cur)) break;
            cur = next;
        }
        if (cur.startsWith("/file:")) cur = cur.substring(1);
        String lower = cur.toLowerCase();
        int fileAt = lower.indexOf("file:");
        if (fileAt >= 0) {
            try {
                Uri parsed = Uri.parse(cur.substring(fileAt));
                String path = parsed != null ? parsed.getPath() : null;
                if (path != null && !path.isEmpty()) return path;
            } catch (Exception ignored) {
                /* keep scanning */
            }
        }
        if (cur.startsWith("/storage/") || cur.startsWith("/mnt/sdcard") || cur.startsWith("/sdcard")) {
            return cur;
        }
        return "";
    }

    /**
     * Material Files FileProvider last-segment is often double-encoded
     * {@code file:///storage/…}. Prefer PFD on the granted URI (openInputStream
     * can succeed with 0 bytes). Then decoded variants, then the OS path.
     */
    static InputStream openReadableStream(Context ctx, Uri uri) {
        if (ctx == null || uri == null) return null;
        InputStream granted = openDescriptorStream(ctx, uri);
        if (granted != null) return granted;
        InputStream first = openResolverIfNonEmpty(ctx, uri);
        if (first != null) return first;
        for (Uri candidate : contentUriVariants(uri)) {
            if (candidate == uri || (candidate != null && candidate.equals(uri))) continue;
            InputStream viaFd = openDescriptorStream(ctx, candidate);
            if (viaFd != null) return viaFd;
            InputStream in = openResolverIfNonEmpty(ctx, candidate);
            if (in != null) return in;
        }
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            InputStream fileIn = openOsFile(uri.getPath());
            if (fileIn != null) return fileIn;
        }
        InputStream osFile = openOsFile(unwrapEmbeddedFileOsPath(uri));
        if (osFile != null) return osFile;
        /* WHY: real zero-byte content:// files have no first byte — earlier probes skipped them as wrappers. */
        return openResolverAllowEmpty(ctx, uri);
    }

    /** Last-resort stream for an existing empty document (openInputStream returns EOF, not an error). */
    private static InputStream openResolverAllowEmpty(Context ctx, Uri uri) {
        if (ctx == null || uri == null) return null;
        try {
            return ctx.getContentResolver().openInputStream(uri);
        } catch (Exception e) {
            return null;
        }
    }

    /** WHY: FileProvider {@code openInputStream} is often a 0-byte wrapper; PFD has the real length. */
    private static InputStream openDescriptorStream(Context ctx, Uri uri) {
        if (ctx == null || uri == null) return null;
        ContentResolver cr = ctx.getContentResolver();
        try {
            AssetFileDescriptor afd = cr.openAssetFileDescriptor(uri, "r");
            if (afd != null) {
                if (afd.getLength() == 0L) {
                    try {
                        afd.close();
                    } catch (Exception ignored) {
                        /* empty */
                    }
                    return null;
                }
                try {
                    return afd.createInputStream();
                } catch (Exception e) {
                    try {
                        afd.close();
                    } catch (Exception ignored) {
                        /* ignore */
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "openAssetFileDescriptor failed, try PFD", e);
        }
        try {
            ParcelFileDescriptor pfd = cr.openFileDescriptor(uri, "r");
            if (pfd != null) {
                if (pfd.getStatSize() == 0L) {
                    try {
                        pfd.close();
                    } catch (Exception ignored) {
                        /* empty */
                    }
                    return null;
                }
                return new ParcelFileDescriptor.AutoCloseInputStream(pfd);
            }
        } catch (Exception e) {
            Log.w(TAG, "openFileDescriptor failed", e);
        }
        return null;
    }

    private static List<Uri> contentUriVariants(Uri uri) {
        List<Uri> out = new ArrayList<Uri>(4);
        if (uri == null) return out;
        out.add(uri);
        String raw = uri.toString();
        if (raw == null || raw.isEmpty()) return out;
        String once = Uri.decode(raw);
        if (once != null && !once.equals(raw)) {
            try {
                out.add(Uri.parse(once));
            } catch (Exception ignored) {
                /* skip */
            }
            String twice = Uri.decode(once);
            if (twice != null && !twice.equals(once)) {
                try {
                    out.add(Uri.parse(twice));
                } catch (Exception ignored) {
                    /* skip */
                }
            }
        }
        return out;
    }

    private static InputStream openResolverIfNonEmpty(Context ctx, Uri uri) {
        if (ctx == null || uri == null) return null;
        InputStream in = null;
        try {
            in = ctx.getContentResolver().openInputStream(uri);
            if (in == null) return null;
            PushbackInputStream pin = new PushbackInputStream(in, 1);
            int first = pin.read();
            if (first < 0) {
                try {
                    pin.close();
                } catch (Exception ignored) {
                    /* empty */
                }
                return null;
            }
            pin.unread(first);
            return pin;
        } catch (Exception e) {
            Log.w(TAG, "openInputStream failed, try next", e);
            try {
                if (in != null) in.close();
            } catch (Exception ignored) {
                /* ignore */
            }
            return null;
        }
    }

    private static InputStream openOsFile(String path) {
        if (path == null || path.isEmpty()) return null;
        File src = new File(path);
        if (!src.isFile()) return null;
        try {
            return new FileInputStream(src);
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Path-bar URIs are sometimes double-encoded; try the raw string, then one decode. */
    static InputStream openReadableStreamMaybeDecoded(Context ctx, Uri uri, String raw) {
        InputStream in = openReadableStream(ctx, uri);
        if (in != null) return in;
        if (raw == null || raw.isEmpty()) return null;
        String decoded = Uri.decode(raw);
        if (decoded == null || decoded.equals(raw)) return null;
        try {
            return openReadableStream(ctx, Uri.parse(decoded));
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Map {@code content://…/primary:Download/a.md} or {@code file:///storage/emulated/0/…} → {@code /sdcard/…}. */
    static String uriToSdcardVirtualFile(Uri uri) {
        if (uri == null) return "";
        String mapped = "";
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            mapped = fileOsPathToSdcardFile(uri.getPath());
            return withSdcardDirectorySlash(mapped);
        }
        String embedded = fileOsPathToSdcardFile(unwrapEmbeddedFileOsPath(uri));
        if (!embedded.isEmpty()) return withSdcardDirectorySlash(embedded);
        String docId = "";
        try {
            docId = DocumentsContract.getDocumentId(uri);
        } catch (Exception ignored) {
            /* last segment */
        }
        if (docId == null || docId.isEmpty()) {
            java.util.List<String> segs = uri.getPathSegments();
            if (segs != null) {
                for (int i = segs.size() - 1; i >= 0; i--) {
                    String seg = segs.get(i);
                    if (seg != null && seg.contains(":")) {
                        docId = seg;
                        break;
                    }
                }
            }
        }
        String fromDoc = documentIdToSdcardFile(docId);
        if (!fromDoc.isEmpty()) return withSdcardDirectorySlash(fromDoc);
        mapped = fileOsPathToSdcardFile(uri.getPath());
        return withSdcardDirectorySlash(mapped);
    }

    /**
     * WHY: managers "Open with" a folder as file:///sdcard/Folder (no trailing slash).
     * Explorer/Viewer use the trailing slash to distinguish a directory from a file.
     */
    static String withSdcardDirectorySlash(String mapped) {
        if (mapped == null || mapped.isEmpty() || mapped.endsWith("/")) return mapped != null ? mapped : "";
        if (!mapped.startsWith("/sdcard/")) return mapped;
        try {
            File base = Environment.getExternalStorageDirectory();
            if (base == null) return mapped;
            File target = new File(base, mapped.substring("/sdcard/".length()));
            if (target.isDirectory()) return mapped + "/";
        } catch (Exception ignored) {
            /* fall through: treat as file */
        }
        return mapped;
    }

    private static String documentIdToSdcardFile(String docId) {
        if (docId == null || docId.isEmpty()) return "";
        int colon = docId.indexOf(':');
        if (colon < 0) return "";
        String volume = docId.substring(0, colon);
        String rel = docId.substring(colon + 1).replace('\\', '/');
        while (rel.startsWith("/")) rel = rel.substring(1);
        if (!"primary".equalsIgnoreCase(volume) && !"home".equalsIgnoreCase(volume)) {
            return "";
        }
        if (rel.isEmpty()) return "";
        while (rel.endsWith("/")) rel = rel.substring(0, rel.length() - 1);
        return rel.isEmpty() ? "" : "/sdcard/" + rel;
    }

    private static String fileOsPathToSdcardFile(String path) {
        if (path == null || path.trim().isEmpty()) return "";
        String p = path.trim().replace('\\', '/');
        String[] prefixes = { "/storage/emulated/0", "/mnt/sdcard", "/sdcard" };
        for (String pre : prefixes) {
            if (p.equals(pre) || p.startsWith(pre + "/")) {
                String rest = p.substring(pre.length());
                while (rest.startsWith("/")) rest = rest.substring(1);
                while (rest.endsWith("/")) rest = rest.substring(0, rest.length() - 1);
                return rest.isEmpty() ? "" : "/sdcard/" + rest;
            }
        }
        return "";
    }

    private static String queryDisplayName(Context ctx, Uri uri) {
        if (ctx == null || uri == null) return "";
        Cursor cursor = null;
        try {
            cursor = ctx.getContentResolver().query(
                    uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) {
                    String name = cursor.getString(index);
                    return name != null ? name : "";
                }
            }
        } catch (Exception ignored) {
            /* display name optional */
        } finally {
            if (cursor != null) cursor.close();
        }
        return "";
    }

    JSObject list(JSObject payload) {
        String root = payload != null ? payload.getString("root", "sdcard") : "sdcard";
        String path = payload != null ? payload.getString("path", "/") : "/";
        if ("saf".equals(root)) return listSaf(path, resolveSafTree(payload));
        return listSdcard(path);
    }

    /** Read one file as a data URL. Used by Explorer dbl-tap on `/sdcard/` `/saf/`. */
    JSObject read(JSObject payload) {
        String root = payload != null ? payload.getString("root", "sdcard") : "sdcard";
        String path = payload != null ? payload.getString("path", "/") : "/";
        long offset = payload != null ? payload.optLong("offset", 0L) : 0L;
        long length = payload != null ? payload.optLong("length", 0L) : 0L;
        if ("saf".equals(root)) return readSaf(path, resolveSafTree(payload), offset, length);
        return readSdcard(path, offset, length);
    }

    /** content:// (FileProvider / SAF) so CWSP-document can ACTION_VIEW without copying bytes. */
    JSObject uri(JSObject payload) {
        String root = payload != null ? payload.getString("root", "sdcard") : "sdcard";
        String path = payload != null ? payload.getString("path", "/") : "/";
        if ("saf".equals(root)) return uriSaf(path, resolveSafTree(payload));
        return uriSdcard(path);
    }

    /**
     * WHY: Explorer tap on {@code /sdcard/} must not copy bytes through the WebView.
     * Resolve FileProvider/SAF, then SEND to a sibling SKU or VIEW+chooser.
     */
    /**
     * ACTION_SEND + chooser. Direct Share targets appear in the system sheet.
     */
    JSObject share(JSObject payload) {
        String mimeType = payload != null ? payload.getString("mimeType", "") : "";
        if (mimeType == null || mimeType.isEmpty()) {
            mimeType = payload != null ? payload.getString("type", "") : "";
        }
        if (mimeType == null) mimeType = "";
        String title = payload != null ? payload.getString("title", "Share") : "Share";
        if (title == null || title.trim().isEmpty()) title = "Share";
        String packageName = payload != null ? payload.getString("packageName", "") : "";
        if (packageName == null) packageName = "";
        String root = payload != null ? payload.getString("root", "sdcard") : "sdcard";
        String path = payload != null ? payload.getString("path", "/") : "/";
        if ("sdcard".equals(root)) {
            JSObject asDir = shareSdcardDirectory(path, packageName.trim(), title);
            if (asDir != null) return asDir;
        }
        JSObject resolved = uri(payload);
        boolean ok = false;
        try {
            ok = resolved.getBoolean("ok", false);
        } catch (Exception ignored) {
            /* Capacitor JSObject */
        }
        JSObject echo = null;
        try {
            echo = resolved.getJSObject("echo");
        } catch (Exception ignored) {
            /* optional */
        }
        String uri = echo != null ? echo.getString("uri", "") : "";
        if (!ok || uri == null || uri.isEmpty()) {
            String err = echo != null ? echo.getString("error", "not a file") : "not a file";
            return fail("storage:share", err != null && !err.isEmpty() ? err : "not a file");
        }
        String name = echo.getString("name", "file");
        String mime = mimeType.trim().isEmpty() ? echo.getString("mime", "") : mimeType.trim();
        if (mime == null || mime.isEmpty()) mime = guessMime(name);
        Context ctx = plugin.getContext();
        if (ctx == null) return fail("storage:share", "no context");
        boolean chooser = packageName.trim().isEmpty();
        return LauncherCoordinator.sendToPackage(ctx, uri, name, mime, packageName.trim(), chooser, title);
    }

    /**
     * One-level ACTION_SEND_MULTIPLE. Returns null when {@code path} is not a directory
     * so the file share path can run.
     */
    private JSObject shareSdcardDirectory(String path, String packageName, String title) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !isAllFilesGranted()) {
            File base = Environment.getExternalStorageDirectory();
            File dir = base != null ? resolveUnder(base, path) : null;
            if (dir != null && dir.isDirectory()) {
                requestAllFiles();
                return fail("storage:share", "all-files-required");
            }
            return null;
        }
        File base = Environment.getExternalStorageDirectory();
        File dir = base != null ? resolveUnder(base, path) : null;
        if (dir == null || !dir.isDirectory()) return null;
        Context ctx = plugin.getContext();
        if (ctx == null) return fail("storage:share", "no context");
        File[] kids = dir.listFiles();
        java.util.ArrayList<String> uris = new java.util.ArrayList<>();
        if (kids != null) {
            for (File kid : kids) {
                if (kid == null || !kid.isFile()) continue;
                String n = kid.getName();
                if (n == null || n.startsWith(".")) continue;
                if (uris.size() >= 40) break;
                Uri share = shareableFileUri(ctx, kid);
                if (share != null) uris.add(share.toString());
            }
        }
        if (uris.isEmpty()) return fail("storage:share", "empty directory");
        boolean chooser = packageName == null || packageName.isEmpty();
        return LauncherCoordinator.sendManyToPackage(ctx, uris, title, packageName, chooser);
    }

    /**
     * WHY: Explorer Delete used OPFS {@code remove()} — Capacitor {@code /sdcard/} {@code /saf/}
     * never hit the filesystem. All-files or SAF write grant required.
     */
    JSObject delete(JSObject payload) {
        String root = payload != null ? payload.getString("root", "sdcard") : "sdcard";
        String path = payload != null ? payload.getString("path", "/") : "/";
        if ("saf".equals(root)) return deleteSaf(path, resolveSafTree(payload));
        return deleteSdcard(path);
    }

    /**
     * WHY: hex Save must write bytes, not a UTF-8 string of hex letters.
     * COMPAT: {@code hex} (spaces allowed) → {@code base64} → UTF-8 {@code text}.
     */
    private static byte[] decodeWritePayload(JSObject payload) {
        if (payload == null) return new byte[0];
        if (payload.has("hex")) {
            String hex = payload.getString("hex", "");
            return decodeCompactHex(hex != null ? hex : "");
        }
        if (payload.has("base64")) {
            String b64 = payload.getString("base64", "");
            if (b64 == null || b64.trim().isEmpty()) return new byte[0];
            try {
                return Base64.decode(b64, Base64.DEFAULT);
            } catch (Exception e) {
                return new byte[0];
            }
        }
        String text = payload.getString("text", "");
        if (text == null) text = "";
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] decodeCompactHex(String raw) {
        if (raw == null || raw.isEmpty()) return new byte[0];
        StringBuilder compact = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')) {
                compact.append(c);
            }
        }
        if ((compact.length() & 1) == 1) compact.append('0');
        int n = compact.length() / 2;
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            out[i] = (byte) Integer.parseInt(compact.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    /** Compact lowercase hex — Document WebView cannot take {@code data:} for binary. */
    static String encodeCompactHex(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "";
        char[] hex = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xff;
            hex[i * 2] = HEX_DIGITS[v >>> 4];
            hex[i * 2 + 1] = HEX_DIGITS[v & 0x0f];
        }
        return new String(hex);
    }

    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();
    static final long MAX_HEX_ECHO_BYTES = 8L * 1024 * 1024;

    /**
     * Create or overwrite a file under {@code /sdcard/} or {@code /saf/}.
     * INVARIANT: refuses the storage root itself; creates missing parent folders.
     */
    JSObject write(JSObject payload) {
        String root = payload != null ? payload.getString("root", "sdcard") : "sdcard";
        String path = payload != null ? payload.getString("path", "/") : "/";
        String mime = payload != null ? payload.getString("mimeType", "text/markdown") : "text/markdown";
        if (mime == null || mime.trim().isEmpty()) mime = "text/markdown";
        byte[] bytes = decodeWritePayload(payload);
        if (bytes.length > MAX_WRITE_BYTES) return fail("storage:write", "too large");
        if ("saf".equals(root)) return writeSaf(path, bytes, mime, resolveSafTree(payload));
        return writeSdcard(path, bytes);
    }

    /** Read {@code content://} / {@code file://} for Document ACTION_VIEW. */
    JSObject readUri(JSObject payload) {
        String raw = payload != null ? payload.getString("uri", "") : "";
        if (raw == null || raw.trim().isEmpty()) return fail("storage:read-uri", "no uri");
        Uri uri;
        try {
            uri = Uri.parse(raw.trim());
        } catch (Exception e) {
            return fail("storage:read-uri", "uri");
        }
        JSObject r = base(true, "storage:read-uri");
        JSObject echo = new JSObject();
        echo.put("uri", uri != null ? uri.toString() : raw.trim());
        String mapped = uriToSdcardVirtualFile(uri);
        if (!mapped.isEmpty()) echo.put("virtualPath", mapped);
        Context ctx = plugin.getContext();
        if (ctx == null || uri == null) {
            echo.put("error", "no context");
            r.put("ok", false);
            r.put("echo", echo);
            return r;
        }
        String name = queryDisplayName(ctx, uri);
        if (name == null || name.isEmpty()) {
            String os = unwrapEmbeddedFileOsPath(uri);
            if (!os.isEmpty()) name = lastPathSegment(os);
        }
        if (name == null || name.isEmpty()) name = uri.getLastPathSegment();
        if (name == null || name.isEmpty() || name.toLowerCase().startsWith("file:")) {
            name = !mapped.isEmpty() ? lastPathSegment(mapped) : "document.txt";
        }
        long offset = payload != null ? payload.optLong("offset", 0L) : 0L;
        long length = payload != null ? payload.optLong("length", 0L) : 0L;
        try (InputStream in = openReadableStreamMaybeDecoded(ctx, uri, raw.trim())) {
            if (in == null) {
                echo.put("error", "unreadable");
                r.put("ok", false);
            } else {
                fillReadEcho(echo, in, name, guessMime(name), -1, offset, length);
            }
        } catch (Exception e) {
            Log.w(TAG, "readUri failed", e);
            echo.put("error", String.valueOf(e.getMessage()));
            r.put("ok", false);
        }
        r.put("echo", echo);
        return r;
    }

    /** Overwrite a persisted {@code content://} from a previous create-document pick. */
    JSObject writeUri(JSObject payload) {
        String uri = payload != null ? payload.getString("uri", "") : "";
        if (uri == null || uri.trim().isEmpty()) return fail("storage:write-uri", "no uri");
        byte[] bytes = decodeWritePayload(payload);
        if (bytes.length > MAX_WRITE_BYTES) return fail("storage:write-uri", "too large");
        return writeBytesToUri(Uri.parse(uri.trim()), bytes, "storage:write-uri");
    }

    /**
     * WHY: Android WebView {@code navigator.clipboard.write(ClipboardItem)} does not
     * put a bitmap on the system clipboard. Use FileProvider/SAF URI + ClipData.
     */
    JSObject copyImage(JSObject payload) {
        Context ctx = plugin.getContext();
        if (ctx == null) return fail("storage:copy-image", "no context");
        String root = payload != null ? payload.getString("root", "") : "";
        String path = payload != null ? payload.getString("path", "") : "";
        if (root != null && !root.trim().isEmpty() && path != null && !path.trim().isEmpty()) {
            JSObject resolved = uri(payload);
            boolean ok = false;
            try {
                ok = resolved.getBoolean("ok", false);
            } catch (Exception ignored) {
                /* Capacitor JSObject */
            }
            JSObject echo = null;
            try {
                echo = resolved.getJSObject("echo");
            } catch (Exception ignored) {
                /* optional */
            }
            String uri = echo != null ? echo.getString("uri", "") : "";
            if (ok && uri != null && !uri.isEmpty()) {
                String name = echo.getString("name", "image");
                String mime = echo.getString("mime", "");
                if (mime == null || mime.isEmpty()) mime = guessMime(name);
                if (mime == null || !mime.startsWith("image/")) mime = "image/*";
                return setClipboardImageUri(ctx, uri, mime, name);
            }
        }
        String data = payload != null ? payload.getString("data", "") : "";
        if (data == null || data.isEmpty()) {
            data = payload != null ? payload.getString("dataUrl", "") : "";
        }
        if (data == null || data.trim().isEmpty()) {
            return fail("storage:copy-image", "no image");
        }
        String mime = payload != null ? payload.getString("mimeType", "") : "";
        if (mime == null || mime.isEmpty()) {
            mime = payload != null ? payload.getString("mime", "") : "";
        }
        if (mime == null || mime.isEmpty()) mime = "image/png";
        String name = payload != null ? payload.getString("name", "image.png") : "image.png";
        try {
            String raw = data.trim();
            int comma = raw.indexOf(',');
            if (raw.regionMatches(true, 0, "data:", 0, 5) && comma > 0) {
                raw = raw.substring(comma + 1);
            }
            byte[] bytes = Base64.decode(raw.replaceAll("\\s+", ""), Base64.DEFAULT);
            if (bytes == null || bytes.length == 0) return fail("storage:copy-image", "decode");
            File file = writeClipPng(ctx, bytes, mime, name);
            if (file == null) return fail("storage:copy-image", "write");
            Uri uri = FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".fileprovider", file);
            return setClipboardImageUri(ctx, uri.toString(), "image/png", file.getName());
        } catch (Exception e) {
            Log.w(TAG, "copyImage failed", e);
            return fail("storage:copy-image", String.valueOf(e.getMessage()));
        }
    }

    private static JSObject setClipboardImageUri(Context ctx, String rawUri, String mime, String label) {
        try {
            Uri parsed = Uri.parse(rawUri);
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return fail("storage:copy-image", "no clipboard");
            String type = mime != null && !mime.isEmpty() ? mime : "image/*";
            String[] mimes = type.startsWith("image/")
                    ? new String[] { type, "image/*" }
                    : new String[] { "image/*", type };
            ClipData clip = new ClipData(new ClipDescription(label != null ? label : "image", mimes),
                    new ClipData.Item(parsed));
            cm.setPrimaryClip(clip);
            JSObject r = base(true, "storage:copy-image");
            JSObject echo = new JSObject();
            echo.put("copied", true);
            echo.put("uri", rawUri);
            echo.put("mime", type);
            r.put("echo", echo);
            return r;
        } catch (Exception e) {
            Log.w(TAG, "setClipboardImageUri failed", e);
            return fail("storage:copy-image", String.valueOf(e.getMessage()));
        }
    }

    private static File writeClipPng(Context ctx, byte[] bytes, String mime, String name) {
        File dir = new File(ctx.getCacheDir(), "cwsp-clip");
        if (!dir.isDirectory() && !dir.mkdirs()) return null;
        byte[] out = bytes;
        String ext = ".png";
        if (mime == null || !mime.equals("image/png")) {
            Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            if (bmp != null) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                boolean ok = bmp.compress(Bitmap.CompressFormat.PNG, 100, bos);
                bmp.recycle();
                if (ok) out = bos.toByteArray();
            } else {
                ext = extFromName(name);
            }
        }
        File file = new File(dir, "clip-" + System.currentTimeMillis() + ext);
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(out);
            return file;
        } catch (Exception e) {
            Log.w(TAG, "writeClipPng failed", e);
            return null;
        }
    }

    private static String extFromName(String name) {
        if (name == null) return ".bin";
        int i = name.lastIndexOf('.');
        if (i < 0) return ".bin";
        String ext = name.substring(i).toLowerCase();
        if (ext.length() > 8) return ".bin";
        return ext;
    }

    /** Absolute filesystem path or SAF content:// — for “Copy real path”. */
    JSObject realPath(JSObject payload) {
        String root = payload != null ? payload.getString("root", "sdcard") : "sdcard";
        String path = payload != null ? payload.getString("path", "/") : "/";
        JSObject r = base(true, "storage:realpath");
        JSObject echo = new JSObject();
        echo.put("root", root);
        if ("saf".equals(root)) {
            JSObject uri = uriSaf(path, resolveSafTree(payload));
            JSObject uriEcho = null;
            try {
                uriEcho = uri.getJSObject("echo");
            } catch (Exception ignored) {
                /* optional */
            }
            String content = uriEcho != null ? uriEcho.getString("uri", "") : "";
            if (content == null || content.isEmpty()) {
                echo.put("error", "not found");
                r.put("ok", false);
                r.put("echo", echo);
                return r;
            }
            echo.put("path", content);
            echo.put("uri", content);
            r.put("echo", echo);
            return r;
        }
        File base = Environment.getExternalStorageDirectory();
        File file = base != null ? resolveUnder(base, path) : null;
        if (file == null || !file.exists()) {
            echo.put("error", "not found");
            r.put("ok", false);
            r.put("echo", echo);
            return r;
        }
        echo.put("path", file.getAbsolutePath());
        r.put("echo", echo);
        return r;
    }

    JSObject open(JSObject payload) {
        String packageName = payload != null ? payload.getString("packageName", "") : "";
        if (packageName == null) packageName = "";
        packageName = packageName.trim();
        String mimeType = payload != null ? payload.getString("mimeType", "") : "";
        if (mimeType == null || mimeType.isEmpty()) {
            mimeType = payload != null ? payload.getString("type", "") : "";
        }
        if (mimeType == null) mimeType = "";
        String title = payload != null ? payload.getString("title", "Open with") : "Open with";
        if (title == null || title.trim().isEmpty()) title = "Open with";
        boolean chooser = packageName.isEmpty();
        if (payload != null && payload.has("chooser")) {
            try {
                Object raw = payload.get("chooser");
                if (raw instanceof Boolean) {
                    chooser = (Boolean) raw;
                } else if (raw != null) {
                    String s = String.valueOf(raw).trim().toLowerCase();
                    chooser = !("false".equals(s) || "0".equals(s) || "no".equals(s));
                }
            } catch (Exception ignored) {
                /* keep default */
            }
        }
        JSObject resolved = uri(payload);
        boolean ok = false;
        try {
            ok = resolved.getBoolean("ok", false);
        } catch (Exception ignored) {
            /* Capacitor JSObject */
        }
        JSObject echo = null;
        try {
            echo = resolved.getJSObject("echo");
        } catch (Exception ignored) {
            /* optional */
        }
        String uri = echo != null ? echo.getString("uri", "") : "";
        if (!ok || uri == null || uri.isEmpty()) {
            String err = echo != null ? echo.getString("error", "not a file") : "not a file";
            if ("all-files-required".equals(err)) requestAllFiles();
            return fail("storage:open", err != null && !err.isEmpty() ? err : "not a file");
        }
        String name = echo.getString("name", "file");
        String mime = mimeType.trim().isEmpty() ? echo.getString("mime", "") : mimeType.trim();
        if (mime == null || mime.isEmpty()) mime = guessMime(name);
        Context ctx = plugin.getContext();
        if (ctx == null) return fail("storage:open", "no context");
        /* WHY: file:// is blocked for QuickEdit / editors on API 24+. Need FileProvider. */
        if (uri.regionMatches(true, 0, "file:", 0, 5)) {
            return fail("storage:open", "fileprovider-required");
        }
        if (!packageName.isEmpty()) {
            JSObject sent = LauncherCoordinator.sendToPackage(
                    ctx, uri, name, mime, packageName, false, title);
            boolean sentOk = false;
            try {
                sentOk = sent != null && sent.getBoolean("ok", false);
            } catch (Exception ignored) {
                /* fall through */
            }
            if (sentOk) return sent;
            /* WHY: setPackage can miss OEM filters — VIEW chooser lists QuickEdit + Document. */
            return LauncherCoordinator.openUri(
                    ctx, uri, "", true, title, LauncherCoordinator.systemOpenMime(name, mime));
        }
        if (chooser) {
            return LauncherCoordinator.openUri(
                    ctx, uri, "", true, title, LauncherCoordinator.systemOpenMime(name, mime));
        }
        return LauncherCoordinator.openUri(
                ctx, uri, "", true, title, LauncherCoordinator.systemOpenMime(name, mime));
    }

    /**
     * WHY: Explorer context menu installs a local APK through the same
     * REQUEST_INSTALL_PACKAGES path as Settings updates, using the existing
     * storage resolver for /sdcard and SAF documents.
     */
    JSObject installApk(JSObject payload) {
        String channel = "storage:install-apk";
        JSObject resolved = uri(payload);
        boolean ok = false;
        try {
            ok = resolved.getBoolean("ok", false);
        } catch (Exception ignored) {
            /* Capacitor JSObject */
        }
        JSObject echo = null;
        try {
            echo = resolved.getJSObject("echo");
        } catch (Exception ignored) {
            /* optional */
        }
        String uri = echo != null ? echo.getString("uri", "") : "";
        if (!ok || uri == null || uri.isEmpty()) {
            String err = echo != null ? echo.getString("error", "not a file") : "not a file";
            if ("all-files-required".equals(err)) requestAllFiles();
            return fail(channel, err != null && !err.isEmpty() ? err : "not a file");
        }
        Context ctx = plugin.getContext();
        if (ctx == null) return fail(channel, "no context");
        String name = echo.getString("name", "");
        if (name == null || name.trim().isEmpty()) {
            String path = payload != null ? payload.getString("path", "") : "";
            int slash = path != null ? path.lastIndexOf('/') : -1;
            name = slash >= 0 ? path.substring(slash + 1) : path;
        }
        return AppUpdateHelper.installLocalApk(
                ctx,
                plugin.getActivity(),
                Uri.parse(uri),
                name
        );
    }

    JSObject allFilesStatus() {
        JSObject r = base(true, "storage:all-files-status");
        JSObject echo = new JSObject();
        boolean granted = isAllFilesGranted();
        echo.put("allFilesAccess", granted);
        echo.put("runtimeGranted", granted);
        echo.put("note", granted
                ? "All-files access is granted."
                : "All-files access is off. Open system settings to allow manage-all-files.");
        String saf = readSafUri();
        if (saf != null && !saf.isEmpty()) echo.put("incomingDir", saf);
        r.put("echo", echo);
        return r;
    }

    JSObject requestAllFiles() {
        Activity activity = plugin.getActivity();
        JSObject r = base(activity != null, "storage:all-files-request");
        JSObject echo = new JSObject();
        if (activity == null) {
            echo.put("error", "no activity");
            r.put("echo", echo);
            return r;
        }
        try {
            Intent intent = new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
            intent.setData(Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(intent);
            echo.put("opened", true);
        } catch (Exception e) {
            try {
                activity.startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                echo.put("opened", true);
            } catch (Exception e2) {
                Log.w(TAG, "all-files settings failed", e2);
                echo.put("error", "settings unavailable");
                r.put("ok", false);
            }
        }
        echo.put("allFilesAccess", isAllFilesGranted());
        r.put("echo", echo);
        return r;
    }

    JSObject requestMedia() {
        JSObject r = base(true, "files:storage:request-media");
        JSObject echo = new JSObject();
        echo.put("runtimeGranted", isAllFilesGranted());
        echo.put("allFilesAccess", isAllFilesGranted());
        echo.put("note", "Launcher uses all-files access for /sdcard/.");
        r.put("echo", echo);
        return r;
    }

    JSObject openExplorer() {
        Activity activity = plugin.getActivity();
        JSObject r = base(activity != null, "files:storage:open-explorer");
        JSObject echo = new JSObject();
        if (activity == null) {
            echo.put("error", "no activity");
            r.put("echo", echo);
            return r;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(Uri.parse("content://com.android.externalstorage.documents/root/primary"),
                    DocumentsContract.Document.MIME_TYPE_DIR);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
            echo.put("opened", true);
        } catch (Exception e) {
            echo.put("note", "Use in-app Explorer /sdcard/ or /saf/.");
        }
        r.put("echo", echo);
        return r;
    }

    JSObject showPaths() {
        JSObject r = base(true, "files:storage:status");
        JSObject echo = new JSObject();
        File ext = Environment.getExternalStorageDirectory();
        echo.put("outgoingDir", ext != null ? ext.getAbsolutePath() : "/sdcard");
        echo.put("incomingAppDir", ext != null ? new File(ext, "Download").getAbsolutePath() : "/sdcard/Download");
        echo.put("landingMode", readSafUri().isEmpty() ? "app" : "saf");
        echo.put("incomingDir", readSafUri());
        echo.put("readmePath", "");
        echo.put("allFilesAccess", isAllFilesGranted());
        r.put("echo", echo);
        return r;
    }

    private static final long MAX_READ_BYTES = 16L * 1024 * 1024;
    private static final long MAX_SHARE_COPY = 32L * 1024 * 1024;

    /** Keep the original basename so QuickEdit / Process attachments are not `open-123-note_md`. */
    private static String shareDisplayName(File file) {
        String raw = file != null ? file.getName() : "";
        if (raw == null) raw = "";
        raw = raw.replace('\\', '_').replace('/', '_').trim();
        if (raw.isEmpty() || ".".equals(raw) || "..".equals(raw)) return "file";
        return raw;
    }

    /**
     * Fallback only: copy into cache under the original name.
     * Prefer the real `/sdcard/` file so FileProvider path is `…/Download/note.md`.
     */
    private static File copyIntoShareCache(Context ctx, File file) {
        if (ctx == null || file == null || !file.isFile()) return null;
        if (file.length() <= 0 || file.length() > MAX_SHARE_COPY) return null;
        File dir = new File(ctx.getCacheDir(), "files");
        if (!dir.isDirectory() && !dir.mkdirs()) return null;
        File dest = new File(dir, shareDisplayName(file));
        try (FileInputStream in = new FileInputStream(file);
                FileOutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
            return dest;
        } catch (Exception e) {
            Log.w(TAG, "copyIntoShareCache failed", e);
            if (dest.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dest.delete();
            }
            return null;
        }
    }

    private static Uri shareableFileUri(Context ctx, File file) {
        if (ctx == null || file == null || !file.isFile()) return null;
        String authority = ctx.getPackageName() + ".fileprovider";
        try {
            return FileProvider.getUriForFile(ctx, authority, file);
        } catch (Exception e) {
            Log.w(TAG, "FileProvider on original file failed — cache copy", e);
        }
        File copied = copyIntoShareCache(ctx, file);
        if (copied == null) return null;
        try {
            return FileProvider.getUriForFile(ctx, authority, copied);
        } catch (Exception e) {
            Log.w(TAG, "shareable FileProvider failed", e);
            return null;
        }
    }

    private JSObject uriSdcard(String path) {
        JSObject r = base(true, "storage:uri");
        JSObject echo = new JSObject();
        echo.put("root", "sdcard");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !isAllFilesGranted()) {
            echo.put("error", "all-files-required");
            r.put("ok", false);
            r.put("echo", echo);
            return r;
        }
        File base = Environment.getExternalStorageDirectory();
        File file = base != null ? resolveUnder(base, path) : null;
        if (file == null || !file.isFile()) {
            echo.put("error", "not a file");
            r.put("ok", false);
            r.put("echo", echo);
            return r;
        }
        Context ctx = plugin.getContext();
        String uri = "";
        if (ctx != null) {
            Uri share = shareableFileUri(ctx, file);
            if (share != null) uri = share.toString();
        }
        if (uri == null || uri.isEmpty()) {
            echo.put("error", "fileprovider-failed");
            r.put("ok", false);
            r.put("echo", echo);
            return r;
        }
        echo.put("uri", uri);
        echo.put("name", file.getName());
        echo.put("mime", guessMime(file.getName()));
        r.put("echo", echo);
        return r;
    }

    private JSObject uriSaf(String path, String stored) {
        JSObject r = base(true, "storage:uri");
        JSObject echo = new JSObject();
        echo.put("root", "saf");
        if (stored == null) stored = "";
        if (stored.isEmpty()) {
            echo.put("error", "No SAF tree mounted.");
            r.put("ok", false);
            r.put("echo", echo);
            return r;
        }
        Context ctx = plugin.getContext();
        if (ctx == null) {
            echo.put("error", "no context");
            r.put("ok", false);
            r.put("echo", echo);
            return r;
        }
        try {
            Uri tree = Uri.parse(stored);
            String docId = walkSafFileDocumentId(ctx.getContentResolver(), tree, path);
            if (docId == null) {
                echo.put("error", "not found");
                r.put("ok", false);
                r.put("echo", echo);
                return r;
            }
            Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
            String name = lastPathSegment(path);
            echo.put("uri", doc.toString());
            echo.put("name", name);
            echo.put("mime", guessMime(name));
        } catch (Exception e) {
            Log.w(TAG, "uriSaf failed", e);
            echo.put("error", String.valueOf(e.getMessage()));
            r.put("ok", false);
        }
        r.put("echo", echo);
        return r;
    }

    private JSObject readSdcard(String path, long offset, long length) {
        JSObject r = base(true, "storage:read");
        JSObject echo = new JSObject();
        echo.put("root", "sdcard");
        File base = Environment.getExternalStorageDirectory();
        File file = base != null ? resolveUnder(base, path) : null;
        if (file != null && file.isDirectory()) {
            echo.put("error", "is-directory");
            r.put("ok", false);
            r.put("echo", echo);
            return r;
        }
        /* WHY: canRead() is often false without all-files even when the path is the Open-with file. */
        if (file != null && file.isFile()) {
            if (file.length() > MAX_READ_BYTES) {
                echo.put("error", "too large");
                r.put("ok", false);
                r.put("echo", echo);
                return r;
            }
            try (FileInputStream in = new FileInputStream(file)) {
                fillReadEcho(echo, in, file.getName(), guessMime(file.getName()), file.length(), offset, length);
            } catch (Exception e) {
                Log.w(TAG, "readSdcard failed", e);
                echo.put("error", String.valueOf(e.getMessage()));
                r.put("ok", false);
            }
            r.put("echo", echo);
            return r;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !isAllFilesGranted()) {
            echo.put("error", "all-files-required");
            r.put("ok", false);
            r.put("echo", echo);
            return r;
        }
        echo.put("error", "not a file");
        r.put("ok", false);
        r.put("echo", echo);
        return r;
    }

    private JSObject readSaf(String path, String stored, long offset, long length) {
        JSObject r = base(true, "storage:read");
        JSObject echo = new JSObject();
        echo.put("root", "saf");
        if (stored == null) stored = "";
        if (stored.isEmpty()) {
            echo.put("error", "No SAF tree mounted.");
            r.put("ok", false);
            r.put("echo", echo);
            return r;
        }
        Context ctx = plugin.getContext();
        if (ctx == null) {
            echo.put("error", "no context");
            r.put("ok", false);
            r.put("echo", echo);
            return r;
        }
        try {
            Uri tree = Uri.parse(stored);
            String docId = walkSafFileDocumentId(ctx.getContentResolver(), tree, path);
            if (docId == null) {
                echo.put("error", "not found");
                r.put("ok", false);
                r.put("echo", echo);
                return r;
            }
            Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
            String name = lastPathSegment(path);
            try (InputStream in = ctx.getContentResolver().openInputStream(doc)) {
                if (in == null) {
                    echo.put("error", "unreadable");
                    r.put("ok", false);
                } else {
                    fillReadEcho(echo, in, name, guessMime(name), -1, offset, length);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "readSaf failed", e);
            echo.put("error", String.valueOf(e.getMessage()));
            r.put("ok", false);
        }
        r.put("echo", echo);
        return r;
    }

    private static final int INLINE_ECHO_BYTES = 64 * 1024;
    private static final int READ_CHUNK_BYTES = 64 * 1024;

    private static void fillReadEcho(JSObject echo, InputStream in, String name, String mime, long knownSize)
            throws Exception {
        fillReadEcho(echo, in, name, mime, knownSize, 0L, 0L);
    }

    /**
     * Small files return UTF-8 content/hex once. Large files return chunk metadata; JS reads
     * fixed-size hex chunks via offset/length so Capacitor's bridge never carries multi-hundred-KB JSON.
     */
    private static void fillReadEcho(JSObject echo, InputStream in, String name, String mime, long knownSize,
            long offset, long length) throws Exception {
        String type = mime == null || mime.isEmpty() ? "application/octet-stream" : mime;
        String safeName = name != null && !name.isEmpty() ? name : "file";
        echo.put("name", safeName);
        echo.put("mime", type);
        if (length > 0L) {
            if (offset > 0L) skipFully(in, offset);
            int want = (int) Math.min(length, 1024L * 1024L);
            ByteArrayOutputStream out = new ByteArrayOutputStream(want);
            byte[] buf = new byte[Math.min(want, 32 * 1024)];
            int remaining = want;
            while (remaining > 0) {
                int n = in.read(buf, 0, Math.min(buf.length, remaining));
                if (n <= 0) break;
                out.write(buf, 0, n);
                remaining -= n;
            }
            byte[] bytes = out.toByteArray();
            echo.put("chunk", true);
            echo.put("offset", offset);
            echo.put("bytes", bytes.length);
            echo.put("hex", encodeCompactHex(bytes));
            if (knownSize > 0L) echo.put("size", knownSize);
            return;
        }
        if (knownSize > INLINE_ECHO_BYTES) {
            echo.put("chunked", true);
            echo.put("size", knownSize);
            return;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        long total = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > INLINE_ECHO_BYTES) {
                echo.put("chunked", true);
                echo.put("size", knownSize > 0L ? knownSize : -1L);
                return;
            }
            out.write(buf, 0, n);
        }
        byte[] bytes = out.toByteArray();
        echo.put("size", knownSize > 0L ? knownSize : bytes.length);
        String lowerName = safeName.toLowerCase();
        boolean binary = looksLikeBinary(type, lowerName, bytes);
        /* WHY: one content field — duplicating text/content in the bridge JSON doubles large payloads. */
        if (!binary) {
            String utf8 = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
            echo.put("content", utf8);
        } else {
            echo.put("binary", true);
            echo.put("error", "binary");
            if (bytes.length <= MAX_HEX_ECHO_BYTES) {
                echo.put("hex", encodeCompactHex(bytes));
            } else {
                echo.put("error", "too large");
            }
        }
    }

    private static void skipFully(InputStream in, long count) throws Exception {
        long remaining = count;
        byte[] discard = null;
        while (remaining > 0L) {
            long skipped = in.skip(remaining);
            if (skipped > 0L) {
                remaining -= skipped;
                continue;
            }
            if (discard == null) discard = new byte[16 * 1024];
            int n = in.read(discard, 0, (int) Math.min(discard.length, remaining));
            if (n <= 0) break;
            remaining -= n;
        }
    }

    private static boolean looksLikeBinary(String type, String name, byte[] bytes) {
        String t = type != null ? type.toLowerCase() : "";
        if (t.startsWith("image/") || t.startsWith("audio/") || t.startsWith("video/")
                || t.contains("pdf") || t.contains("zip") || t.contains("octet-stream")) {
            if (nameEndsWithText(name)) return false;
            if (t.contains("pdf") || t.startsWith("image/") || t.startsWith("audio/") || t.startsWith("video/")) {
                return true;
            }
        }
        if (name != null) {
            String nl = name.toLowerCase();
            if (nl.endsWith(".pdf") || nl.endsWith(".png") || nl.endsWith(".jpg")
                    || nl.endsWith(".jpeg") || nl.endsWith(".gif") || nl.endsWith(".webp")
                    || nl.endsWith(".zip") || nl.endsWith(".apk")
                    || nl.endsWith(".gz") || nl.endsWith(".gzip") || nl.endsWith(".svgz") || nl.endsWith(".br")
                    || nl.endsWith(".bz") || nl.endsWith(".bz2")) {
                return true;
            }
        }
        if (bytes == null || bytes.length == 0) return false;
        int cap = Math.min(bytes.length, 256);
        int nul = 0;
        for (int i = 0; i < cap; i++) {
            if (bytes[i] == 0) nul++;
        }
        return nul > 2;
    }

    private static boolean nameEndsWithText(String name) {
        if (name == null) return false;
        String n = name.toLowerCase();
        for (int i = 0; i < 3; i++) {
            try {
                String decoded = Uri.decode(n);
                if (decoded == null || decoded.equals(n)) break;
                n = decoded;
            } catch (Exception e) {
                break;
            }
        }
        int slash = Math.max(n.lastIndexOf('/'), n.lastIndexOf('\\'));
        if (slash >= 0 && slash + 1 < n.length()) n = n.substring(slash + 1);
        return n.endsWith(".md") || n.endsWith(".markdown") || n.endsWith(".txt")
                || n.endsWith(".log") || n.endsWith(".csv") || n.endsWith(".json")
                || n.endsWith(".xml") || n.endsWith(".html") || n.endsWith(".htm")
                || n.endsWith(".css") || n.endsWith(".js") || n.endsWith(".ts")
                || n.endsWith(".yml") || n.endsWith(".yaml");
    }

    private static String lastPathSegment(String path) {
        if (path == null) return "file";
        String[] parts = path.split("/");
        for (int i = parts.length - 1; i >= 0; i--) {
            if (parts[i] != null && !parts[i].isEmpty()) return parts[i];
        }
        return "file";
    }

    /**
     * WHY: Android {@code MimeTypeMap} maps {@code .ts} → {@code video/mp2t}.
     * CREATE_DOCUMENT then opens as video or strips the TypeScript name.
     */
    private static String sanitizeCreateDocumentMime(String name, String mime) {
        String n = name != null ? name.toLowerCase() : "";
        String m = mime != null ? mime.trim().toLowerCase() : "";
        if (m.startsWith("video/") || "video/mp2t".equals(m)) return "application/octet-stream";
        if (n.endsWith(".ts") || n.endsWith(".tsx") || n.endsWith(".mts") || n.endsWith(".cts")
                || n.endsWith(".js") || n.endsWith(".jsx") || n.endsWith(".mjs") || n.endsWith(".cjs")
                || n.endsWith(".css") || n.endsWith(".scss") || n.endsWith(".json")
                || n.endsWith(".yml") || n.endsWith(".yaml") || n.endsWith(".py")
                || n.endsWith(".sh") || n.endsWith(".xml")) {
            return "application/octet-stream";
        }
        if (!n.isEmpty() && n.contains(".") && !n.endsWith(".md") && !n.endsWith(".markdown")
                && ("text/markdown".equals(m) || m.isEmpty())) {
            return "application/octet-stream";
        }
        return m.isEmpty() ? "application/octet-stream" : mime.trim();
    }

    private static String guessMime(String name) {
        String n = name != null ? name.toLowerCase() : "";
        if (n.endsWith(".ts") || n.endsWith(".tsx") || n.endsWith(".mts") || n.endsWith(".cts")) {
            return "text/plain";
        }
        if (n.endsWith(".txt") || n.endsWith(".log") || n.endsWith(".csv")) return "text/plain";
        if (n.endsWith(".md") || n.endsWith(".markdown")) return "text/markdown";
        if (n.endsWith(".html") || n.endsWith(".htm")) return "text/html";
        if (n.endsWith(".json")) return "application/json";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".svg")) return "image/svg+xml";
        if (n.endsWith(".svgz")) return "application/gzip";
        if (n.endsWith(".pdf")) return "application/pdf";
        return "application/octet-stream";
    }

    /** Walk a SAF tree to a file document id (last segment is the file). */
    private static String walkSafFileDocumentId(ContentResolver cr, Uri tree, String path) {
        String docId = DocumentsContract.getTreeDocumentId(tree);
        if (path == null || path.isEmpty() || "/".equals(path)) return null;
        String[] segs = path.split("/");
        int last = -1;
        for (int i = 0; i < segs.length; i++) {
            if (segs[i] != null && !segs[i].isEmpty()) last = i;
        }
        if (last < 0) return null;
        for (int i = 0; i < segs.length; i++) {
            String seg = segs[i];
            if (seg == null || seg.isEmpty()) continue;
            boolean wantFile = i == last;
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
            String next = null;
            try (Cursor cursor = cr.query(
                    children,
                    new String[]{
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            DocumentsContract.Document.COLUMN_MIME_TYPE
                    },
                    null, null, null)) {
                if (cursor == null) break;
                while (cursor.moveToNext()) {
                    String name = cursorText(cursor, DocumentsContract.Document.COLUMN_DISPLAY_NAME);
                    String mime = cursorText(cursor, DocumentsContract.Document.COLUMN_MIME_TYPE);
                    boolean isDir = safMimeIsDirectory(mime);
                    if (safNameMatches(seg, name) && (wantFile ? !isDir : isDir)) {
                        next = cursorText(cursor, DocumentsContract.Document.COLUMN_DOCUMENT_ID);
                        break;
                    }
                }
            }
            if (next == null) return null;
            docId = next;
        }
        return docId;
    }

    private JSObject deleteSdcard(String path) {
        JSObject r = base(true, "storage:delete");
        JSObject echo = new JSObject();
        echo.put("root", "sdcard");
        File base = Environment.getExternalStorageDirectory();
        if (base == null) return fail("storage:delete", "no external storage");
        File file = resolveUnder(base, path);
        if (file == null) return fail("storage:delete", "bad path");
        try {
            String rootPath = base.getCanonicalPath();
            String targetPath = file.getCanonicalPath();
            if (targetPath.equals(rootPath) || !targetPath.startsWith(rootPath + File.separator)) {
                return fail("storage:delete", "refused");
            }
        } catch (Exception e) {
            return fail("storage:delete", "path");
        }
        if (!file.exists()) return fail("storage:delete", "not found");
        if (!isAllFilesGranted() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            echo.put("error", "All-files access is required to delete /sdcard/.");
            r.put("ok", false);
            r.put("echo", echo);
            return r;
        }
        boolean isDir = file.isDirectory();
        boolean ok = deleteRecursive(file);
        echo.put("deleted", ok);
        echo.put("name", file.getName());
        echo.put("kind", isDir ? "directory" : "file");
        if (!ok) {
            echo.put("error", "delete failed");
            r.put("ok", false);
        }
        r.put("echo", echo);
        return r;
    }

    private JSObject deleteSaf(String path, String stored) {
        JSObject r = base(true, "storage:delete");
        JSObject echo = new JSObject();
        echo.put("root", "saf");
        if (stored == null) stored = "";
        if (stored.isEmpty()) return fail("storage:delete", "No SAF tree mounted.");
        if (path == null || path.isEmpty() || "/".equals(path)) {
            return fail("storage:delete", "refused");
        }
        Context ctx = plugin.getContext();
        if (ctx == null) return fail("storage:delete", "no context");
        try {
            Uri tree = Uri.parse(stored);
            ContentResolver cr = ctx.getContentResolver();
            StorageLoc loc = new StorageLoc("saf", stored, normalizeRelPath(path));
            if (loc.path.isEmpty()) return fail("storage:delete", "refused");
            String kind = locationKind(loc, cr);
            if (kind.isEmpty()) return fail("storage:delete", "not found");
            SafNode node = safNode(cr, stored, loc.path);
            if (node != null && node.docId.equals(DocumentsContract.getTreeDocumentId(tree))) {
                return fail("storage:delete", "refused");
            }
            boolean ok = deleteLocationRecursive(loc, cr);
            echo.put("deleted", ok);
            echo.put("kind", kind);
            echo.put("name", lastPathSegment(path));
            if (!ok) {
                echo.put("error", "delete failed");
                r.put("ok", false);
            }
            r.put("echo", echo);
            return r;
        } catch (Exception e) {
            Log.w(TAG, "deleteSaf failed", e);
            return fail("storage:delete", String.valueOf(e.getMessage()));
        }
    }

    private static boolean deleteRecursive(File file) {
        if (file == null || !file.exists()) return false;
        if (file.isDirectory()) {
            File[] kids = file.listFiles();
            if (kids != null) {
                for (File kid : kids) {
                    if (!deleteRecursive(kid)) return false;
                }
            }
        }
        return file.delete();
    }

    /** Last path segment may be a file or a folder. Missing child → null (do not delete parent). */
    private static String walkSafAnyDocumentId(ContentResolver cr, Uri tree, String path) {
        String docId = DocumentsContract.getTreeDocumentId(tree);
        if (path == null || path.isEmpty() || "/".equals(path)) return null;
        String[] raw = path.split("/");
        java.util.ArrayList<String> segs = new java.util.ArrayList<>();
        for (String seg : raw) {
            if (seg != null && !seg.isEmpty() && !".".equals(seg) && !"..".equals(seg)) {
                segs.add(seg);
            }
        }
        if (segs.isEmpty()) return null;
        for (int i = 0; i < segs.size(); i++) {
            String seg = segs.get(i);
            boolean last = i == segs.size() - 1;
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
            String next = null;
            try (Cursor cursor = cr.query(
                    children,
                    new String[]{
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            DocumentsContract.Document.COLUMN_MIME_TYPE
                    },
                    null, null, null)) {
                if (cursor == null) return null;
                while (cursor.moveToNext()) {
                    String name = cursorText(cursor, DocumentsContract.Document.COLUMN_DISPLAY_NAME);
                    String mime = cursorText(cursor, DocumentsContract.Document.COLUMN_MIME_TYPE);
                    boolean isDir = safMimeIsDirectory(mime);
                    if (!safNameMatches(seg, name)) continue;
                    if (!last && !isDir) continue;
                    next = cursorText(cursor, DocumentsContract.Document.COLUMN_DOCUMENT_ID);
                    break;
                }
            }
            if (next == null) return null;
            docId = next;
        }
        return docId;
    }

    private JSObject listSdcard(String path) {
        JSObject r = base(true, "storage:list");
        JSObject echo = new JSObject();
        echo.put("root", "sdcard");
        echo.put("allFilesAccess", isAllFilesGranted());
        File base = Environment.getExternalStorageDirectory();
        if (base == null) {
            echo.put("error", "no external storage");
            echo.put("entries", new JSArray());
            r.put("ok", false);
            r.put("echo", echo);
            return r;
        }
        File dir = resolveUnder(base, path);
        File[] files = dir != null ? dir.listFiles() : null;
        JSArray entries = new JSArray();
        if (files != null) {
            for (File file : files) {
                if (file == null) continue;
                JSObject row = new JSObject();
                row.put("name", file.getName());
                row.put("kind", file.isDirectory() ? "directory" : "file");
                row.put("size", file.length());
                row.put("lastModified", file.lastModified());
                entries.put(row);
            }
        } else if (!isAllFilesGranted()) {
            echo.put("note", "All-files access is required to list /sdcard/.");
        }
        echo.put("entries", entries);
        r.put("echo", echo);
        return r;
    }

    private JSObject listSaf(String path, String stored) {
        JSObject r = base(true, "storage:list");
        JSObject echo = new JSObject();
        echo.put("root", "saf");
        if (stored == null) stored = "";
        echo.put("incomingDir", stored);
        if (stored.isEmpty()) {
            echo.put("entries", new JSArray());
            echo.put("note", "No SAF tree mounted.");
            r.put("echo", echo);
            return r;
        }
        Context ctx = plugin.getContext();
        if (ctx == null) {
            echo.put("error", "no context");
            echo.put("entries", new JSArray());
            r.put("ok", false);
            r.put("echo", echo);
            return r;
        }
        try {
            Uri tree = Uri.parse(stored);
            String docId = walkSafDocumentId(ctx.getContentResolver(), tree, path);
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
            echo.put("entries", queryChildren(ctx.getContentResolver(), children));
        } catch (Exception e) {
            Log.w(TAG, "listSaf failed", e);
            echo.put("entries", new JSArray());
            echo.put("error", String.valueOf(e.getMessage()));
        }
        r.put("echo", echo);
        return r;
    }

    private static String walkSafDocumentId(ContentResolver cr, Uri tree, String path) {
        String docId = DocumentsContract.getTreeDocumentId(tree);
        if (path == null || path.isEmpty() || "/".equals(path)) return docId;
        for (String seg : path.split("/")) {
            if (seg == null || seg.isEmpty()) continue;
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
            String next = null;
            try (Cursor cursor = cr.query(
                    children,
                    new String[]{
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            DocumentsContract.Document.COLUMN_MIME_TYPE
                    },
                    null, null, null)) {
                if (cursor == null) break;
                while (cursor.moveToNext()) {
                    String name = cursorText(cursor, DocumentsContract.Document.COLUMN_DISPLAY_NAME);
                    String mime = cursorText(cursor, DocumentsContract.Document.COLUMN_MIME_TYPE);
                    if (safNameMatches(seg, name) && safMimeIsDirectory(mime)) {
                        next = cursorText(cursor, DocumentsContract.Document.COLUMN_DOCUMENT_ID);
                        break;
                    }
                }
            }
            if (next == null) return docId;
            docId = next;
        }
        return docId;
    }

    private static JSArray queryChildren(ContentResolver cr, Uri children) {
        JSArray entries = new JSArray();
        try (Cursor cursor = cr.query(
                children,
                new String[]{
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                        DocumentsContract.Document.COLUMN_SIZE,
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED
                },
                null, null, null)) {
            if (cursor == null) return entries;
            while (cursor.moveToNext()) {
                JSObject row = new JSObject();
                String display = cursorText(cursor, DocumentsContract.Document.COLUMN_DISPLAY_NAME);
                String docId = cursorText(cursor, DocumentsContract.Document.COLUMN_DOCUMENT_ID);
                if (display.isEmpty()) display = docId;
                String name = safLeafName(display);
                if (name.isEmpty()) name = display;
                if (name.isEmpty()) continue;
                String mime = cursorText(cursor, DocumentsContract.Document.COLUMN_MIME_TYPE);
                row.put("name", name);
                row.put("kind", safMimeIsDirectory(mime) ? "directory" : "file");
                long size = cursorLong(cursor, DocumentsContract.Document.COLUMN_SIZE, -1L);
                if (size >= 0L) row.put("size", size);
                long modified = cursorLong(cursor, DocumentsContract.Document.COLUMN_LAST_MODIFIED, -1L);
                if (modified >= 0L) row.put("lastModified", modified);
                entries.put(row);
            }
        } catch (Exception e) {
            Log.w(TAG, "queryChildren failed", e);
        }
        return entries;
    }

    private boolean isAllFilesGranted() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return true;
        try {
            return Environment.isExternalStorageManager();
        } catch (Exception e) {
            return false;
        }
    }

    private String readSafUri() {
        List<SafMount> mounts = readSafMounts();
        if (!mounts.isEmpty()) return mounts.get(0).uri;
        Context ctx = plugin.getContext();
        if (ctx == null) return "";
        try {
            for (UriPermission perm : ctx.getContentResolver().getPersistedUriPermissions()) {
                if (perm.isReadPermission() && perm.getUri() != null) {
                    return perm.getUri().toString();
                }
            }
        } catch (Exception ignored) {
            /* no persisted grants */
        }
        return "";
    }

    private JSObject writeSdcard(String path, byte[] bytes) {
        JSObject r = base(true, "storage:write");
        JSObject echo = new JSObject();
        echo.put("root", "sdcard");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !isAllFilesGranted()) {
            echo.put("error", "all-files-required");
            r.put("ok", false);
            r.put("echo", echo);
            return r;
        }
        File base = Environment.getExternalStorageDirectory();
        if (base == null) return fail("storage:write", "no external storage");
        File file = resolveUnder(base, path);
        if (file == null) return fail("storage:write", "bad path");
        try {
            String rootPath = base.getCanonicalPath();
            String targetPath = file.getCanonicalPath();
            if (targetPath.equals(rootPath) || !targetPath.startsWith(rootPath + File.separator)) {
                return fail("storage:write", "refused");
            }
        } catch (Exception e) {
            return fail("storage:write", "path");
        }
        File parent = file.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            return fail("storage:write", "mkdir");
        }
        try (FileOutputStream out = new FileOutputStream(file, false)) {
            out.write(bytes != null ? bytes : new byte[0]);
            out.flush();
            echo.put("written", true);
            echo.put("name", file.getName());
            echo.put("path", file.getAbsolutePath());
        } catch (Exception e) {
            Log.w(TAG, "writeSdcard failed", e);
            return fail("storage:write", String.valueOf(e.getMessage()));
        }
        r.put("echo", echo);
        return r;
    }

    private JSObject writeSaf(String path, byte[] bytes, String mime, String stored) {
        if (stored == null) stored = "";
        if (stored.isEmpty()) return fail("storage:write", "No SAF tree mounted.");
        if (path == null || path.isEmpty() || "/".equals(path)) return fail("storage:write", "refused");
        Context ctx = plugin.getContext();
        if (ctx == null) return fail("storage:write", "no context");
        try {
            Uri tree = Uri.parse(stored);
            ContentResolver cr = ctx.getContentResolver();
            String docId = ensureSafFileDocumentId(cr, tree, path, mime);
            if (docId == null) return fail("storage:write", "create failed");
            Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
            JSObject written = writeBytesToUri(doc, bytes, "storage:write");
            JSObject writtenEcho = null;
            try {
                writtenEcho = written.getJSObject("echo");
            } catch (Exception ignored) {
                /* optional */
            }
            if (writtenEcho != null) {
                writtenEcho.put("root", "saf");
                writtenEcho.put("name", lastPathSegment(path));
            }
            return written;
        } catch (Exception e) {
            Log.w(TAG, "writeSaf failed", e);
            return fail("storage:write", String.valueOf(e.getMessage()));
        }
    }

    private JSObject writeBytesToUri(Uri uri, byte[] bytes, String channel) {
        JSObject r = base(true, channel);
        JSObject echo = new JSObject();
        Context ctx = plugin.getContext();
        if (ctx == null || uri == null) return fail(channel, "no context");
        OutputStream out = null;
        try {
            out = ctx.getContentResolver().openOutputStream(uri, "wt");
            if (out == null) out = ctx.getContentResolver().openOutputStream(uri, "w");
            if (out == null) return fail(channel, "no stream");
            out.write(bytes != null ? bytes : new byte[0]);
            out.flush();
            echo.put("written", true);
            echo.put("uri", uri.toString());
            echo.put("ok", true);
        } catch (Exception e) {
            Log.w(TAG, "writeBytesToUri failed", e);
            return fail(channel, String.valueOf(e.getMessage()));
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Exception ignored) {
                    /* already flushed */
                }
            }
        }
        r.put("echo", echo);
        return r;
    }

    /** Walk or create each SAF segment; last segment is the file. */
    private static String ensureSafFileDocumentId(ContentResolver cr, Uri tree, String path, String mime) {
        String docId = DocumentsContract.getTreeDocumentId(tree);
        java.util.ArrayList<String> segs = new java.util.ArrayList<>();
        if (path != null) {
            for (String seg : path.split("/")) {
                if (seg != null && !seg.isEmpty() && !".".equals(seg) && !"..".equals(seg)) {
                    segs.add(seg);
                }
            }
        }
        if (segs.isEmpty()) return null;
        String fileMime = mime != null && !mime.trim().isEmpty() ? mime : "text/markdown";
        for (int i = 0; i < segs.size(); i++) {
            String seg = segs.get(i);
            boolean last = i == segs.size() - 1;
            String next = findSafChildId(cr, tree, docId, seg, last);
            if (next == null) {
                try {
                    Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
                    String type = last ? fileMime : DocumentsContract.Document.MIME_TYPE_DIR;
                    Uri created = DocumentsContract.createDocument(cr, parent, type, seg);
                    if (created == null) return null;
                    next = DocumentsContract.getDocumentId(created);
                } catch (Exception e) {
                    return null;
                }
            }
            docId = next;
        }
        return docId;
    }

    private static String findSafChildId(
            ContentResolver cr,
            Uri tree,
            String parentDocId,
            String name,
            boolean wantFile
    ) {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentDocId);
        try (Cursor cursor = cr.query(
                children,
                new String[]{
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE
                },
                null, null, null)) {
            if (cursor == null) return null;
            while (cursor.moveToNext()) {
                String display = cursorText(cursor, DocumentsContract.Document.COLUMN_DISPLAY_NAME);
                String childMime = cursorText(cursor, DocumentsContract.Document.COLUMN_MIME_TYPE);
                boolean isDir = safMimeIsDirectory(childMime);
                if (!safNameMatches(name, display)) continue;
                if (wantFile ? isDir : !isDir) continue;
                return cursorText(cursor, DocumentsContract.Document.COLUMN_DOCUMENT_ID);
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    // ========================================================================
    // Native file operations for Explorer: mkdir, rename, copy/move, zip, multi-share
    // ========================================================================

    private static final class StorageLoc {
        final String root; // "sdcard" | "saf"
        final String tree; // SAF tree uri, or ""
        final String path; // normalized relative path, no leading slash

        StorageLoc(String root, String tree, String path) {
            this.root = root != null ? root : "sdcard";
            this.tree = tree != null ? tree : "";
            this.path = path != null ? path : "";
        }

        String name() {
            if (path.isEmpty()) return root;
            int cut = path.lastIndexOf('/');
            return cut >= 0 ? path.substring(cut + 1) : path;
        }
    }

    private static String normalizeRelPath(String raw) {
        if (raw == null) return "";
        StringBuilder out = new StringBuilder();
        for (String seg : raw.replace('\\', '/').split("/")) {
            if (seg == null || seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) continue;
            if (out.length() > 0) out.append('/');
            out.append(seg);
        }
        return out.toString();
    }

    private static String joinRelPath(String parent, String name) {
        String p = normalizeRelPath(parent);
        String n = name != null ? name.trim() : "";
        if (p.isEmpty()) return n;
        if (n.isEmpty()) return p;
        return p + "/" + n;
    }

    private StorageLoc locationFrom(JSObject obj) {
        if (obj == null) return null;
        String root = obj.getString("root", "sdcard");
        if (root == null || root.trim().isEmpty()) root = "sdcard";
        root = root.trim();
        if (!"saf".equals(root)) root = "sdcard";
        String path = obj.getString("path", "");
        if (path == null) path = "";
        String tree = "saf".equals(root) ? resolveSafTree(obj) : "";
        return new StorageLoc(root, tree, normalizeRelPath(path));
    }

    private File sdcardBaseFile(StorageLoc loc) {
        File base = Environment.getExternalStorageDirectory();
        if (base == null) return null;
        return resolveUnder(base, loc.path);
    }

    private static boolean insideBase(File base, File file) {
        if (base == null || file == null) return false;
        try {
            String rootPath = base.getCanonicalPath();
            String targetPath = file.getCanonicalPath();
            return targetPath.equals(rootPath) || targetPath.startsWith(rootPath + File.separator);
        } catch (Exception e) {
            return false;
        }
    }

    private static final class SafNode {
        final String docId;
        final String mime;
        final boolean dir;

        SafNode(String docId, String mime, boolean dir) {
            this.docId = docId;
            this.mime = mime != null ? mime : "";
            this.dir = dir;
        }
    }

    private SafNode safNode(ContentResolver cr, String treeUri, String path) {
        if (cr == null || treeUri == null || treeUri.isEmpty()) return null;
        try {
            Uri tree = Uri.parse(treeUri);
            String treeDocId = DocumentsContract.getTreeDocumentId(tree);
            String norm = normalizeRelPath(path);
            if (norm.isEmpty()) {
                return new SafNode(treeDocId, DocumentsContract.Document.MIME_TYPE_DIR, true);
            }
            String docId = treeDocId;
            String mime = DocumentsContract.Document.MIME_TYPE_DIR;
            boolean dir = true;
            String[] segs = norm.split("/");
            for (int i = 0; i < segs.length; i++) {
                String seg = segs[i];
                if (seg == null || seg.isEmpty()) continue;
                boolean last = true;
                for (int j = i + 1; j < segs.length; j++) {
                    if (segs[j] != null && !segs[j].isEmpty()) {
                        last = false;
                        break;
                    }
                }
                Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
                String nextId = null;
                String nextMime = "";
                boolean nextDir = false;
                try (Cursor c = cr.query(
                        children,
                        new String[]{
                                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                                DocumentsContract.Document.COLUMN_MIME_TYPE
                        },
                        null, null, null)) {
                    if (c == null) return null;
                    while (c.moveToNext()) {
                        String display = cursorText(c, DocumentsContract.Document.COLUMN_DISPLAY_NAME);
                        if (!safNameMatches(seg, display)) continue;
                        String childMime = cursorText(c, DocumentsContract.Document.COLUMN_MIME_TYPE);
                        boolean childDir = safMimeIsDirectory(childMime);
                        if (!last && !childDir) continue;
                        nextId = cursorText(c, DocumentsContract.Document.COLUMN_DOCUMENT_ID);
                        nextMime = childMime != null ? childMime : "";
                        nextDir = childDir;
                        break;
                    }
                }
                if (nextId == null || nextId.isEmpty()) return null;
                docId = nextId;
                mime = nextMime;
                dir = nextDir;
            }
            return new SafNode(docId, mime, dir);
        } catch (Exception e) {
            return null;
        }
    }

    private String locationKind(StorageLoc loc, ContentResolver cr) {
        if (loc == null) return "";
        if ("saf".equals(loc.root)) {
            SafNode node = safNode(cr, loc.tree, loc.path);
            if (node == null) return "";
            return node.dir ? "directory" : "file";
        }
        File base = Environment.getExternalStorageDirectory();
        File file = base != null ? resolveUnder(base, loc.path) : null;
        if (file == null || !file.exists()) return "";
        return file.isDirectory() ? "directory" : "file";
    }

    private String locationMime(StorageLoc loc, ContentResolver cr) {
        if (loc == null) return "application/octet-stream";
        if ("saf".equals(loc.root)) {
            SafNode node = safNode(cr, loc.tree, loc.path);
            if (node != null && !node.mime.isEmpty()
                    && !safMimeIsDirectory(node.mime)) {
                return node.mime;
            }
        }
        String mime = guessMime(loc.name());
        return mime != null && !mime.isEmpty() ? mime : "application/octet-stream";
    }

    private String ensureLocationDir(StorageLoc loc, ContentResolver cr) {
        if (loc == null) return "bad path";
        if ("saf".equals(loc.root)) {
            if (loc.tree.isEmpty()) return "No SAF tree mounted.";
            if (loc.path.isEmpty()) return null;
            Context ctx = plugin.getContext();
            if (ctx == null) return "no context";
            try {
                Uri tree = Uri.parse(loc.tree);
                return ensureSafDirDocumentId(ctx.getContentResolver(), tree, loc.path) != null
                        ? null
                        : "mkdir";
            } catch (Exception e) {
                return String.valueOf(e.getMessage());
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !isAllFilesGranted()) {
            return "all-files-required";
        }
        File base = Environment.getExternalStorageDirectory();
        if (base == null) return "no external storage";
        File dir = resolveUnder(base, loc.path);
        if (dir == null || !insideBase(base, dir)) return "bad path";
        if (dir.isDirectory()) return null;
        if (dir.exists()) return "exists-file";
        return dir.mkdirs() ? null : "mkdir";
    }

    private InputStream openLocationInput(StorageLoc loc, ContentResolver cr) {
        if (loc == null) return null;
        if ("saf".equals(loc.root)) {
            SafNode node = safNode(cr, loc.tree, loc.path);
            if (node == null || node.dir) return null;
            try {
                Uri tree = Uri.parse(loc.tree);
                Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, node.docId);
                return cr.openInputStream(doc);
            } catch (Exception e) {
                Log.w(TAG, "openLocationInput saf failed", e);
                return null;
            }
        }
        File base = Environment.getExternalStorageDirectory();
        File file = base != null ? resolveUnder(base, loc.path) : null;
        if (file == null || !file.isFile()) return null;
        try {
            return new FileInputStream(file);
        } catch (Exception e) {
            return null;
        }
    }

    private OutputStream openLocationOutput(StorageLoc loc, String mime) throws Exception {
        if ("saf".equals(loc.root)) {
            if (loc.tree.isEmpty()) throw new Exception("No SAF tree mounted.");
            if (loc.path.isEmpty()) throw new Exception("bad path");
            Context ctx = plugin.getContext();
            if (ctx == null) throw new Exception("no context");
            Uri tree = Uri.parse(loc.tree);
            ContentResolver cr = ctx.getContentResolver();
            String docId = ensureSafFileDocumentId(cr, tree, loc.path,
                    mime != null && !mime.isEmpty() ? mime : "application/octet-stream");
            if (docId == null) throw new Exception("create failed");
            Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
            OutputStream out = cr.openOutputStream(doc, "wt");
            if (out == null) out = cr.openOutputStream(doc, "w");
            if (out == null) throw new Exception("no stream");
            return out;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !isAllFilesGranted()) {
            throw new Exception("all-files-required");
        }
        File base = Environment.getExternalStorageDirectory();
        if (base == null) throw new Exception("no external storage");
        File file = resolveUnder(base, loc.path);
        if (file == null || !insideBase(base, file)) throw new Exception("bad path");
        File parent = file.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) throw new Exception("mkdir");
        return new FileOutputStream(file, false);
    }

    private static void copyStream(InputStream in, OutputStream out) throws Exception {
        byte[] buf = new byte[32 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    private List<StorageLoc> listLocationChildren(StorageLoc loc, ContentResolver cr) {
        List<StorageLoc> out = new ArrayList<>();
        if (loc == null) return out;
        if ("saf".equals(loc.root)) {
            SafNode node = safNode(cr, loc.tree, loc.path);
            if (node == null || !node.dir) return out;
            try {
                Uri tree = Uri.parse(loc.tree);
                Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, node.docId);
                try (Cursor c = cr.query(children, new String[] {
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME
                }, null, null, null)) {
                    if (c == null) return out;
                    while (c.moveToNext()) {
                        String display = cursorText(c, DocumentsContract.Document.COLUMN_DISPLAY_NAME);
                        if (display.isEmpty()) display = cursorText(c, DocumentsContract.Document.COLUMN_DOCUMENT_ID);
                        String name = safLeafName(display);
                        if (name.isEmpty()) continue;
                        out.add(new StorageLoc("saf", loc.tree, joinRelPath(loc.path, name)));
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "listLocationChildren saf failed", e);
            }
            return out;
        }
        File base = Environment.getExternalStorageDirectory();
        File dir = base != null ? resolveUnder(base, loc.path) : null;
        File[] kids = dir != null && dir.isDirectory() ? dir.listFiles() : null;
        if (kids != null) {
            for (File kid : kids) {
                if (kid == null) continue;
                String name = kid.getName();
                if (name == null || name.isEmpty()) continue;
                out.add(new StorageLoc("sdcard", "", joinRelPath(loc.path, name)));
            }
        }
        return out;
    }

    private String copyFileLocation(StorageLoc src, StorageLoc dst, ContentResolver cr) {
        Context ctx = plugin.getContext();
        if (ctx == null) return "no context";
        String mime = locationMime(src, cr);
        InputStream in = openLocationInput(src, cr);
        if (in == null) return "unreadable";
        OutputStream out = null;
        try {
            out = openLocationOutput(dst, mime);
            copyStream(in, out);
            out.flush();
            return null;
        } catch (Exception e) {
            String msg = e.getMessage();
            return msg != null && !msg.isEmpty() ? msg : "write failed";
        } finally {
            try { in.close(); } catch (Exception ignored) { /* ignore */ }
            if (out != null) try { out.close(); } catch (Exception ignored) { /* ignore */ }
        }
    }

    private String copyLocationRecursive(StorageLoc src, StorageLoc dst, ContentResolver cr, int depth) {
        if (depth > 64) return "too deep";
        String kind = locationKind(src, cr);
        if (kind.isEmpty()) return "not found";
        if ("file".equals(kind)) return copyFileLocation(src, dst, cr);
        String dirErr = ensureLocationDir(dst, cr);
        if (dirErr != null) return dirErr;
        for (StorageLoc child : listLocationChildren(src, cr)) {
            StorageLoc target = new StorageLoc(dst.root, dst.tree, joinRelPath(dst.path, child.name()));
            String err = copyLocationRecursive(child, target, cr, depth + 1);
            if (err != null) return err;
        }
        return null;
    }

    private boolean deleteLocationRecursive(StorageLoc loc, ContentResolver cr) {
        if (loc == null) return false;
        String kind = locationKind(loc, cr);
        if (kind.isEmpty()) return false;
        if ("saf".equals(loc.root)) {
            if (loc.path.isEmpty()) return false;
            try {
                Uri tree = Uri.parse(loc.tree);
                if (loc.path.equals(DocumentsContract.getTreeDocumentId(tree))) return false;
                if ("directory".equals(kind)) {
                    for (StorageLoc child : listLocationChildren(loc, cr)) {
                        if (!deleteLocationRecursive(child, cr)) return false;
                    }
                }
                SafNode node = safNode(cr, loc.tree, loc.path);
                if (node == null) return false;
                Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, node.docId);
                return DocumentsContract.deleteDocument(cr, doc);
            } catch (Exception e) {
                return false;
            }
        }
        File base = Environment.getExternalStorageDirectory();
        File file = base != null ? resolveUnder(base, loc.path) : null;
        if (file == null || !insideBase(base, file)) return false;
        try {
            if (file.getCanonicalPath().equals(base.getCanonicalPath())) return false;
        } catch (Exception e) {
            return false;
        }
        return deleteRecursive(file);
    }

    private static String parentRelPath(String path) {
        String p = normalizeRelPath(path);
        int cut = p.lastIndexOf('/');
        return cut > 0 ? p.substring(0, cut) : "";
    }

    private static String baseRelPath(String path) {
        String p = normalizeRelPath(path);
        int cut = p.lastIndexOf('/');
        return cut >= 0 ? p.substring(cut + 1) : p;
    }

    /** Create a directory (parents included) under /sdcard/ or a SAF mount. */
    JSObject mkdir(JSObject payload) {
        String channel = "storage:mkdir";
        StorageLoc loc = locationFrom(payload);
        if (loc == null || loc.path.isEmpty()) return fail(channel, "refused");
        if ("saf".equals(loc.root)) {
            if (loc.tree.isEmpty()) return fail(channel, "No SAF tree mounted.");
            Context ctx = plugin.getContext();
            if (ctx == null) return fail(channel, "no context");
            try {
                Uri tree = Uri.parse(loc.tree);
                String docId = ensureSafDirDocumentId(ctx.getContentResolver(), tree, loc.path);
                if (docId == null) return fail(channel, "mkdir failed");
                JSObject r = base(true, channel);
                JSObject echo = new JSObject();
                echo.put("created", true);
                echo.put("name", loc.name());
                echo.put("path", loc.path);
                r.put("echo", echo);
                return r;
            } catch (Exception e) {
                return fail(channel, String.valueOf(e.getMessage()));
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !isAllFilesGranted()) {
            return fail(channel, "all-files-required");
        }
        File base = Environment.getExternalStorageDirectory();
        if (base == null) return fail(channel, "no external storage");
        File dir = resolveUnder(base, loc.path);
        if (dir == null || !insideBase(base, dir)) return fail(channel, "bad path");
        boolean existed = dir.isDirectory();
        if (!existed && !dir.mkdirs()) return fail(channel, "mkdir failed");
        JSObject r = base(true, channel);
        JSObject echo = new JSObject();
        echo.put("created", !existed);
        echo.put("name", loc.name());
        echo.put("path", loc.path);
        r.put("echo", echo);
        return r;
    }

    /** Rename a file or folder in place; newName must be a single path segment. */
    JSObject rename(JSObject payload) {
        String channel = "storage:rename";
        StorageLoc loc = locationFrom(payload);
        String newName = payload != null ? payload.getString("newName", "") : "";
        if (newName == null) newName = "";
        newName = newName.trim();
        if (loc == null || loc.path.isEmpty()) return fail(channel, "refused");
        if (newName.isEmpty() || ".".equals(newName) || "..".equals(newName)
                || newName.contains("/") || newName.contains("\\")) {
            return fail(channel, "bad name");
        }
        if (loc.path.equals(newName)) {
            JSObject r = base(true, channel);
            JSObject echo = new JSObject();
            echo.put("renamed", true);
            echo.put("name", newName);
            r.put("echo", echo);
            return r;
        }
        if ("saf".equals(loc.root)) {
            if (loc.tree.isEmpty()) return fail(channel, "No SAF tree mounted.");
            Context ctx = plugin.getContext();
            if (ctx == null) return fail(channel, "no context");
            try {
                Uri tree = Uri.parse(loc.tree);
                ContentResolver cr = ctx.getContentResolver();
                SafNode node = safNode(cr, loc.tree, loc.path);
                if (node == null) return fail(channel, "not found");
                String treeDocId = DocumentsContract.getTreeDocumentId(tree);
                if (node.docId.equals(treeDocId)) return fail(channel, "refused");
                Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, node.docId);
                Uri renamed = DocumentsContract.renameDocument(cr, doc, newName);
                if (renamed == null) return fail(channel, "rename failed");
                JSObject r = base(true, channel);
                JSObject echo = new JSObject();
                echo.put("renamed", true);
                echo.put("name", newName);
                echo.put("uri", renamed.toString());
                r.put("echo", echo);
                return r;
            } catch (Exception e) {
                return fail(channel, String.valueOf(e.getMessage()));
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !isAllFilesGranted()) {
            return fail(channel, "all-files-required");
        }
        File base = Environment.getExternalStorageDirectory();
        if (base == null) return fail(channel, "no external storage");
        File src = resolveUnder(base, loc.path);
        if (src == null || !src.exists() || !insideBase(base, src)) return fail(channel, "not found");
        File dst = new File(src.getParentFile(), newName);
        if (!insideBase(base, dst)) return fail(channel, "bad path");
        if (dst.exists()) return fail(channel, "exists");
        if (!src.renameTo(dst)) return fail(channel, "rename failed");
        JSObject r = base(true, channel);
        JSObject echo = new JSObject();
        echo.put("renamed", true);
        echo.put("name", newName);
        echo.put("path", loc.path + " -> " + newName);
        r.put("echo", echo);
        return r;
    }

    private StorageLoc locFromFlat(JSObject payload, String prefix) {
        if (payload == null) return null;
        String root = payload.getString(prefix + "Root", "sdcard");
        if (root == null || root.trim().isEmpty()) root = "sdcard";
        root = root.trim();
        if (!"saf".equals(root)) root = "sdcard";
        String path = payload.getString(prefix + "Path", "");
        if (path == null) path = "";
        JSObject meta = new JSObject();
        meta.put("root", root);
        meta.put("path", path);
        meta.put("mountId", payload.getString(prefix + "MountId", ""));
        meta.put("tree", payload.getString(prefix + "Tree", ""));
        return locationFrom(meta);
    }

    JSObject copy(JSObject payload) {
        return copyOrMove("storage:copy", payload, false);
    }

    JSObject move(JSObject payload) {
        return copyOrMove("storage:move", payload, true);
    }

    private JSObject copyOrMove(String channel, JSObject payload, boolean move) {
        Context ctx = plugin.getContext();
        if (ctx == null) return fail(channel, "no context");
        StorageLoc from = locFromFlat(payload, "from");
        StorageLoc to = locFromFlat(payload, "to");
        if (from == null || to == null || from.path.isEmpty() || to.path.isEmpty()) {
            return fail(channel, "bad path");
        }
        if (from.root.equals(to.root) && from.tree.equals(to.tree) && from.path.equals(to.path)) {
            return fail(channel, "same path");
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !isAllFilesGranted()
                && ("sdcard".equals(from.root) || "sdcard".equals(to.root))) {
            return fail(channel, "all-files-required");
        }
        // Refuse copying/moving a directory into itself.
        if (from.root.equals(to.root) && from.tree.equals(to.tree)) {
            String fk = locationKind(from, ctx.getContentResolver());
            if ("directory".equals(fk) && to.path.startsWith(from.path + "/")) {
                return fail(channel, "invalid destination");
            }
        }
        String srcKind = locationKind(from, ctx.getContentResolver());
        if (srcKind.isEmpty()) return fail(channel, "not found");
        // Same-parent rename fast path (move only — copy must duplicate bytes).
        if (move && from.root.equals(to.root) && from.tree.equals(to.tree)
                && parentRelPath(from.path).equals(parentRelPath(to.path))) {
            String newName = baseRelPath(to.path);
            JSObject renamePayload = new JSObject();
            renamePayload.put("root", from.root);
            renamePayload.put("path", from.path);
            renamePayload.put("newName", newName);
            if (!from.tree.isEmpty()) renamePayload.put("tree", from.tree);
            JSObject renamed = rename(renamePayload);
            boolean ok = false;
            try {
                ok = renamed.getBoolean("ok", false);
            } catch (Exception ignored) {
                /* fall through */
            }
            if (ok) {
                JSObject r = base(true, channel);
                JSObject echo = new JSObject();
                echo.put(move ? "moved" : "copied", true);
                echo.put("path", to.path);
                r.put("echo", echo);
                return r;
            }
            if (!move) {
                // overwrite copy path continues below; move rename failure continues via copy+delete
            }
        }
        String err = copyLocationRecursive(from, to, ctx.getContentResolver(), 0);
        if (err != null) {
            if ("exists".equals(err)) return fail(channel, "exists");
            return fail(channel, err);
        }
        if (move) {
            if (!deleteLocationRecursive(from, ctx.getContentResolver())) {
                return fail(channel, "delete failed");
            }
        }
        JSObject r = base(true, channel);
        JSObject echo = new JSObject();
        echo.put(move ? "moved" : "copied", true);
        echo.put("path", to.path);
        r.put("echo", echo);
        return r;
    }

    private static String uniqueZipName(String name, java.util.Set<String> used) {
        String candidate = name;
        String stem;
        String ext;
        if (name.endsWith("/")) {
            stem = name.substring(0, name.length() - 1);
            ext = "/";
        } else {
            int dot = name.lastIndexOf('.');
            stem = dot > 0 ? name.substring(0, dot) : name;
            ext = dot > 0 ? name.substring(dot) : "";
        }
        int n = 2;
        while (used.contains(candidate)) {
            candidate = stem + "-" + n + ext;
            n++;
        }
        used.add(candidate);
        return candidate;
    }

    private int addLocationToZip(
            ZipOutputStream zos,
            StorageLoc loc,
            String entryName,
            ContentResolver cr,
            java.util.Set<String> used,
            int depth
    ) throws Exception {
        if (depth > 64) return 0;
        String kind = locationKind(loc, cr);
        if (kind.isEmpty()) return 0;
        String name = entryName.replace('\\', '/');
        while (name.startsWith("/")) name = name.substring(1);
        if (name.isEmpty()) return 0;
        int count = 0;
        if ("directory".equals(kind)) {
            String dirEntry = name.endsWith("/") ? name : name + "/";
            dirEntry = uniqueZipName(dirEntry, used);
            zos.putNextEntry(new ZipEntry(dirEntry));
            zos.closeEntry();
            for (StorageLoc child : listLocationChildren(loc, cr)) {
                count += addLocationToZip(zos, child, dirEntry + child.name(), cr, used, depth + 1);
            }
            return count;
        }
        String fileEntry = uniqueZipName(name, used);
        ZipEntry entry = new ZipEntry(fileEntry);
        zos.putNextEntry(entry);
        InputStream in = openLocationInput(loc, cr);
        if (in == null) {
            zos.closeEntry();
            return 0;
        }
        try {
            byte[] buf = new byte[32 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) zos.write(buf, 0, n);
        } finally {
            try { in.close(); } catch (Exception ignored) { /* ignore */ }
        }
        zos.closeEntry();
        return 1;
    }

    /** Zip selected /sdcard/ /saf/ paths into destPath (same mount or another). */
    JSObject zip(JSObject payload) {
        String channel = "storage:zip";
        Context ctx = plugin.getContext();
        if (ctx == null) return fail(channel, "no context");
        StorageLoc dest = locFromFlat(payload, "dest");
        if (dest == null || dest.path.isEmpty()) return fail(channel, "bad destination");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !isAllFilesGranted()
                && "sdcard".equals(dest.root)) {
            return fail(channel, "all-files-required");
        }
        if ("saf".equals(dest.root) && dest.tree.isEmpty()) {
            return fail(channel, "No SAF tree mounted.");
        }
        JSONArray items = null;
        try {
            items = payload.getJSONArray("items");
        } catch (Exception ignored) {
            items = null;
        }
        if (items == null || items.length() == 0) return fail(channel, "no items");
        ContentResolver cr = ctx.getContentResolver();
        List<StorageLoc> sources = new ArrayList<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject row = items.optJSONObject(i);
            if (row == null) continue;
            JSObject obj = new JSObject();
            try {
                if (row.has("root")) obj.put("root", row.optString("root", "sdcard"));
                if (row.has("path")) obj.put("path", row.optString("path", ""));
                if (row.has("mountId")) obj.put("mountId", row.optString("mountId", ""));
                if (row.has("tree")) obj.put("tree", row.optString("tree", ""));
            } catch (Exception ignored) { /* skip */ }
            StorageLoc loc = locationFrom(obj);
            if (loc == null || loc.path.isEmpty()) continue;
            if (buildSdcardCheckNeeded(loc) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                    && !isAllFilesGranted()) {
                return fail(channel, "all-files-required");
            }
            if (locationKind(loc, cr).isEmpty()) return fail(channel, "not found: " + loc.path);
            sources.add(loc);
        }
        if (sources.isEmpty()) return fail(channel, "no items");
        OutputStream out = null;
        ZipOutputStream zos = null;
        try {
            out = openLocationOutput(dest, "application/zip");
            zos = new ZipOutputStream(out);
            java.util.Set<String> used = new java.util.HashSet<>();
            int entries = 0;
            for (StorageLoc src : sources) {
                String entryName = src.name();
                entries += addLocationToZip(zos, src, entryName, cr, used, 0);
            }
            zos.finish();
            zos.flush();
            JSObject r = base(true, channel);
            JSObject echo = new JSObject();
            echo.put("written", true);
            echo.put("ok", true);
            echo.put("path", dest.path);
            echo.put("name", dest.name());
            echo.put("entries", entries);
            r.put("echo", echo);
            return r;
        } catch (Exception e) {
            Log.w(TAG, "zip failed", e);
            String msg = e.getMessage();
            return fail(channel, msg != null && !msg.isEmpty() ? msg : "zip failed");
        } finally {
            if (zos != null) try { zos.close(); } catch (Exception ignored) { /* ignore */ }
            else if (out != null) try { out.close(); } catch (Exception ignored) { /* ignore */ }
        }
    }

    private boolean buildSdcardCheckNeeded(StorageLoc loc) {
        return loc != null && "sdcard".equals(loc.root);
    }

    private String locationUriForShare(StorageLoc loc, ContentResolver cr, Context ctx) {
        if (loc == null || ctx == null) return "";
        if ("saf".equals(loc.root)) {
            SafNode node = safNode(cr, loc.tree, loc.path);
            if (node == null) return "";
            try {
                Uri tree = Uri.parse(loc.tree);
                Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, node.docId);
                return doc.toString();
            } catch (Exception e) {
                return "";
            }
        }
        File base = Environment.getExternalStorageDirectory();
        File file = base != null ? resolveUnder(base, loc.path) : null;
        if (file == null || !file.isFile()) return "";
        Uri share = shareableFileUri(ctx, file);
        return share != null ? share.toString() : "";
    }

    private void collectShareUris(StorageLoc loc, ContentResolver cr, Context ctx, List<String> uris, int depth) {
        if (loc == null || uris.size() >= 80 || depth > 2) return;
        String kind = locationKind(loc, cr);
        if (kind.isEmpty()) return;
        if ("directory".equals(kind)) {
            for (StorageLoc child : listLocationChildren(loc, cr)) {
                if (uris.size() >= 80) return;
                collectShareUris(child, cr, ctx, uris, depth + 1);
            }
            return;
        }
        String uri = locationUriForShare(loc, cr, ctx);
        if (!uri.isEmpty()) uris.add(uri);
    }

    /** ACTION_SEND_MULTIPLE for selected files across /sdcard/ and SAF mounts. */
    JSObject shareMany(JSObject payload) {
        String channel = "storage:share-many";
        Context ctx = plugin.getContext();
        if (ctx == null) return fail(channel, "no context");
        String title = payload != null ? payload.getString("title", "Share") : "Share";
        if (title == null || title.trim().isEmpty()) title = "Share";
        String packageName = payload != null ? payload.getString("packageName", "") : "";
        if (packageName == null) packageName = "";
        JSONArray items = null;
        try {
            items = payload.getJSONArray("items");
        } catch (Exception ignored) {
            items = null;
        }
        if (items == null || items.length() == 0) return fail(channel, "no items");
        ContentResolver cr = ctx.getContentResolver();
        List<String> uris = new ArrayList<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject row = items.optJSONObject(i);
            if (row == null) continue;
            JSObject obj = new JSObject();
            try {
                if (row.has("root")) obj.put("root", row.optString("root", "sdcard"));
                if (row.has("path")) obj.put("path", row.optString("path", ""));
                if (row.has("mountId")) obj.put("mountId", row.optString("mountId", ""));
                if (row.has("tree")) obj.put("tree", row.optString("tree", ""));
            } catch (Exception ignored) { /* skip */ }
            StorageLoc loc = locationFrom(obj);
            collectShareUris(loc, cr, ctx, uris, 0);
        }
        if (uris.isEmpty()) return fail(channel, "empty selection");
        boolean chooser = packageName.trim().isEmpty();
        JSObject sent = LauncherCoordinator.sendManyToPackage(
                ctx, uris, title, packageName.trim(), chooser);
        try {
            if (sent != null && sent.getBoolean("ok", false)) return sent;
        } catch (Exception ignored) {
            /* fall through */
        }
        return fail(channel, "share failed");
    }

    /** SAF directory create (parents included). */
    private static String ensureSafDirDocumentId(ContentResolver cr, Uri tree, String path) {
        String docId = DocumentsContract.getTreeDocumentId(tree);
        java.util.ArrayList<String> segs = new java.util.ArrayList<>();
        if (path != null) {
            for (String seg : path.split("/")) {
                if (seg != null && !seg.isEmpty() && !".".equals(seg) && !"..".equals(seg)) {
                    segs.add(seg);
                }
            }
        }
        if (segs.isEmpty()) return docId;
        for (String seg : segs) {
            String next = findSafChildId(cr, tree, docId, seg, false);
            if (next == null) {
                try {
                    Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
                    Uri created = DocumentsContract.createDocument(
                            cr, parent, DocumentsContract.Document.MIME_TYPE_DIR, seg);
                    if (created == null) return null;
                    next = DocumentsContract.getDocumentId(created);
                } catch (Exception e) {
                    return null;
                }
            }
            docId = next;
        }
        return docId;
    }

    private static File resolveUnder(File root, String path) {
        File dir = root;
        if (path == null) return dir;
        for (String seg : path.split("/")) {
            if (seg == null || seg.isEmpty() || ".".equals(seg)) continue;
            if ("..".equals(seg)) continue;
            try {
                seg = java.net.URLDecoder.decode(seg, "UTF-8");
            } catch (Exception ignored) {
                /* keep raw segment */
            }
            dir = new File(dir, seg);
        }
        return dir;
    }

    static JSObject fail(String channel, String error) {
        JSObject r = base(false, channel);
        JSObject echo = new JSObject();
        echo.put("error", error);
        r.put("echo", echo);
        return r;
    }

    static JSObject base(boolean ok, String channel) {
        JSObject r = new JSObject();
        r.put("ok", ok);
        r.put("channel", channel);
        r.put("echo", new JSObject());
        return r;
    }
}
