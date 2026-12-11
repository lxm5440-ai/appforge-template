package io.github.lxm5440.oralregister;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentValues;
import android.content.Intent;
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

    @PluginMethod
    public void shareFile(PluginCall call) {
        String filename = call.getString("filename", "oral-records.json");
        String content = call.getString("content", "");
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
                values.put(MediaStore.Downloads.MIME_TYPE, "application/json");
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
            send.setType("application/json");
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
