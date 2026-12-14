package io.github.lxm5440.oralregister;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

/**
 * 备用同步通道：Aperio 通过 ContentProvider.call() 同步执行收件箱，
 * 立刻拿到 ack，不等服务轮询、不读回执文件。
 * 需要在 AndroidManifest 注册（exported=true），见
 * 口腔-v1.1.0-清单注册补丁.txt；不注册也不影响主通道（前台服务+握手文件）。
 *
 * authority = io.github.lxm5440.oralregister.inbox
 * call("process", contentJson, null)  -> Bundle{ok, ack}
 *   contentJson 为空则执行 Download/oral-inbox.json 现有内容。
 * call("getStore", null, null)        -> Bundle{ok, content=镜像JSON}
 * 注意：不对外开放 syncStore，避免别的 app 全量覆盖数据。
 */
public class OralInboxProvider extends ContentProvider {

    public static final String AUTHORITY = "io.github.lxm5440.oralregister.inbox";

    @Override
    public boolean onCreate() {
        // Provider 在应用启动时创建，别在主线程做文件 IO。
        final android.content.Context ctx = getContext();
        if (ctx != null) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        OralStore.ensureHandshakeFiles(ctx);
                    } catch (Exception ignored) { }
                }
            }, "oral-inbox-provider-init").start();
        }
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Bundle out = new Bundle();
        android.content.Context ctx = getContext();
        if (ctx == null) {
            out.putBoolean("ok", false);
            out.putString("message", "应用未就绪");
            return out;
        }
        try {
            if ("process".equals(method) || "inbox".equals(method)) {
                String content = arg;
                if ((content == null || content.isEmpty()) && extras != null) {
                    content = extras.getString("content");
                }
                OralStore.ensureHandshakeFiles(ctx);
                String ack = content != null && !content.trim().isEmpty()
                        ? OralStore.processContent(ctx, content)
                        : OralStore.processInbox(ctx);
                OralStore.startService(ctx);
                out.putBoolean("ok", ack != null);
                out.putString("ack", ack == null ? "" : ack);
                return out;
            }
            if ("getStore".equals(method)) {
                OralStore.processInbox(ctx);
                out.putBoolean("ok", true);
                out.putString("content", OralStore.getStoreJson(ctx));
                return out;
            }
            out.putBoolean("ok", false);
            out.putString("message", "不认识的方法：" + method);
            return out;
        } catch (Exception e) {
            out.putBoolean("ok", false);
            out.putString("message", "执行失败：" + e.getMessage());
            return out;
        }
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return "application/json";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection,
                      String[] selectionArgs) {
        return 0;
    }
}
