package io.github.lxm5440.oralregister;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import androidx.core.content.FileProvider;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

@CapacitorPlugin(name = "OralSync")
public class OralSyncPlugin extends Plugin {

    /**
     * v1.1.0 原生直连：应用一打开就建 Download 握手文件并启动轮询前台服务，
     * 之后 Aperio 写 Download/oral-inbox.json 即可零界面录入/查询，
     * 不用再打开本应用界面。数据执行以原生镜像 oral-store.json 为准，
     * WebView 通过 syncStore/getStore 与镜像合并。
     */
    @Override
    public void load() {
        super.load();
        try {
            final android.content.Context ctx = getContext();
            if (ctx == null) return;
            OralStore.startService(ctx);
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        OralStore.ensureHandshakeFiles(ctx);
                        OralStore.processInbox(ctx);
                    } catch (Exception ignored) { }
                }
            }, "oral-inbox-init").start();
        } catch (Exception ignored) { }
    }

    @PluginMethod
    public void ping(PluginCall call) { call.resolve(new JSObject().put("ok", true)); }

    /** WebView 把 localStorage 全量（records+trash+baseUpdatedAt）同步到原生镜像，返回合并后的镜像。 */
    @PluginMethod
    public void syncStore(PluginCall call) {
        String content = call.getString("content", "");
        try {
            android.content.Context ctx = getContext();
            if (ctx == null) { call.reject("界面未就绪，请重试"); return; }
            OralStore.ensureHandshakeFiles(ctx);
            OralStore.startService(ctx);
            // 先执行可能待处理的收件箱，再合并，避免原生新记录被全量同步冲掉。
            OralStore.processInbox(ctx);
            String merged = OralStore.syncFromWeb(ctx, content);
            JSObject ret = new JSObject();
            ret.put("ok", true);
            ret.put("content", merged);
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("同步到原生镜像失败：" + e.getMessage());
        }
    }

    /** WebView 拉原生镜像合并进 localStorage（原生直连录入的记录靠这个进界面）。 */
    @PluginMethod
    public void getStore(PluginCall call) {
        try {
            android.content.Context ctx = getContext();
            if (ctx == null) { call.reject("界面未就绪，请重试"); return; }
            OralStore.ensureHandshakeFiles(ctx);
            OralStore.startService(ctx);
            OralStore.processInbox(ctx);
            JSObject ret = new JSObject();
            ret.put("ok", true);
            ret.put("content", OralStore.getStoreJson(ctx));
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("读取原生镜像失败：" + e.getMessage());
        }
    }

    @PluginMethod
    public void shareFile(PluginCall call) {
        String filename = call.getString("filename", "oral-records.json");
        String content = call.getString("content", "");
        String mimeType = call.getString("mimeType", "application/json");
        Activity activity = getActivity();
        if (activity == null) { call.reject("界面未就绪，请重试"); return; }
        Uri uri = null;
        String lastError = "";
        // 1) App cache + Capacitor template FileProvider
        try {
            File dir = new File(activity.getCacheDir(), "sync");
            if (!dir.exists()) dir.mkdirs();
            File file = new File(dir, filename);
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(content.getBytes(StandardCharsets.UTF_8));
            }
            uri = FileProvider.getUriForFile(activity,
                    activity.getPackageName() + ".fileprovider", file);
        } catch (Exception e) {
            lastError = String.valueOf(e.getMessage());
            uri = null;
        }
        // 2) Fallback: public Downloads via MediaStore (Android 10+)
        if (uri == null && Build.VERSION.SDK_INT >= 29) {
            try {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, filename);
                values.put(MediaStore.Downloads.MIME_TYPE, mimeType);
                values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri item = activity.getContentResolver().insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (item != null) {
                    try (OutputStream out = activity.getContentResolver().openOutputStream(item)) {
                        out.write(content.getBytes(StandardCharsets.UTF_8));
                    }
                    uri = item;
                }
            } catch (Exception e) {
                lastError = String.valueOf(e.getMessage());
            }
        }
        if (uri == null) { call.reject("同步文件生成失败：" + lastError); return; }
        try {
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType(mimeType);
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.putExtra(Intent.EXTRA_TITLE, filename);
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent chooser = Intent.createChooser(send, "保存到QQ微云 / QQ文件助手");
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            activity.startActivity(chooser);
            JSObject ret = new JSObject();
            ret.put("shared", true);
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("打开分享失败：" + e.getMessage());
        }
    }

    @PluginMethod
    public void saveFile(PluginCall call) {
        String filename = call.getString("filename", "oral-records.csv");
        String content = call.getString("content", "");
        String mimeType = call.getString("mimeType", "text/csv");
        Activity activity = getActivity();
        if (activity == null) { call.reject("界面未就绪，请重试"); return; }
        // Android 10+: save straight into public Downloads, no permission needed
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                // Overwrite the same Downloads file instead of piling up
                // "oral-records (1).json" copies on every auto-backup.
                Uri item = null;
                try (Cursor c = activity.getContentResolver().query(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        new String[]{MediaStore.Downloads._ID},
                        MediaStore.Downloads.DISPLAY_NAME + "=? AND "
                                + MediaStore.Downloads.RELATIVE_PATH + " LIKE ?",
                        new String[]{filename, Environment.DIRECTORY_DOWNLOADS + "%"},
                        null)) {
                    if (c != null && c.moveToFirst()) {
                        item = Uri.withAppendedPath(
                                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                                String.valueOf(c.getLong(0)));
                    }
                } catch (Exception ignored) { item = null; }
                if (item != null) {
                    try (OutputStream out = activity.getContentResolver()
                            .openOutputStream(item, "wt")) {
                        if (out == null) throw new Exception("打开已有文件失败");
                        out.write(content.getBytes(StandardCharsets.UTF_8));
                    } catch (Exception e) {
                        // Stale/foreign entry: drop it and recreate below.
                        try { activity.getContentResolver().delete(item, null, null); }
                        catch (Exception ignored) { }
                        item = null;
                    }
                }
                if (item == null) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Downloads.DISPLAY_NAME, filename);
                    values.put(MediaStore.Downloads.MIME_TYPE, mimeType);
                    values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                    item = activity.getContentResolver().insert(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    if (item == null) throw new Exception("创建文件失败");
                    try (OutputStream out = activity.getContentResolver().openOutputStream(item)) {
                        out.write(content.getBytes(StandardCharsets.UTF_8));
                    }
                }
                JSObject ret = new JSObject();
                ret.put("path", "下载/" + filename);
                call.resolve(ret);
                return;
            } catch (Exception e) {
                call.reject("保存失败：" + e.getMessage());
                return;
            }
        }
        // Older Android: app external files dir (visible in file manager)
        try {
            File dir = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            if (dir == null) dir = activity.getFilesDir();
            if (!dir.exists()) dir.mkdirs();
            File file = new File(dir, filename);
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(content.getBytes(StandardCharsets.UTF_8));
            }
            JSObject ret = new JSObject();
            ret.put("path", file.getAbsolutePath());
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("保存失败：" + e.getMessage());
        }
    }

    // Aperio 插件直连录入：收件箱文件放在本应用外部文件目录
    // (Android/data/io.github.lxm5440.oralregister/files/oral-inbox.json)，
    // Aperio 写入、这里读走并删除；录入后 JS 写回执 oral-ack.json 供插件验证。
    private File inboxDir() {
        Activity activity = getActivity();
        File dir = activity != null ? activity.getExternalFilesDir(null) : null;
        if (dir == null && activity != null) dir = activity.getFilesDir();
        return dir;
    }

    @PluginMethod
    public void consumeInbox(PluginCall call) {
        try {
            File dir = inboxDir();
            if (dir == null) { call.resolve(new JSObject().put("content", "")); return; }
            File file = new File(dir, "oral-inbox.json");
            if (!file.exists()) { call.resolve(new JSObject().put("content", "")); return; }
            byte[] bytes = java.nio.file.Files.readAllBytes(file.toPath());
            String content = new String(bytes, StandardCharsets.UTF_8);
            // 先删除再返回，避免 JS 处理中途被下一次轮询重复消费；
            // 记录带唯一 id，JS 侧还会按 id 去重。
            file.delete();
            call.resolve(new JSObject().put("content", content));
        } catch (Exception e) {
            call.reject("读取收件箱失败：" + e.getMessage());
        }
    }

    @PluginMethod
    public void writeAck(PluginCall call) {
        String content = call.getString("content", "");
        try {
            File dir = inboxDir();
            if (dir == null) { call.reject("回执目录不可用"); return; }
            if (!dir.exists()) dir.mkdirs();
            File file = new File(dir, "oral-ack.json");
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(content.getBytes(StandardCharsets.UTF_8));
            }
            call.resolve(new JSObject().put("ok", true));
        } catch (Exception e) {
            call.reject("写回执失败：" + e.getMessage());
        }
    }

    @PluginMethod
    public void openExternal(PluginCall call) {
        String pkg = call.getString("packageName", "");
        String url = call.getString("url", "");
        Activity activity = getActivity();
        if (activity == null) { call.reject("界面未就绪，请重试"); return; }
        // 1) URL inside the target app (e.g. weiyun.com in QQ Browser)
        if (pkg != null && !pkg.isEmpty() && url != null && !url.isEmpty()) {
            try {
                Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                i.setPackage(pkg);
                activity.startActivity(i);
                call.resolve(new JSObject().put("opened", pkg));
                return;
            } catch (ActivityNotFoundException ignored) { }
        }
        // 2) Launch the target app itself
        if (pkg != null && !pkg.isEmpty()) {
            try {
                Intent i = new Intent(Intent.ACTION_MAIN);
                i.addCategory(Intent.CATEGORY_LAUNCHER);
                i.setPackage(pkg);
                activity.startActivity(i);
                call.resolve(new JSObject().put("opened", pkg));
                return;
            } catch (ActivityNotFoundException ignored) { }
        }
        // 3) Any browser
        if (url != null && !url.isEmpty()) {
            try {
                activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                call.resolve(new JSObject().put("opened", "browser"));
                return;
            } catch (ActivityNotFoundException ignored) { }
        }
        call.reject("没找到可打开的应用，请确认已安装QQ浏览器/QQ");
    }
}
