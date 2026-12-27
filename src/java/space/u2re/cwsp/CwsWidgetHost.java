/*
 * Filename: CwsWidgetHost.java
 * FullPath: apps/CWSP-shell/src/java/space/u2re/cwsp/CwsWidgetHost.java
 * Change date and time: 16.15.00_21.08.2026
 * Reason: Host Android AppWidgets on the Capacitor Speed Dial (Smart Launcher-style).
 */
package space.u2re.cwsp;

import android.app.Activity;
import android.appwidget.AppWidgetHost;
import android.appwidget.AppWidgetHostView;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.widget.FrameLayout;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;

import java.io.ByteArrayOutputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * AppWidgetHost overlay on the Capacitor WebView parent.
 * Touches outside hosted widgets fall through to the WebView.
 *
 * INVARIANT: Capacitor plugin invokes arrive on the CapacitorPlugins thread;
 * every AppWidget/view operation runs synchronously on the Android main thread.
 */
public final class CwsWidgetHost {
    private static final String TAG = "CwsWidgetHost";
    private static final int HOST_ID = 0x43575350; // CWSP
    static final int REQ_BIND = 0x4357;
    static final int REQ_CONFIGURE = 0x4358;

    private static CwsWidgetHost instance;

    static boolean dispatchActivityResult(int requestCode, int resultCode, Intent data) {
        if (instance == null) return false;
        if (requestCode != REQ_BIND && requestCode != REQ_CONFIGURE) return false;
        instance.onActivityResult(requestCode, resultCode, data);
        return true;
    }

    private final Plugin plugin;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private AppWidgetHost host;
    private AppWidgetManager manager;
    private PassThroughFrame overlay;
    private final Map<Integer, AppWidgetHostView> views = new HashMap<>();
    private final Map<Integer, Boolean> interactiveById = new HashMap<>();
    private PluginCall pendingCall;
    private int pendingWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID;
    private String pendingProvider = "";

    CwsWidgetHost(Plugin plugin) {
        this.plugin = plugin;
        instance = this;
    }

    private JSObject runOnMainSync(Callable<JSObject> task, String channel) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                return task.call();
            } catch (Exception e) {
                Log.w(TAG, "main task failed", e);
                return fail(channel, e.getMessage());
            }
        }
        final AtomicReference<JSObject> result = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        mainHandler.post(() -> {
            try {
                result.set(task.call());
            } catch (Exception e) {
                Log.w(TAG, "main task failed", e);
                result.set(fail(channel, e.getMessage()));
            } finally {
                latch.countDown();
            }
        });
        try {
            if (!latch.await(3, TimeUnit.SECONDS)) {
                Log.w(TAG, "main task timeout: " + channel);
                return fail(channel, "main thread timeout");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fail(channel, "interrupted");
        }
        JSObject out = result.get();
        return out != null ? out : fail(channel, "no result");
    }

    private void runOnMain(Runnable task) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                task.run();
            } catch (Exception e) {
                Log.w(TAG, "main runnable failed", e);
            }
            return;
        }
        mainHandler.post(() -> {
            try {
                task.run();
            } catch (Exception e) {
                Log.w(TAG, "main runnable failed", e);
            }
        });
    }

    void startListening() {
        runOnMain(this::startListeningOnMain);
    }

    private void startListeningOnMain() {
        Activity activity = plugin.getActivity();
        if (activity == null) return;
        ensureHost(activity);
        try {
            host.startListening();
        } catch (Exception e) {
            Log.w(TAG, "startListening failed", e);
        }
        ensureOverlay(activity);
        ensureViewsInOverlay();
    }

    void stopListening() {
        runOnMain(this::stopListeningOnMain);
    }

    private void stopListeningOnMain() {
        if (host == null) return;
        try {
            host.stopListening();
        } catch (Exception e) {
            Log.w(TAG, "stopListening failed", e);
        }
    }

    void destroy() {
        runOnMain(this::destroyOnMain);
    }

    private void destroyOnMain() {
        stopListeningOnMain();
        detachAll();
        if (overlay != null) {
            android.view.ViewParent parent = overlay.getParent();
            if (parent instanceof ViewGroup) ((ViewGroup) parent).removeView(overlay);
            overlay = null;
        }
        /* WHY: do not deleteHost() — AppWidget ids must survive activity recreate. */
    }

    JSObject list(String query) {
        return runOnMainSync(() -> listOnMain(query), "widget:list");
    }

    private JSObject listOnMain(String query) {
        JSObject r = base(true, "widget:list");
        JSArray widgets = new JSArray();
        Context ctx = plugin.getContext();
        if (ctx == null || manager == null) {
            ensureHost(plugin.getActivity());
        }
        if (manager == null) {
            r.put("ok", false);
            return r;
        }
        String q = query != null ? query.trim().toLowerCase(Locale.US) : "";
        try {
            List<AppWidgetProviderInfo> infos = manager.getInstalledProviders();
            for (AppWidgetProviderInfo info : infos) {
                if (info == null || info.provider == null) continue;
                JSObject row = providerToJson(ctx, info, false);
                if (row == null) continue;
                if (!q.isEmpty()) {
                    String hay = (row.getString("label", "") + " " + row.getString("provider", ""))
                            .toLowerCase(Locale.US);
                    if (!hay.contains(q)) continue;
                }
                widgets.put(row);
            }
        } catch (Exception e) {
            Log.w(TAG, "list failed", e);
        }
        JSObject echo = r.getJSObject("echo");
        if (echo == null) echo = new JSObject();
        echo.put("widgets", widgets);
        r.put("echo", echo);
        r.put("widgets", widgets);
        return r;
    }

    JSObject preview(String provider) {
        return runOnMainSync(() -> previewOnMain(provider), "widget:preview");
    }

    private JSObject previewOnMain(String provider) {
        JSObject r = base(true, "widget:preview");
        Context ctx = plugin.getContext();
        AppWidgetProviderInfo info = resolveInfo(provider);
        if (ctx == null || info == null) {
            r.put("ok", false);
            return r;
        }
        String dataUrl = previewDataUrl(ctx, info, 192);
        JSObject echo = r.getJSObject("echo");
        if (echo == null) echo = new JSObject();
        echo.put("preview", dataUrl != null ? dataUrl : "");
        echo.put("provider", flatten(info.provider));
        r.put("echo", echo);
        return r;
    }

    /** Async bind + optional configure. Caller must not resolve the PluginCall. */
    void bind(PluginCall call, String provider) {
        runOnMain(() -> bindOnMain(call, provider));
    }

    private void bindOnMain(PluginCall call, String provider) {
        Activity activity = plugin.getActivity();
        ensureHost(activity);
        if (activity == null || host == null || manager == null) {
            call.resolve(fail("widget:bind", "no activity"));
            return;
        }
        try {
            host.startListening();
        } catch (Exception e) {
            Log.w(TAG, "startListening before bind failed", e);
        }
        ComponentName cn = parseProvider(provider);
        if (cn == null) {
            call.resolve(fail("widget:bind", "bad provider"));
            return;
        }
        int widgetId = host.allocateAppWidgetId();
        boolean bound = false;
        try {
            bound = manager.bindAppWidgetIdIfAllowed(widgetId, cn);
        } catch (Exception e) {
            Log.w(TAG, "bindAppWidgetIdIfAllowed failed", e);
        }
        pendingCall = call;
        pendingWidgetId = widgetId;
        pendingProvider = flatten(cn);
        if (!bound) {
            Intent intent = new Intent(AppWidgetManager.ACTION_APPWIDGET_BIND);
            intent.putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId);
            intent.putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, cn);
            try {
                activity.startActivityForResult(intent, REQ_BIND);
                return;
            } catch (Exception e) {
                Log.w(TAG, "ACTION_APPWIDGET_BIND failed", e);
                host.deleteAppWidgetId(widgetId);
                pendingCall = null;
                call.resolve(fail("widget:bind", "bind intent failed"));
                return;
            }
        }
        continueAfterBind(activity);
    }

    void onActivityResult(int requestCode, int resultCode, Intent data) {
        runOnMain(() -> onActivityResultOnMain(requestCode, resultCode, data));
    }

    private void onActivityResultOnMain(int requestCode, int resultCode, Intent data) {
        Activity activity = plugin.getActivity();
        if (pendingCall == null) return;
        if (requestCode == REQ_BIND) {
            if (resultCode != Activity.RESULT_OK) {
                abortPending("bind cancelled");
                return;
            }
            continueAfterBind(activity);
            return;
        }
        if (requestCode == REQ_CONFIGURE) {
            if (resultCode != Activity.RESULT_OK) {
                abortPending("configure cancelled");
                return;
            }
            resolvePendingBound();
        }
    }

    JSObject attach(JSObject payload) {
        return runOnMainSync(() -> attachOnMain(payload), "widget:attach");
    }

    private JSObject attachOnMain(JSObject payload) {
        Activity activity = plugin.getActivity();
        ensureHost(activity);
        ensureOverlay(activity);
        JSObject r = base(true, "widget:attach");
        if (activity == null || overlay == null || host == null || manager == null) {
            r.put("ok", false);
            return r;
        }
        int widgetId = payload != null ? payload.getInteger("widgetId", 0) : 0;
        if (widgetId <= 0) {
            r.put("ok", false);
            return r;
        }
        AppWidgetProviderInfo info = manager.getAppWidgetInfo(widgetId);
        if (info == null) {
            r.put("ok", false);
            JSObject echo = new JSObject();
            echo.put("error", "missing widget " + widgetId);
            r.put("echo", echo);
            return r;
        }
        int[] box = cssBoxToOverlayPx(payload);
        boolean visible = jsBool(payload, "visible", true);
        boolean interactive = jsBool(payload, "interactive", true);
        AppWidgetHostView view = views.get(widgetId);
        if (view == null) {
            Context viewContext = widgetViewContext(activity);
            view = host.createView(viewContext, widgetId, info);
            if (view == null) {
                r.put("ok", false);
                return r;
            }
            view.setTag(widgetId);
            views.put(widgetId, view);
        }
        if (view.getParent() != overlay) {
            android.view.ViewParent oldParent = view.getParent();
            if (oldParent instanceof ViewGroup) {
                try {
                    ((ViewGroup) oldParent).removeView(view);
                } catch (Exception ignored) {
                    /* already detached */
                }
            }
            overlay.addView(view);
        }
        applyBox(view, box[0], box[1], box[2], box[3], visible, interactive);
        notifyWidgetSize(view, box[2], box[3]);
        JSObject echo = new JSObject();
        echo.put("widgetId", widgetId);
        r.put("echo", echo);
        return r;
    }

    JSObject layout(JSObject payload) {
        return runOnMainSync(() -> layoutOnMain(payload), "widget:layout");
    }

    private JSObject layoutOnMain(JSObject payload) {
        JSObject r = base(true, "widget:layout");
        int widgetId = payload != null ? payload.getInteger("widgetId", 0) : 0;
        AppWidgetHostView view = views.get(widgetId);
        if (view == null) {
            r.put("ok", false);
            return r;
        }
        int[] box = cssBoxToOverlayPx(payload);
        boolean visible = jsBool(payload, "visible", true);
        boolean interactive = jsBool(payload, "interactive", true);
        applyBox(view, box[0], box[1], box[2], box[3], visible, interactive);
        notifyWidgetSize(view, box[2], box[3]);
        return r;
    }

    JSObject detach(int widgetId) {
        return runOnMainSync(() -> detachOnMain(widgetId), "widget:detach");
    }

    private JSObject detachOnMain(int widgetId) {
        JSObject r = base(true, "widget:detach");
        AppWidgetHostView view = views.remove(widgetId);
        interactiveById.remove(widgetId);
        if (view != null && overlay != null) {
            try {
                overlay.removeView(view);
            } catch (Exception ignored) {
                /* already detached */
            }
        }
        return r;
    }

    JSObject delete(int widgetId) {
        return runOnMainSync(() -> deleteOnMain(widgetId), "widget:delete");
    }

    private JSObject deleteOnMain(int widgetId) {
        detachOnMain(widgetId);
        if (host != null && widgetId > 0) {
            try {
                host.deleteAppWidgetId(widgetId);
            } catch (Exception e) {
                Log.w(TAG, "deleteAppWidgetId failed", e);
            }
        }
        return base(true, "widget:delete");
    }

    JSObject hideAll() {
        return runOnMainSync(this::hideAllOnMain, "widget:hide");
    }

    private JSObject hideAllOnMain() {
        /* WHY: GONE keeps AppWidget ids alive across workspace page turns. */
        for (AppWidgetHostView view : views.values()) {
            if (view != null) view.setVisibility(View.GONE);
        }
        return base(true, "widget:hide");
    }

    JSObject snapshot(JSObject payload) {
        return runOnMainSync(() -> snapshotOnMain(payload), "widget:snapshot");
    }

    /**
     * Draw the live AppWidgetHostView into a Bitmap through Canvas; used as the
     * WebView canvas fallback when the native overlay is temporarily unavailable.
     */
    private JSObject snapshotOnMain(JSObject payload) {
        JSObject r = base(true, "widget:snapshot");
        Activity activity = plugin.getActivity();
        ensureHost(activity);
        if (activity == null || host == null || manager == null) {
            r.put("ok", false);
            return r;
        }
        int widgetId = payload != null ? payload.getInteger("widgetId", 0) : 0;
        if (widgetId <= 0) {
            r.put("ok", false);
            return r;
        }
        AppWidgetHostView view = views.get(widgetId);
        if (view == null) {
            AppWidgetProviderInfo info = manager.getAppWidgetInfo(widgetId);
            if (info == null) {
                r.put("ok", false);
                return r;
            }
            try {
                view = host.createView(widgetViewContext(activity), widgetId, info);
            } catch (Exception e) {
                Log.w(TAG, "createView for snapshot failed", e);
                r.put("ok", false);
                return r;
            }
            if (view == null) {
                r.put("ok", false);
                return r;
            }
            view.setTag(widgetId);
            views.put(widgetId, view);
        }
        int[] target = snapshotPx(payload);
        int visibility = view.getVisibility();
        boolean restoreVisibility = visibility != View.VISIBLE;
        if (restoreVisibility) view.setVisibility(View.VISIBLE);
        int vw = view.getWidth();
        int vh = view.getHeight();
        if (vw <= 0 || vh <= 0) {
            try {
                int specW = View.MeasureSpec.makeMeasureSpec(target[0], View.MeasureSpec.EXACTLY);
                int specH = View.MeasureSpec.makeMeasureSpec(target[1], View.MeasureSpec.EXACTLY);
                view.measure(specW, specH);
                int mw = Math.max(1, view.getMeasuredWidth());
                int mh = Math.max(1, view.getMeasuredHeight());
                view.layout(0, 0, mw, mh);
                vw = view.getWidth() > 0 ? view.getWidth() : mw;
                vh = view.getHeight() > 0 ? view.getHeight() : mh;
            } catch (Exception e) {
                Log.w(TAG, "measure/layout for snapshot failed", e);
                vw = target[0];
                vh = target[1];
            }
        }
        if (vw <= 0 || vh <= 0) {
            vw = target[0];
            vh = target[1];
        }
        try {
            Bitmap bitmap = Bitmap.createBitmap(vw, vh, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            view.draw(canvas);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
            bitmap.recycle();
            String dataUrl = "data:image/png;base64,"
                    + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
            JSObject echo = new JSObject();
            echo.put("widgetId", widgetId);
            echo.put("dataUrl", dataUrl);
            r.put("echo", echo);
            r.put("dataUrl", dataUrl);
        } catch (Exception e) {
            Log.w(TAG, "snapshot failed", e);
            r.put("ok", false);
        } finally {
            if (restoreVisibility) view.setVisibility(visibility);
        }
        return r;
    }

    private void continueAfterBind(Activity activity) {
        AppWidgetProviderInfo info = manager != null ? manager.getAppWidgetInfo(pendingWidgetId) : null;
        if (info == null) {
            abortPending("provider missing after bind");
            return;
        }
        /* WHY: ACTION_APPWIDGET_BIND may return OK before the host id is bound on some ROMs. */
        if (manager != null && pendingProvider != null && !pendingProvider.isEmpty()) {
            try {
                ComponentName cn = parseProvider(pendingProvider);
                if (cn != null) manager.bindAppWidgetIdIfAllowed(pendingWidgetId, cn);
            } catch (Exception ignored) {
                /* already bound / bind sheet granted it */
            }
        }
        if (info.configure != null && activity != null) {
            Intent configure = new Intent(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE);
            configure.setComponent(info.configure);
            configure.putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, pendingWidgetId);
            try {
                activity.startActivityForResult(configure, REQ_CONFIGURE);
                return;
            } catch (Exception e) {
                Log.w(TAG, "configure intent failed", e);
            }
        }
        resolvePendingBound();
    }

    private void resolvePendingBound() {
        PluginCall call = pendingCall;
        int widgetId = pendingWidgetId;
        String provider = pendingProvider;
        pendingCall = null;
        pendingWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID;
        pendingProvider = "";
        if (call == null) return;
        AppWidgetProviderInfo info = manager != null ? manager.getAppWidgetInfo(widgetId) : null;
        JSObject r = base(true, "widget:bind");
        JSObject echo = providerToJson(plugin.getContext(), info, true);
        if (echo == null) echo = new JSObject();
        echo.put("widgetId", widgetId);
        echo.put("provider", provider);
        r.put("echo", echo);
        r.put("widgetId", widgetId);
        call.resolve(r);
    }

    private void abortPending(String reason) {
        if (host != null && pendingWidgetId > 0) {
            try {
                host.deleteAppWidgetId(pendingWidgetId);
            } catch (Exception ignored) {
                /* ignore */
            }
        }
        PluginCall call = pendingCall;
        pendingCall = null;
        pendingWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID;
        pendingProvider = "";
        if (call != null) call.resolve(fail("widget:bind", reason));
    }

    private void ensureHost(Activity activity) {
        Context ctx = activity != null ? activity : plugin.getContext();
        if (ctx == null) return;
        if (manager == null) manager = AppWidgetManager.getInstance(ctx);
        if (host == null) {
            host = new AppWidgetHost(ctx.getApplicationContext(), HOST_ID);
        }
    }

    /**
     * WHY: AppCompatActivity's LayoutInflater installs AppCompat widget factories;
     * RemoteViews cannot apply AppCompatTextView/AppCompatImageButton methods and
     * shows "Couldn't add widget". Inflate with an application context + plain
     * DeviceDefault theme so hosted widgets receive standard framework views.
     */
    private Context widgetViewContext(Activity activity) {
        Context raw = activity != null ? activity : plugin.getContext();
        if (raw == null) return null;
        try {
            int theme = raw.getApplicationInfo() != null ? raw.getApplicationInfo().theme : 0;
            if (theme == 0) {
                theme = Build.VERSION.SDK_INT >= 29
                        ? android.R.style.Theme_DeviceDefault_DayNight
                        : android.R.style.Theme_DeviceDefault;
            }
            return new WidgetInflaterContext(raw, theme);
        } catch (Exception e) {
            Log.w(TAG, "widget theme wrapper failed", e);
            return raw;
        }
    }

    /**
     * WHY: AppCompatActivity's LayoutInflater installs AppCompat widget factories;
     * RemoteViews cannot apply AppCompatTextView/AppCompatImageButton methods and
     * shows "Couldn't add widget". Keep the Activity context (configuration/theme)
     * but inflate with a plain application LayoutInflater.
     */
    private static final class WidgetInflaterContext extends ContextThemeWrapper {
        WidgetInflaterContext(Context base, int themeResId) {
            super(base, themeResId);
        }

        @Override
        public Object getSystemService(String name) {
            if (LAYOUT_INFLATER_SERVICE.equals(name)) {
                try {
                    Context app = getBaseContext().getApplicationContext();
                    Object baseInflater = app != null
                            ? app.getSystemService(LAYOUT_INFLATER_SERVICE)
                            : getBaseContext().getSystemService(LAYOUT_INFLATER_SERVICE);
                    if (baseInflater instanceof LayoutInflater) {
                        return ((LayoutInflater) baseInflater).cloneInContext(this);
                    }
                } catch (Exception ignored) {
                    /* fall back to themed inflater */
                }
            }
            return super.getSystemService(name);
        }
    }

    private void ensureOverlay(Activity activity) {
        if (activity == null || plugin.getBridge() == null || plugin.getBridge().getWebView() == null) {
            return;
        }
        View web = plugin.getBridge().getWebView();
        android.view.ViewParent parent = web.getParent();
        if (!(parent instanceof ViewGroup)) return;
        ViewGroup group = (ViewGroup) parent;
        if (overlay != null && overlay.getParent() == group) {
            try {
                group.bringChildToFront(overlay);
            } catch (Exception ignored) {
                /* ignore */
            }
            return;
        }
        if (overlay != null && overlay.getParent() instanceof ViewGroup) {
            try {
                ((ViewGroup) overlay.getParent()).removeView(overlay);
            } catch (Exception ignored) {
                /* ignore */
            }
        }
        if (overlay == null) {
            overlay = new PassThroughFrame(activity);
        } else {
            overlay.removeAllViews();
        }
        overlay.setLayoutParams(
                new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        group.addView(overlay);
        ensureViewsInOverlay();
        try {
            group.bringChildToFront(overlay);
        } catch (Exception ignored) {
            /* ignore */
        }
    }

    private void ensureViewsInOverlay() {
        if (overlay == null) return;
        for (AppWidgetHostView view : views.values()) {
            if (view == null) continue;
            if (view.getParent() == overlay) continue;
            android.view.ViewParent oldParent = view.getParent();
            if (oldParent instanceof ViewGroup) {
                try {
                    ((ViewGroup) oldParent).removeView(view);
                } catch (Exception ignored) {
                    /* ignore */
                }
            }
            try {
                overlay.addView(view);
            } catch (Exception e) {
                Log.w(TAG, "reattach overlay view failed", e);
            }
        }
    }

    private void detachAll() {
        if (overlay != null) overlay.removeAllViews();
        views.clear();
    }

    private void applyBox(
            View view, int x, int y, int w, int h, boolean visible, boolean interactive) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(Math.max(1, w), Math.max(1, h));
        lp.leftMargin = x;
        lp.topMargin = y;
        view.setLayoutParams(lp);
        Object tag = view.getTag();
        if (tag instanceof Integer) {
            interactiveById.put((Integer) tag, interactive);
        }
        view.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    /**
     * WHY: deskclock/adaptive widgets size their RemoteViews from AppWidget options;
     * without min/max width/height they inflate a 0x0 root and look invisible.
     */
    private void notifyWidgetSize(AppWidgetHostView view, int wPx, int hPx) {
        if (view == null) return;
        try {
            float density = 1f;
            Context ctx = plugin.getContext();
            if (ctx != null) {
                density = ctx.getResources().getDisplayMetrics().density;
            }
            if (!(density > 0f)) density = 1f;
            int wDp = Math.max(1, Math.round(wPx / density));
            int hDp = Math.max(1, Math.round(hPx / density));
            Bundle options = new Bundle();
            view.updateAppWidgetSize(options, wDp, hDp, wDp, hDp);
        } catch (Exception e) {
            Log.w(TAG, "updateAppWidgetSize failed", e);
        }
    }

    private int[] snapshotPx(JSObject payload) {
        float density = 1f;
        try {
            DisplayMetrics metrics = plugin.getContext().getResources().getDisplayMetrics();
            density = metrics.density > 0 ? metrics.density : 1f;
        } catch (Exception ignored) {
            /* ignore */
        }
        double dpr = jsNumber(payload, "dpr", 0);
        if (dpr > 0.2) density = (float) dpr;
        double width = jsNumber(payload, "w", jsNumber(payload, "width", 256));
        double height = jsNumber(payload, "h", jsNumber(payload, "height", 256));
        int pxW = clampInt((int) Math.round(width * density), 32, 1024);
        int pxH = clampInt((int) Math.round(height * density), 32, 1024);
        return new int[] {pxW, pxH};
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    /** CSS viewport rect → overlay-local px. */
    private int[] cssBoxToOverlayPx(JSObject payload) {
        float density = 1f;
        try {
            DisplayMetrics metrics = plugin.getContext().getResources().getDisplayMetrics();
            density = metrics.density > 0 ? metrics.density : 1f;
        } catch (Exception ignored) {
            /* ignore */
        }
        double dpr = jsNumber(payload, "dpr", 0);
        if (dpr > 0.2) density = (float) dpr;
        double left = jsNumber(payload, "x", jsNumber(payload, "left", 0));
        double top = jsNumber(payload, "y", jsNumber(payload, "top", 0));
        double width = jsNumber(payload, "w", jsNumber(payload, "width", 0));
        double height = jsNumber(payload, "h", jsNumber(payload, "height", 0));
        int x = (int) Math.round(left * density);
        int y = (int) Math.round(top * density);
        int w = (int) Math.round(width * density);
        int h = (int) Math.round(height * density);
        try {
            View web = plugin.getBridge() != null ? plugin.getBridge().getWebView() : null;
            if (web != null && overlay != null) {
                int[] webLoc = new int[2];
                int[] overLoc = new int[2];
                web.getLocationOnScreen(webLoc);
                overlay.getLocationOnScreen(overLoc);
                x += webLoc[0] - overLoc[0];
                y += webLoc[1] - overLoc[1];
            }
        } catch (Exception ignored) {
            /* ignore */
        }
        return new int[] {x, y, w, h};
    }

    private AppWidgetProviderInfo resolveInfo(String provider) {
        ensureHost(plugin.getActivity());
        ComponentName cn = parseProvider(provider);
        if (cn == null || manager == null) return null;
        try {
            for (AppWidgetProviderInfo info : manager.getInstalledProviders()) {
                if (info != null && cn.equals(info.provider)) return info;
            }
        } catch (Exception e) {
            Log.w(TAG, "resolveInfo failed", e);
        }
        return null;
    }

    private JSObject providerToJson(Context ctx, AppWidgetProviderInfo info, boolean withPreview) {
        if (info == null || info.provider == null) return null;
        JSObject row = new JSObject();
        row.put("provider", flatten(info.provider));
        row.put("packageName", info.provider.getPackageName());
        row.put("className", info.provider.getClassName());
        String label = "";
        try {
            CharSequence loaded = info.loadLabel(ctx.getPackageManager());
            if (loaded != null) label = loaded.toString();
        } catch (Exception ignored) {
            /* ignore */
        }
        if (label.isEmpty()) label = info.provider.getPackageName();
        row.put("label", label);
        row.put("minWidth", info.minWidth);
        row.put("minHeight", info.minHeight);
        row.put("minResizeWidth", info.minResizeWidth);
        row.put("minResizeHeight", info.minResizeHeight);
        row.put("resizeMode", info.resizeMode);
        row.put("configure", info.configure != null);
        int spanX = 1;
        int spanY = 1;
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                if (info.targetCellWidth > 0) spanX = info.targetCellWidth;
                if (info.targetCellHeight > 0) spanY = info.targetCellHeight;
            } catch (Exception ignored) {
                /* ignore */
            }
        }
        if (spanX <= 1) spanX = Math.max(1, Math.round(info.minWidth / 70f));
        if (spanY <= 1) spanY = Math.max(1, Math.round(info.minHeight / 70f));
        row.put("spanCols", Math.max(1, Math.min(8, spanX)));
        row.put("spanRows", Math.max(1, Math.min(8, spanY)));
        if (withPreview && ctx != null) {
            String preview = previewDataUrl(ctx, info, 128);
            if (preview != null) row.put("preview", preview);
        }
        return row;
    }

    private String previewDataUrl(Context ctx, AppWidgetProviderInfo info, int size) {
        try {
            Drawable d = info.loadPreviewImage(ctx, 0);
            if (d == null) d = info.loadIcon(ctx, 0);
            if (d == null) return "";
            Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bmp);
            d.setBounds(0, 0, size, size);
            d.draw(canvas);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.PNG, 90, out);
            return "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
        } catch (Exception e) {
            Log.w(TAG, "preview failed", e);
            return "";
        }
    }

    private static ComponentName parseProvider(String raw) {
        String s = raw != null ? raw.trim() : "";
        if (s.isEmpty()) return null;
        ComponentName cn = ComponentName.unflattenFromString(s);
        if (cn != null) return cn;
        int slash = s.indexOf('/');
        if (slash > 0 && slash + 1 < s.length()) {
            return new ComponentName(s.substring(0, slash), s.substring(slash + 1));
        }
        return null;
    }

    private static double jsNumber(JSObject obj, String key, double fallback) {
        if (obj == null || key == null || !obj.has(key)) return fallback;
        try {
            Object raw = obj.get(key);
            if (raw instanceof Number) return ((Number) raw).doubleValue();
            if (raw != null) return Double.parseDouble(String.valueOf(raw));
        } catch (Exception ignored) {
            /* ignore */
        }
        return fallback;
    }

    private static boolean jsBool(JSObject obj, String key, boolean fallback) {
        if (obj == null || key == null || !obj.has(key)) return fallback;
        try {
            Object raw = obj.get(key);
            if (raw instanceof Boolean) return (Boolean) raw;
            if (raw != null) return Boolean.parseBoolean(String.valueOf(raw));
        } catch (Exception ignored) {
            /* ignore */
        }
        return fallback;
    }

    private static String flatten(ComponentName cn) {
        return cn != null ? cn.flattenToShortString() : "";
    }

    static JSObject base(boolean ok, String channel) {
        JSObject r = new JSObject();
        r.put("ok", ok);
        r.put("channel", channel);
        r.put("echo", new JSObject());
        return r;
    }

    static JSObject fail(String channel, String reason) {
        JSObject r = base(false, channel);
        JSObject echo = new JSObject();
        echo.put("error", reason != null ? reason : "failed");
        r.put("echo", echo);
        return r;
    }

    /** Full-screen overlay that only consumes hits on hosted interactive widget views. */
    final class PassThroughFrame extends FrameLayout {
        private final int longPressTimeout = ViewConfiguration.getLongPressTimeout();
        private final int touchSlop;
        private View pressedChild;
        private float downX;
        private float downY;
        private boolean longPressFired;
        private final Runnable longPressRunnable = new Runnable() {
            @Override
            public void run() {
                final View child = pressedChild;
                if (child == null || child.getParent() != PassThroughFrame.this) return;
                if (child.getVisibility() != VISIBLE) return;
                Object tag = child.getTag();
                if (!(tag instanceof Integer)) return;
                final int widgetId = (Integer) tag;
                longPressFired = true;
                pressedChild = null;
                cancelChildTouch(downX, downY);
                notifyWidgetLongPress(widgetId);
            }
        };

        PassThroughFrame(Context context) {
            super(context);
            setClickable(false);
            setFocusable(false);
            touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        }

        private void cancelChildTouch(float x, float y) {
            try {
                MotionEvent cancel = MotionEvent.obtain(
                        SystemClock.uptimeMillis(),
                        SystemClock.uptimeMillis(),
                        MotionEvent.ACTION_CANCEL,
                        x,
                        y,
                        0);
                super.dispatchTouchEvent(cancel);
                cancel.recycle();
            } catch (Exception ignored) {
                /* child already detached */
            }
        }

        private void cancelLongPressTimer() {
            removeCallbacks(longPressRunnable);
        }

        private View interactiveChildAt(float x, float y) {
            for (int i = getChildCount() - 1; i >= 0; i--) {
                View child = getChildAt(i);
                if (child.getVisibility() != VISIBLE) continue;
                if (x < child.getLeft()
                        || x >= child.getRight()
                        || y < child.getTop()
                        || y >= child.getBottom()) {
                    continue;
                }
                Object tag = child.getTag();
                if (tag instanceof Integer) {
                    Boolean interactive = interactiveById.get((Integer) tag);
                    if (interactive != null && !interactive) return null;
                }
                return child;
            }
            return null;
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent ev) {
            final int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                cancelLongPressTimer();
                longPressFired = false;
                pressedChild = interactiveChildAt(ev.getX(), ev.getY());
                if (pressedChild == null) return false;
                downX = ev.getX();
                downY = ev.getY();
                postDelayed(longPressRunnable, Math.max(350, longPressTimeout));
                return super.dispatchTouchEvent(ev);
            }
            if (longPressFired) {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    longPressFired = false;
                    return true;
                }
                return true;
            }
            if (action == MotionEvent.ACTION_MOVE && pressedChild != null) {
                float dx = ev.getX() - downX;
                float dy = ev.getY() - downY;
                if (dx * dx + dy * dy > (float) touchSlop * (float) touchSlop) {
                    cancelLongPressTimer();
                }
            }
            boolean handled = super.dispatchTouchEvent(ev);
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                cancelLongPressTimer();
                pressedChild = null;
            }
            return handled;
        }

        @Override
        protected void onDetachedFromWindow() {
            cancelLongPressTimer();
            pressedChild = null;
            longPressFired = false;
            super.onDetachedFromWindow();
        }
    }

    private void notifyWidgetLongPress(final int widgetId) {
        try {
            if (plugin == null || plugin.getBridge() == null) return;
            final View web = plugin.getBridge().getWebView();
            if (!(web instanceof android.webkit.WebView)) return;
            String js = "window.dispatchEvent(new CustomEvent('cwsp-widget-contextmenu',{detail:{widgetId:"
                    + widgetId + "}}));";
            ((android.webkit.WebView) web).evaluateJavascript(js, null);
        } catch (Exception e) {
            Log.w(TAG, "widget long-press notify failed", e);
        }
    }
}
