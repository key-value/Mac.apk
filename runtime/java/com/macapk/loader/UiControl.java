package com.macapk.loader;

import android.os.Handler;
import android.os.Looper;
import android.text.method.PasswordTransformationMethod;
import android.view.*;
import android.widget.EditText;
import android.widget.TextView;
import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Opt-in local UI control. Use a socket in a private directory accessible only to the test user. */
public final class UiControl {
    private static boolean started;

    public static synchronized void start() {
        String file = System.getenv("MACAPK_TEST_UI");
        if (started || file == null || file.isBlank()) return;
        started = true;
        Thread worker = new Thread(() -> serve(Path.of(file)), "MacApk-UI");
        worker.setDaemon(true);
        worker.start();
    }

    private static void serve(Path file) {
        try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            Files.deleteIfExists(file);
            server.bind(UnixDomainSocketAddress.of(file));
            System.err.println("[UiControl] ready");
            Handler main = new Handler(Looper.getMainLooper());
            while (true) {
                try (SocketChannel socket = server.accept()) {
                    BufferedReader reader = new BufferedReader(Channels.newReader(socket, UTF_8));
                    String request = reader.readLine();
                    if (request == null) continue;
                    FutureTask<String> task = new FutureTask<>(() -> run(new JSONObject(request)).toString());
                    main.post(task);
                    String reply;
                    try {
                        reply = task.get(5, TimeUnit.SECONDS);
                    } catch (TimeoutException e) {
                        task.cancel(false);
                        reply = "{\"error\":\"主线程超时，请重新检查页面\"}";
                    } catch (ExecutionException e) {
                        e.getCause().printStackTrace();
                        reply = "{\"error\":\"控件操作失败，请查看 TEST runtime.log\"}";
                    }
                    Writer writer = Channels.newWriter(socket, UTF_8);
                    writer.write(reply + "\n");
                    writer.flush();
                } catch (IOException e) {
                    System.err.println("[UiControl] " + e);
                }
            }
        } catch (Exception e) {
            System.err.println("[UiControl] " + e);
        }
    }

    private static boolean password(View v) {
        if (!(v instanceof TextView t)) return false;
        int type = t.getInputType() & 0xfff;
        return t.getTransformationMethod() instanceof PasswordTransformationMethod ||
            type == 0x81 || type == 0x91 || type == 0xe1 || type == 0x12;
    }

    private static void walk(View v, String path, List<View> views, JSONArray nodes) throws JSONException {
        if (v.getVisibility() != View.VISIBLE || v.getAlpha() <= 0) return;
        boolean masked = password(v);
        String text = !masked && v instanceof TextView t ? String.valueOf(t.getText()).trim() : "";
        String hint = v instanceof TextView t && t.getHint() != null ? t.getHint().toString() : "";
        String desc = !masked && v.getContentDescription() != null ? v.getContentDescription().toString() : "";
        String id = "";
        if (v.getId() > 0) {
            try { id = v.getResources().getResourceEntryName(v.getId()); }
            catch (android.content.res.Resources.NotFoundException ignored) { id = Integer.toHexString(v.getId()); }
        }
        JSONObject node = new JSONObject().put("path", path).put("type", v.getClass().getSimpleName());
        if (!id.isEmpty()) node.put("id", id);
        if (!text.isEmpty()) node.put("text", text);
        if (!desc.isEmpty()) node.put("description", desc);
        if (!hint.isEmpty()) node.put("hint", hint);
        if (v instanceof ViewGroup) node.put("width",v.getWidth()).put("height",v.getHeight());
        if (v.isClickable()) node.put("clickable", true);
        if (!v.isEnabled()) node.put("disabled", true);
        if (v instanceof EditText) node.put("editable", !masked);
        if (v.isFocused()) node.put("focused", true);
        views.add(v);
        nodes.put(node);
        if (v instanceof ViewGroup g) {
            for (int i = 0; i < g.getChildCount(); i++) walk(g.getChildAt(i), path+"."+i, views, nodes);
        }
    }

    private static JSONObject run(JSONObject request) throws JSONException {
        String action = request.getString("action"), query = request.optString("target");
        List<View> roots = WindowManagerGlobal.getInstance().getWindowViews();
        JSONObject out = new JSONObject();
        if (roots.isEmpty()) return out.put("error", "暂无窗口");
        View root = roots.get(roots.size()-1);
        List<View> views = new ArrayList<>();
        JSONArray nodes = new JSONArray();
        if ("layout".equals(action)) {
            // The desktop render loop can pause when the window is occluded.
            android.view.Choreographer.macapkDriveMainFrame();
            int w = root.getWidth(), h = root.getHeight();
            if (w <= 0 || h <= 0) {
                w = root.getResources().getDisplayMetrics().widthPixels;
                h = root.getResources().getDisplayMetrics().heightPixels;
            }
            walk(root, "0", views, nodes);
            for (View view : views) {
                if ("DrawerLayout".equals(view.getClass().getSimpleName())) view.computeScroll();
                view.forceLayout();
            }
            views.clear();
            nodes = new JSONArray();
            root.requestLayout();
            root.forceLayout();
            root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                         View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
            root.layout(0, 0, w, h);
            root.invalidate();
        }
        walk(root, "0", views, nodes);
        out.put("windows", roots.size()).put("count", views.size());
        if ("tree".equals(action) || "layout".equals(action)) return out.put("nodes", nodes);
        List<View> hits = new ArrayList<>();
        for (int i = 0; i < views.size(); i++) {
            JSONObject n = nodes.getJSONObject(i);
            View v = views.get(i);
            if ("input".equals(action) && !(v instanceof EditText)) continue;
            if (query.isEmpty() ? "input".equals(action) && v.isFocused() :
                query.equals(n.optString("text")) || query.equals(n.optString("hint")) ||
                query.equals(n.optString("description")) || query.equals("#"+n.optString("id")) ||
                query.equals("@"+n.optString("path"))) hits.add(v);
        }
        if (hits.size() != 1) return out.put("error", "匹配 " + hits.size() + " 个控件，请指定唯一文字、#资源ID 或 @路径");
        View v = hits.get(0);
        if (!v.isEnabled()) return out.put("error", "控件不可用");
        // Mac.apk may leave an attached popup list measured at zero after root layout.
        if ("layoutList".equals(action) && v instanceof ViewGroup group &&
            "RecyclerView".equals(v.getClass().getSimpleName())) {
            int width = v.getWidth() > 0 ? v.getWidth() : root.getWidth() / 2;
            v.forceLayout();
            v.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                      View.MeasureSpec.makeMeasureSpec(root.getHeight(), View.MeasureSpec.AT_MOST));
            v.layout(v.getLeft(), v.getTop(), v.getLeft()+width, v.getTop()+v.getMeasuredHeight());
            return out.put("items", group.getChildCount()).put("height", v.getHeight());
        }
        if ("tap".equals(action)) {
            if (v.getWidth() <= 0 || v.getHeight() <= 0) return out.put("error", "控件尚未布局");
            // Seven visible rows. A tap above the selected day moves back one day.
            float y = v.getHeight() / 2f;
            if (v.getClass().getSimpleName().equals(System.getenv("MACAPK_UI_PICKER_CLASS")) && "previous".equals(request.optString("value"))) {
                y -= v.getHeight() / 7f;
            }
            long now = android.os.SystemClock.uptimeMillis();
            for (int event : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
                MotionEvent motion = MotionEvent.obtain(now, now + event * 40L, event,
                    v.getWidth() / 2f, y, 0);
                boolean handled = v.dispatchTouchEvent(motion);
                motion.recycle();
                if (!handled) return out.put("error", "控件未处理触摸，请核对界面");
            }
            return out.put("tapped", true);
        }
        if ("click".equals(action)) {
            while (!v.isClickable() && v != root && v.getParent() instanceof View parent) v = parent;
            if (!v.isEnabled() || !v.isClickable() || !v.performClick()) return out.put("error", "没有可执行的点击动作");
            return out.put("clicked", true);
        }
        if ("loginPassword".equals(action) && query.startsWith("#") && query.equals(System.getenv("MACAPK_UI_PASSWORD_TARGET")) &&
            v instanceof EditText field && password(field)) {
            field.setText(request.getString("value"));
            return out.put("filled", true);
        }
        if ("input".equals(action) && v instanceof EditText edit && !password(v)) {
            String value = request.getString("value");
            edit.requestFocus();
            edit.setText(value);
            edit.setSelection(edit.length());
            return out.put("matched", value.contentEquals(edit.getText())).put("length", edit.length());
        }
        return out.put("error", "仅支持普通输入框");
    }
}
