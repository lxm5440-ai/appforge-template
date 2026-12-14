package io.github.lxm5440.oralregister;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 备用同步通道：Aperio 发广播即可触发收件箱执行，不等服务轮询。
 * 需要在 AndroidManifest 注册（exported=true），见
 * 口腔-v1.1.0-清单注册补丁.txt；不注册也不影响主通道（前台服务+握手文件）。
 *
 * 用法：
 *   action = io.github.lxm5440.oralregister.INBOX
 *   可选 extra "content" = 收件箱 JSON 全文（不带则执行 Download/oral-inbox.json 现有内容）
 * 有序广播时 resultData = ack JSON，resultCode 1=已执行 0=无内容。
 */
public class OralInboxReceiver extends BroadcastReceiver {

    public static final String ACTION_INBOX = "io.github.lxm5440.oralregister.INBOX";

    @Override
    public void onReceive(final Context context, Intent intent) {
        final String content = intent != null ? intent.getStringExtra("content") : null;
        final PendingResult pending = goAsync();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    OralStore.ensureHandshakeFiles(context);
                    String ack = content != null
                            ? OralStore.processContent(context, content)
                            : OralStore.processInbox(context);
                    // 顺手把轮询服务拉起来（后台启动前台服务可能被系统拦，失败无妨，
                    // 本次已同步执行完）。
                    OralStore.startService(context);
                    if (ack != null) {
                        pending.setResultCode(1);
                        pending.setResultData(ack);
                    } else {
                        pending.setResultCode(0);
                    }
                } catch (Exception e) {
                    pending.setResultCode(0);
                    pending.setResultData("{\"ids\":[],\"errors\":[\"执行失败："
                            + String.valueOf(e.getMessage()).replace("\"", "'")
                            + "\"],\"results\":{}}");
                } finally {
                    pending.finish();
                }
            }
        }, "oral-inbox-receiver").start();
    }
}
