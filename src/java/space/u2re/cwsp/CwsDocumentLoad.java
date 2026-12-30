/*
 * Filename: CwsDocumentLoad.java
 * FullPath: apps/CWSP-shell/src/java/space/u2re/cwsp/CwsDocumentLoad.java
 * FIND:document-load
 * Change date and time: 17.40.00_09.09.2026
 * Reason: document:load always reads stash UTF-8; MIME must not hide the body.
 */
package space.u2re.cwsp;

import android.content.Context;
import android.net.Uri;

import com.getcapacitor.JSObject;

/**
 * Canonical CWSP-document open on Android.
 * INVARIANT: echo always has {@code content}/{@code text} or {@code error} — never a data: URL.
 */
final class CwsDocumentLoad {
    private CwsDocumentLoad() {}

    static JSObject load(Context ctx, CwsStorageHost storage, JSObject payload) {
        boolean pending = bool(payload, "pending");
        String uri = str(payload, "uri");
        if (uri.isEmpty()) uri = str(payload, "url");
        String path = str(payload, "path");
        if (path.isEmpty()) path = str(payload, "virtualPath");
        long offset = payload != null ? payload.optLong("offset", 0L) : 0L;
        long length = payload != null ? payload.optLong("length", 0L) : 0L;

        if (pending || (uri.isEmpty() && path.isEmpty())) {
            /* App Links are routes, not documents — leave the stash for JS routing. */
            if (MainActivity.isAppLinkPayload(LauncherCoordinator.peekPendingShare(ctx))) {
                return fail("app-link", "", "");
            }
            JSObject share = LauncherCoordinator.consumePendingShare(ctx);
            JSObject echo = echoOf(share);
            if (length > 0L) {
                byte[] rangeStash = LauncherCoordinator.pendingShareBytes(ctx);
                if (rangeStash != null && rangeStash.length > 0) {
                    if (echo == null) echo = new JSObject();
                    String mime = first(echo, "mime", "name");
                    String name = str(echo, "name");
                    if (name.isEmpty()) name = str(echo, "title");
                    int start = (int) Math.max(0L, Math.min((long) rangeStash.length, offset));
                    int end = (int) Math.max((long) start, Math.min((long) rangeStash.length, start + Math.min(length, 1024L * 1024L)));
                    byte[] slice = java.util.Arrays.copyOfRange(rangeStash, start, end);
                    echo.put("chunk", true);
                    echo.put("offset", (long) start);
                    echo.put("bytes", slice.length);
                    echo.put("hex", CwsStorageHost.encodeCompactHex(slice));
                    echo.put("size", (long) rangeStash.length);
                    echo.put("name", name.isEmpty() ? "shared.txt" : name);
                    echo.put("mime", mime == null || mime.isEmpty() ? "application/octet-stream" : mime);
                    return ok(echo);
                }
            }
            if (hasBody(echo)) return ok(echo);
            byte[] stash = LauncherCoordinator.pendingShareBytes(ctx);
            if (stash != null && stash.length > 0) {
                if (echo == null) echo = new JSObject();
                String mime = first(echo, "mime", "name");
                String name = str(echo, "name");
                if (name.isEmpty()) name = str(echo, "title");
                boolean text = LauncherCoordinator.isTextShare(mime, name, first(echo, "url", "uri"))
                        && !LauncherCoordinator.looksCompressedBytes(stash);
                if (text && stash.length > 64 * 1024) {
                    echo.put("chunked", true);
                    echo.put("size", (long) stash.length);
                    echo.put("name", name.isEmpty() ? "shared.txt" : name);
                    echo.put("mime", mime == null || mime.isEmpty() ? "text/plain" : mime);
                    return ok(echo);
                }
                if (text) {
                    echo.put("content", new String(stash, java.nio.charset.StandardCharsets.UTF_8));
                } else if (stash.length <= CwsStorageHost.MAX_HEX_ECHO_BYTES) {
                    echo.put("hex", CwsStorageHost.encodeCompactHex(stash));
                    echo.put("binary", true);
                    echo.put("error", "binary");
                } else {
                    echo.put("binary", true);
                    echo.put("error", "too large");
                }
                return ok(echo);
            }
            if (uri.isEmpty()) uri = first(echo, "url", "uri");
            if (path.isEmpty()) path = first(echo, "virtualPath", "path");
        }

        if (pending && uri.isEmpty() && path.isEmpty()) return fail("no-pending", "", "");

        String lastError = "";
        if (!uri.isEmpty() && (uri.startsWith("content:") || uri.startsWith("file:"))) {
            JSObject range = payloadOf("uri", uri);
            range.put("offset", offset);
            range.put("length", length);
            JSObject got = storage.readUri(range);
            if (hasBody(echoOf(got))) return ok(echoOf(got));
            String err = errorOf(got);
            if (!err.isEmpty()) lastError = err;
            String mapped = CwsStorageHost.uriToSdcardVirtualFile(Uri.parse(uri));
            if (mapped != null && !mapped.isEmpty()) path = mapped;
        }

        if (path != null && path.endsWith("/")) {
            return fail("is-directory", uri, path);
        }

        if (!path.isEmpty()) {
            JSObject got = readVirtual(storage, path, offset, length);
            if (hasBody(echoOf(got))) return ok(echoOf(got));
            String err = errorOf(got);
            if (!err.isEmpty()) lastError = err;
        }

        return fail(lastError.isEmpty() ? "unreadable" : lastError, uri, path);
    }

    private static String errorOf(JSObject result) {
        JSObject echo = echoOf(result);
        if (echo == null) return "";
        return str(echo, "error");
    }

    private static JSObject readVirtual(CwsStorageHost storage, String raw, long offset, long length) {
        String path = raw != null ? raw.trim() : "";
        String root = "sdcard";
        String rel = path;
        String mountId = "";
        if (path.startsWith("/saf-mounts/")) {
            root = "saf";
            String rest = path.substring("/saf-mounts/".length());
            int cut = rest.indexOf('/');
            if (cut >= 0) {
                mountId = rest.substring(0, cut);
                rel = rest.substring(cut);
            } else {
                mountId = rest;
                rel = "/";
            }
        } else if (path.equals("/saf-mounts")) {
            root = "saf";
            rel = "/";
        } else if (path.equals("/saf") || path.startsWith("/saf/")) {
            root = "saf";
            rel = path.length() <= 5 ? "/" : path.substring(5);
        } else if (path.equals("/sdcard") || path.startsWith("/sdcard/")) {
            rel = path.length() <= 8 ? "/" : path.substring(8);
        }
        if (rel.isEmpty()) rel = "/";
        JSObject pl = new JSObject();
        pl.put("root", root);
        pl.put("path", rel);
        if (!mountId.isEmpty()) pl.put("mountId", mountId);
        if (offset > 0L) pl.put("offset", offset);
        if (length > 0L) pl.put("length", length);
        return storage.read(pl);
    }

    private static JSObject ok(JSObject echo) {
        JSObject r = new JSObject();
        r.put("ok", true);
        r.put("channel", "document:load");
        if (echo != null) {
            r.put("echo", echo);
            /*
             * INVARIANT: never duplicate large content/text/hex at top level. JS capacitorInvoke
             * merges echo into its result; duplicating here doubled bridge payloads and broke
             * ~300KB files on Android WebView.
             */
            String uri = first(echo, "uri", "url");
            if (!uri.isEmpty()) {
                r.put("uri", uri);
                r.put("url", uri);
            }
            String path = first(echo, "virtualPath", "path");
            if (!path.isEmpty()) {
                r.put("virtualPath", path);
                r.put("path", path);
            }
            String name = str(echo, "name");
            if (name.isEmpty()) name = str(echo, "title");
            if (!name.isEmpty()) r.put("name", name);
            String mime = str(echo, "mime");
            if (!mime.isEmpty()) r.put("mime", mime);
            for (String key : new String[] { "chunked", "chunk", "size", "offset", "bytes", "binary", "stashedAt" }) {
                try {
                    if (echo.has(key)) r.put(key, echo.get(key));
                } catch (Exception ignored) {
                    /* optional */
                }
            }
        }
        return r;
    }

    private static JSObject fail(String error) {
        return fail(error, "", "");
    }

    private static JSObject fail(String error, String uri, String path) {
        JSObject r = new JSObject();
        r.put("ok", false);
        r.put("channel", "document:load");
        JSObject echo = new JSObject();
        echo.put("error", error);
        if (uri != null && !uri.isEmpty()) {
            echo.put("uri", uri);
            echo.put("url", uri);
        }
        if (path != null && !path.isEmpty()) {
            echo.put("path", path);
            echo.put("virtualPath", path);
        }
        r.put("echo", echo);
        r.put("error", error);
        return r;
    }

    private static JSObject echoOf(JSObject r) {
        if (r == null) return null;
        try {
            JSObject echo = r.getJSObject("echo");
            return echo != null ? echo : r;
        } catch (Exception e) {
            return r;
        }
    }

    private static boolean hasBody(JSObject echo) {
        if (echo == null) return false;
        try {
            if (echo.optBoolean("chunked", false) || echo.optBoolean("chunk", false)) return true;
        } catch (Exception ignored) {
            /* optional */
        }
        String content = first(echo, "content", "text");
        if (content != null && !content.isEmpty()) return true;
        /* WHY: zero-byte / whitespace-only text files have an explicit empty content field. */
        try {
            if ((echo.has("content") || echo.has("text")) && str(echo, "error").isEmpty()) return true;
        } catch (Exception ignored) {
            /* optional */
        }
        String hex = str(echo, "hex");
        return hex != null && !hex.isEmpty();
    }

    private static JSObject payloadOf(String key, String value) {
        JSObject pl = new JSObject();
        pl.put(key, value);
        return pl;
    }

    private static String first(JSObject obj, String a, String b) {
        String v = str(obj, a);
        return !v.isEmpty() ? v : str(obj, b);
    }

    private static String str(JSObject obj, String key) {
        if (obj == null || key == null) return "";
        try {
            String v = obj.getString(key, "");
            return v != null ? v.trim() : "";
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean bool(JSObject obj, String key) {
        if (obj == null) return false;
        try {
            return obj.getBool(key);
        } catch (Exception e) {
            try {
                return "true".equalsIgnoreCase(obj.getString(key, ""));
            } catch (Exception e2) {
                return false;
            }
        }
    }
}
