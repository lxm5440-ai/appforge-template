package io.github.lxm5440.oralregister;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Collator;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 口腔登记原生直连核心（v1.1.0）。
 *
 * 数据流：Aperio（有所有文件访问）覆盖写 /sdcard/Download/oral-inbox.json，
 * 本应用前台服务轮询读走、在原生镜像 filesDir/oral-store.json 上执行
 * records 录入与 commands 指令，结果写 /sdcard/Download/oral-ack.json，
 * 再清空收件箱。握手文件由本应用首次打开时用 MediaStore 在 Download 创建，
 * 本应用是文件所有者，之后可直接按路径读写；Aperio 必须原地覆盖写，
 * 不要删除重建（删了重建所有者变 Aperio，本应用就读不到了）。
 *
 * 镜像结构：{records, trash:[{rec,at}], tombstones:[{id,at}], updatedAt,
 *           lastInboxHash, lastAck}
 * 原生改动过的记录带 _syncAt 时间戳，WebView 合并时据此判断谁较新；
 * 删除留 tombstone，防止 WebView 旧副本把已删记录带回来。
 */
public final class OralStore {

    public static final String INBOX_NAME = "oral-inbox.json";
    public static final String ACK_NAME = "oral-ack.json";
    private static final String STORE_NAME = "oral-store.json";
    private static final Object LOCK = new Object();

    // 收件箱 JSON 解析失败时先等一等：可能是 Aperio 还没写完。
    // 同一份坏内容稳定超过 3 秒才报解析错误并清空。
    private static String badHash = null;
    private static long badSince = 0L;

    private OralStore() { }

    // ---------- 服务启动 ----------

    public static void startService(Context ctx) {
        if (ctx == null) return;
        try {
            Intent i = new Intent(ctx, OralInboxService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Exception e) {
            try {
                ctx.startService(new Intent(ctx, OralInboxService.class));
            } catch (Exception ignored) { }
        }
    }

    // ---------- Download 握手文件 ----------

    private static File downloadFile(String name) {
        File dir = null;
        try {
            dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        } catch (Exception ignored) { }
        if (dir == null) dir = new File("/sdcard/Download");
        return new File(dir, name);
    }

    /** 查本应用在 Download 里拥有的同名文件（MediaStore 条目），没有返回 null。 */
    private static Uri queryOwnDownload(Context ctx, String name) {
        if (Build.VERSION.SDK_INT < 29) return null;
        try (Cursor c = ctx.getContentResolver().query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                new String[]{MediaStore.Downloads._ID},
                MediaStore.Downloads.DISPLAY_NAME + "=? AND "
                        + MediaStore.Downloads.RELATIVE_PATH + " LIKE ?",
                new String[]{name, Environment.DIRECTORY_DOWNLOADS + "%"},
                null)) {
            if (c != null && c.moveToFirst()) {
                return Uri.withAppendedPath(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        String.valueOf(c.getLong(0)));
            }
        } catch (Exception ignored) { }
        return null;
    }

    /** 首次打开时在 Download 创建握手文件（已存在就不动，避免生成 (1) 副本）。 */
    public static void ensureHandshakeFiles(Context ctx) {
        if (ctx == null) return;
        synchronized (LOCK) {
            ensureOne(ctx, INBOX_NAME);
            ensureOne(ctx, ACK_NAME);
        }
    }

    private static void ensureOne(Context ctx, String name) {
        try {
            if (downloadFile(name).exists()) return;
            if (queryOwnDownload(ctx, name) != null) return;
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, name);
                values.put(MediaStore.Downloads.MIME_TYPE, "application/json");
                values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri item = ctx.getContentResolver().insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (item != null) {
                    try (OutputStream out = ctx.getContentResolver().openOutputStream(item)) {
                        if (out != null) out.write(new byte[0]);
                    }
                    return;
                }
                // MediaStore 没建出来（个别 ROM 怪象）：再试直接建文件，失败也无妨，
                // 服务轮询时会反复重试。
                File f = downloadFile(name);
                File parent = f.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                try (FileOutputStream out = new FileOutputStream(f)) {
                    out.write(new byte[0]);
                }
            } else {
                // Android 9 及以下没有 MediaStore Downloads，试着直接建文件。
                File f = downloadFile(name);
                File parent = f.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                try (FileOutputStream out = new FileOutputStream(f)) {
                    out.write(new byte[0]);
                }
            }
        } catch (Exception ignored) { }
    }

    /** 读 Download 文件：先直接路径（自己拥有的文件），不行再走 MediaStore。读不到返回 null。 */
    private static String readDownload(Context ctx, String name) {
        File f = downloadFile(name);
        try (InputStream in = new FileInputStream(f)) {
            return readAll(in);
        } catch (Exception ignored) { }
        Uri item = queryOwnDownload(ctx, name);
        if (item != null) {
            try (InputStream in = ctx.getContentResolver().openInputStream(item)) {
                if (in != null) return readAll(in);
            } catch (Exception ignored) { }
        }
        return null;
    }

    private static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    /** 写 Download 文件：原地覆盖（保住文件所有者），不行再走 MediaStore。 */
    private static boolean writeDownload(Context ctx, String name, String content) {
        File f = downloadFile(name);
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.flush();
            return true;
        } catch (Exception ignored) { }
        Uri item = queryOwnDownload(ctx, name);
        if (item == null && Build.VERSION.SDK_INT >= 29) {
            try {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, name);
                values.put(MediaStore.Downloads.MIME_TYPE, "application/json");
                values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                item = ctx.getContentResolver().insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            } catch (Exception ignored) { }
        }
        if (item != null) {
            try (OutputStream out = ctx.getContentResolver().openOutputStream(item, "wt")) {
                if (out != null) {
                    out.write(content.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    return true;
                }
            } catch (Exception ignored) { }
        }
        return false;
    }

    // ---------- 原生镜像 ----------

    private static File storeFile(Context ctx) {
        return new File(ctx.getFilesDir(), STORE_NAME);
    }

    private static JSONObject loadStore(Context ctx) {
        try {
            File f = storeFile(ctx);
            if (f.exists()) {
                String text;
                try (InputStream in = new FileInputStream(f)) {
                    text = readAll(in);
                }
                JSONObject st = new JSONObject(text);
                if (!st.has("records")) st.put("records", new JSONArray());
                if (!st.has("trash")) st.put("trash", new JSONArray());
                if (!st.has("tombstones")) st.put("tombstones", new JSONArray());
                if (!st.has("updatedAt")) st.put("updatedAt", 0L);
                return st;
            }
        } catch (Exception ignored) { }
        JSONObject st = new JSONObject();
        try {
            st.put("records", new JSONArray());
            st.put("trash", new JSONArray());
            st.put("tombstones", new JSONArray());
            st.put("updatedAt", 0L);
        } catch (Exception ignored) { }
        return st;
    }

    private static void saveStore(Context ctx, JSONObject st) {
        try {
            File f = storeFile(ctx);
            File tmp = new File(ctx.getFilesDir(), STORE_NAME + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(st.toString().getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            if (!tmp.renameTo(f)) {
                try (FileOutputStream out = new FileOutputStream(f)) {
                    out.write(st.toString().getBytes(StandardCharsets.UTF_8));
                }
                tmp.delete();
            }
        } catch (Exception ignored) { }
    }

    public static String getStoreJson(Context ctx) {
        synchronized (LOCK) {
            return loadStore(ctx).toString();
        }
    }

    // ---------- WebView 全量同步到镜像（合并，不盲目覆盖） ----------

    /**
     * payload: {records, trash, baseUpdatedAt}
     * baseUpdatedAt = WebView 上次合并到的镜像 updatedAt。
     * 镜像里 _syncAt 比 base 新的记录是 WebView 还没见过的原生改动，
     * 不能因为 WebView 全量列表里没有就删掉；其余缺失视为 WebView 已删除。
     * 返回合并后的镜像 JSON，WebView 再合并回 localStorage。
     */
    public static String syncFromWeb(Context ctx, String payload) {
        synchronized (LOCK) {
            JSONObject in;
            try {
                in = new JSONObject(payload == null ? "{}" : payload);
            } catch (Exception e) {
                return loadStore(ctx).toString();
            }
            JSONArray webRecords = in.optJSONArray("records");
            JSONArray webTrash = in.optJSONArray("trash");
            if (webRecords == null) webRecords = new JSONArray();
            if (webTrash == null) webTrash = new JSONArray();
            long base = in.optLong("baseUpdatedAt", 0L);

            JSONObject st = loadStore(ctx);
            List<JSONObject> mirrorRecords = toList(st.optJSONArray("records"));
            List<JSONObject> mirrorTrash = toList(st.optJSONArray("trash"));
            List<JSONObject> tombs = toList(st.optJSONArray("tombstones"));

            // WebView 空且从没合并过（清了缓存/重装）：不许把镜像清掉，
            // 等 WebView 先 getStore 拉回去再同步。
            if (webRecords.length() == 0 && webTrash.length() == 0 && base == 0L
                    && (!mirrorRecords.isEmpty() || !mirrorTrash.isEmpty())) {
                return st.toString();
            }

            Map<String, JSONObject> webById = indexRecords(toList(webRecords));
            Map<String, JSONObject> mirrorById = indexRecords(mirrorRecords);
            Map<String, Long> tombAt = new HashMap<>();
            for (JSONObject t : tombs) tombAt.put(t.optString("id"), t.optLong("at", 0L));

            long now = System.currentTimeMillis();
            Map<String, JSONObject> result = new LinkedHashMap<>();
            Set<String> clearedTombs = new HashSet<>();

            for (Map.Entry<String, JSONObject> e : webById.entrySet()) {
                String id = e.getKey();
                JSONObject web = e.getValue();
                Long tomb = tombAt.get(id);
                if (tomb != null && tomb > base) {
                    // 原生在 WebView 上次合并之后删了它，WebView 这份是旧副本。
                    continue;
                }
                if (tomb != null) clearedTombs.add(id); // WebView 已知删除又恢复/重加
                JSONObject mirror = mirrorById.get(id);
                if (mirror != null && mirror.optLong("_syncAt", 0L) > base
                        && mirror.optLong("_syncAt", 0L) > web.optLong("_syncAt", 0L)) {
                    result.put(id, mirror); // 原生较新
                } else {
                    result.put(id, web);
                }
            }
            List<JSONObject> newTombs = new ArrayList<>();
            for (Map.Entry<String, JSONObject> e : mirrorById.entrySet()) {
                String id = e.getKey();
                if (result.containsKey(id) || webById.containsKey(id)) continue;
                JSONObject mirror = e.getValue();
                if (base == 0L || mirror.optLong("_syncAt", 0L) > base) {
                    result.put(id, mirror); // WebView 还没见过的原生记录，保留
                } else {
                    // WebView 见过它、现在列表里没有 = 已在界面删除，留墓碑防复活。
                    JSONObject t = new JSONObject();
                    try {
                        t.put("id", id);
                        t.put("at", now);
                    } catch (Exception ignored) { }
                    newTombs.add(t);
                }
            }

            // 回收站合并：按 rec.id 取较新的一份；记录还在的不要回收站副本；
            // WebView 见过又清掉的旧条目不带回来。
            Map<String, JSONObject> trashById = new LinkedHashMap<>();
            for (JSONObject entry : toList(webTrash)) {
                String id = trashId(entry);
                if (id != null) trashById.put(id, entry);
            }
            for (JSONObject entry : mirrorTrash) {
                String id = trashId(entry);
                if (id == null) continue;
                JSONObject webEntry = trashById.get(id);
                if (webEntry != null) {
                    if (entry.optLong("at", 0L) > webEntry.optLong("at", 0L)) {
                        trashById.put(id, entry);
                    }
                } else if (base == 0L || entry.optLong("at", 0L) > base) {
                    trashById.put(id, entry);
                }
                // else：WebView 见过这条回收站记录又清掉了，不复活。
            }
            List<JSONObject> resultTrash = new ArrayList<>();
            for (Map.Entry<String, JSONObject> e : trashById.entrySet()) {
                if (!result.containsKey(e.getKey())) resultTrash.add(e.getValue());
            }
            sortTrash(resultTrash);
            if (resultTrash.size() > 500) resultTrash = resultTrash.subList(0, 500);

            List<JSONObject> resultTombs = new ArrayList<>();
            long tombCut = now - 180L * 86400000L;
            for (JSONObject t : tombs) {
                String id = t.optString("id");
                if (clearedTombs.contains(id) || result.containsKey(id)) continue;
                if (t.optLong("at", 0L) < tombCut) continue;
                resultTombs.add(t);
            }
            resultTombs.addAll(newTombs);
            if (resultTombs.size() > 1000) {
                resultTombs = resultTombs.subList(resultTombs.size() - 1000, resultTombs.size());
            }

            List<JSONObject> resultRecords = new ArrayList<>(result.values());
            sortRecords(resultRecords);

            JSONArray recArr = toArray(resultRecords);
            JSONArray trashArr = toArray(resultTrash);
            JSONArray tombArr = toArray(resultTombs);
            boolean same = recArr.toString().equals(st.optJSONArray("records") == null
                            ? "[]" : st.optJSONArray("records").toString())
                    && trashArr.toString().equals(st.optJSONArray("trash") == null
                            ? "[]" : st.optJSONArray("trash").toString())
                    && tombArr.toString().equals(st.optJSONArray("tombstones") == null
                            ? "[]" : st.optJSONArray("tombstones").toString());
            if (same && st.optLong("updatedAt", 0L) > 0L) {
                return st.toString(); // 没变化不推进 updatedAt，避免 WebView 来回合并
            }
            try {
                st.put("records", recArr);
                st.put("trash", trashArr);
                st.put("tombstones", tombArr);
                st.put("updatedAt", now);
            } catch (Exception ignored) { }
            saveStore(ctx, st);
            return st.toString();
        }
    }

    // ---------- 收件箱执行 ----------

    /**
     * 读 Download/oral-inbox.json 并执行。有内容且执行完返回 ack JSON；
     * 没内容/还没写完返回 null。
     */
    public static String processInbox(Context ctx) {
        synchronized (LOCK) {
            String content = readDownload(ctx, INBOX_NAME);
            if (content == null || content.trim().isEmpty()) return null;
            return executeLocked(ctx, content, true);
        }
    }

    /**
     * receiver/provider 直接带内容进来时用：先尽量写进收件箱文件保持协议一致，
     * 写不进去也直接执行这份内容，保证同步回执。
     */
    public static String processContent(Context ctx, String content) {
        if (content == null || content.trim().isEmpty()) return processInbox(ctx);
        synchronized (LOCK) {
            writeDownload(ctx, INBOX_NAME, content);
            String ack = executeLocked(ctx, content, false);
            return ack;
        }
    }

    private static String executeLocked(Context ctx, String content, boolean deferBadJson) {
        String trimmed = content.trim();
        JSONArray list = new JSONArray();
        JSONArray commands = new JSONArray();
        try {
            if (trimmed.startsWith("[")) {
                list = new JSONArray(trimmed);
            } else {
                JSONObject data = new JSONObject(trimmed);
                JSONArray r = data.optJSONArray("records");
                JSONArray c = data.optJSONArray("commands");
                if (r != null) list = r;
                if (c != null) commands = c;
            }
        } catch (Exception e) {
            String hash = sha256(content);
            long now = System.currentTimeMillis();
            if (deferBadJson) {
                if (!hash.equals(badHash)) {
                    badHash = hash;
                    badSince = now;
                    return null; // 可能还没写完，下一轮再看
                }
                if (now - badSince < 3000L) return null;
            }
            badHash = null;
            JSONObject ack = buildAck(new JSONArray(),
                    singleError("收件箱内容不是有效 JSON"), new JSONObject());
            writeDownload(ctx, ACK_NAME, ack.toString());
            clearInboxIfUnchanged(ctx, content);
            return ack.toString();
        }
        badHash = null;
        if (list.length() == 0 && commands.length() == 0) {
            clearInboxIfUnchanged(ctx, content);
            return null;
        }

        JSONObject st = loadStore(ctx);
        String hash = sha256(content);
        // 同一份收件箱内容重复出现（清空失败/对方重发）不重复执行，
        // 尤其收款指令不能收两次；直接重写上次回执。
        if (hash.equals(st.optString("lastInboxHash", ""))
                && !st.optString("lastAck", "").isEmpty()) {
            String ack = st.optString("lastAck");
            writeDownload(ctx, ACK_NAME, ack);
            clearInboxIfUnchanged(ctx, content);
            return ack;
        }

        List<JSONObject> records = toList(st.optJSONArray("records"));
        List<JSONObject> trash = toList(st.optJSONArray("trash"));
        List<JSONObject> tombs = toList(st.optJSONArray("tombstones"));
        long now = System.currentTimeMillis();

        JSONArray addedIds = new JSONArray();
        JSONArray errors = new JSONArray();
        JSONObject results = new JSONObject();
        boolean changed = false;

        Map<String, JSONObject> byId = indexRecords(records);
        for (int i = 0; i < list.length(); i++) {
            JSONObject item = list.optJSONObject(i);
            if (item == null || strVal(item, "id") == null
                    || strVal(item, "name") == null || strVal(item, "name").trim().isEmpty()
                    || strVal(item, "treatment") == null
                    || strVal(item, "treatment").trim().isEmpty()) {
                errors.put("记录缺姓名或治疗项目，已跳过");
                continue;
            }
            String id = strVal(item, "id");
            if (byId.containsKey(id)) {
                addedIds.put(id); // 已录入过，按成功回执（幂等）
                continue;
            }
            JSONObject rec = normalizeRecord(item, now);
            records.add(0, rec);
            byId.put(id, rec);
            addedIds.put(id);
            // 同 id 删过又重新录入：清掉墓碑
            tombs.removeIf(t -> id.equals(t.optString("id")));
            changed = true;
        }

        for (int i = 0; i < commands.length(); i++) {
            JSONObject cmd = commands.optJSONObject(i);
            if (cmd == null) continue;
            String cid = strVal(cmd, "cid");
            String op = strVal(cmd, "op");
            if (cid == null || op == null) continue;
            try {
                CmdResult res = runCommand(records, trash, tombs, cmd, now);
                results.put(cid, res.result);
                if (res.changed) changed = true;
            } catch (Exception e) {
                JSONObject err = new JSONObject();
                try {
                    err.put("ok", false);
                    err.put("message", "指令执行出错：" + e.getMessage());
                    results.put(cid, err);
                } catch (Exception ignored) { }
            }
        }

        if (changed) {
            sortRecords(records);
            sortTrash(trash);
            if (trash.size() > 500) trash = new ArrayList<>(trash.subList(0, 500));
        }
        JSONObject ack = buildAck(addedIds, errors, results);
        try {
            st.put("records", toArray(records));
            st.put("trash", toArray(trash));
            st.put("tombstones", toArray(tombs));
            if (changed) st.put("updatedAt", now);
            st.put("lastInboxHash", hash);
            st.put("lastAck", ack.toString());
        } catch (Exception ignored) { }
        // 先落镜像再写回执：中途崩了重跑同一份收件箱会命中哈希去重，不重复收款。
        saveStore(ctx, st);
        writeDownload(ctx, ACK_NAME, ack.toString());
        clearInboxIfUnchanged(ctx, content);
        return ack.toString();
    }

    private static void clearInboxIfUnchanged(Context ctx, String processed) {
        String current = readDownload(ctx, INBOX_NAME);
        if (current == null || current.equals(processed)) {
            writeDownload(ctx, INBOX_NAME, "");
        }
        // 内容变了说明对方已写下一份，留给下一轮轮询，别清掉。
    }

    private static JSONObject buildAck(JSONArray ids, JSONArray errors, JSONObject results) {
        JSONObject ack = new JSONObject();
        try {
            ack.put("ids", ids);
            ack.put("errors", errors);
            ack.put("results", results);
            ack.put("at", isoNow());
        } catch (Exception ignored) { }
        return ack;
    }

    private static JSONArray singleError(String msg) {
        JSONArray a = new JSONArray();
        a.put(msg);
        return a;
    }

    // ---------- 记录规范化（对照 www checkInbox） ----------

    private static JSONObject normalizeRecord(JSONObject item, long now) {
        JSONObject rec = new JSONObject();
        String name = strVal(item, "name").trim();
        double amount = item.optDouble("amount", 0.0);
        if (Double.isNaN(amount)) amount = 0.0;
        String createdAt = strVal(item, "createdAt");
        if (createdAt == null || createdAt.isEmpty()) {
            createdAt = todayStr() + " " + timeStr();
        }
        try {
            rec.put("id", strVal(item, "id"));
            rec.put("name", name);
            rec.put("initials", getNameInitials(name));
            rec.put("phone", strVal(item, "phone") == null ? "" : strVal(item, "phone"));
            rec.put("gender", strVal(item, "gender") == null ? "" : strVal(item, "gender"));
            String age = strVal(item, "age");
            rec.put("age", age == null ? "" : age);
            rec.put("teeth", normalizeTeeth(item.optJSONArray("teeth")));
            JSONArray groups = item.optJSONArray("planGroups");
            rec.put("planGroups", groups == null ? new JSONArray() : deepCopy(groups));
            rec.put("treatment", strVal(item, "treatment").trim());
            rec.put("amount", round2(amount));
            String ym = createdAt.length() >= 7 ? createdAt.substring(0, 7) : todayStr().substring(0, 7);
            rec.put("yearMonth", ym);
            rec.put("createdAt", createdAt);
            if (item.optBoolean("anon", false)) rec.put("anon", true);
            JSONArray payLog = item.optJSONArray("payLog");
            if (payLog != null) rec.put("payLog", deepCopy(payLog));
            if (item.has("paid") && !item.isNull("paid")
                    && item.optDouble("paid", 0.0) < amount) {
                rec.put("paid", round2(item.optDouble("paid", 0.0)));
            }
            rec.put("_syncAt", now);
        } catch (Exception ignored) { }
        return rec;
    }

    private static JSONArray normalizeTeeth(JSONArray teeth) {
        List<Integer> nums = new ArrayList<>();
        if (teeth != null) {
            for (int i = 0; i < teeth.length(); i++) {
                int n = (int) Math.round(teeth.optDouble(i, 0.0));
                if (n >= 11 && n <= 85) nums.add(n);
            }
        }
        Collections.sort(nums);
        JSONArray out = new JSONArray();
        for (int n : nums) out.put(n);
        return out;
    }

    // ---------- 指令执行（对照 www runInboxCommand） ----------

    private static final class CmdResult {
        final JSONObject result;
        final boolean changed;
        CmdResult(JSONObject result, boolean changed) {
            this.result = result;
            this.changed = changed;
        }
    }

    private static CmdResult runCommand(List<JSONObject> records, List<JSONObject> trash,
                                        List<JSONObject> tombs, JSONObject cmd, long now)
            throws Exception {
        String op = strVal(cmd, "op");
        if ("query".equals(op)) {
            String kw = strVal(cmd, "keyword");
            kw = kw == null ? "" : kw.toLowerCase(Locale.ROOT);
            String month = strVal(cmd, "month");
            boolean owedOnly = cmd.optBoolean("owedOnly", false);
            List<JSONObject> matched = new ArrayList<>();
            for (JSONObject r : records) {
                if (month != null && !month.equals(monthOf(r))) continue;
                if (owedOnly && owedOf(r) <= 0) continue;
                if (!kw.isEmpty()) {
                    StringBuilder hay = new StringBuilder();
                    hay.append(r.optString("name")).append(' ');
                    String initials = r.optString("initials");
                    hay.append(initials.isEmpty() ? getNameInitials(r.optString("name")) : initials)
                            .append(' ');
                    hay.append(r.optString("phone")).append(' ');
                    hay.append(strVal(r, "age") == null ? "" : strVal(r, "age")).append(' ');
                    JSONArray teeth = r.optJSONArray("teeth");
                    if (teeth != null) {
                        for (int i = 0; i < teeth.length(); i++) {
                            hay.append(teeth.optInt(i)).append(' ');
                        }
                    }
                    hay.append(r.optString("treatment")).append(' ');
                    JSONArray groups = r.optJSONArray("planGroups");
                    if (groups != null) {
                        for (int i = 0; i < groups.length(); i++) {
                            JSONObject g = groups.optJSONObject(i);
                            if (g != null) hay.append(g.optString("treatment")).append(' ');
                        }
                    }
                    if (!hay.toString().toLowerCase(Locale.ROOT).contains(kw)) continue;
                }
                matched.add(r);
            }
            int limit = (int) Math.min(Math.max(
                    cmd.has("limit") ? cmd.optDouble("limit", 20) : 20, 1), 50);
            JSONArray out = new JSONArray();
            for (int i = 0; i < Math.min(limit, matched.size()); i++) {
                out.put(summary(matched.get(i)));
            }
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("total", matched.size());
            res.put("records", out);
            res.put("message", "查到 " + matched.size() + " 条"
                    + (matched.size() > limit ? "，先返回前 " + limit + " 条" : ""));
            return new CmdResult(res, false);
        }
        if ("stats".equals(op)) {
            String month = strVal(cmd, "month");
            if (month == null || month.isEmpty()) month = todayStr().substring(0, 7);
            String today = todayStr();
            JSONObject cats = new JSONObject();
            for (JSONObject r : records) {
                if (!month.equals(monthOf(r))) continue;
                for (String c : recCats(r)) {
                    cats.put(c, cats.optInt(c, 0) + 1);
                }
            }
            JSONObject m = agg(records, month, null);
            JSONObject t = agg(records, null, today);
            JSONObject all = agg(records, null, null);
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("month", month);
            res.put("monthStats", m);
            res.put("todayStats", t);
            res.put("allStats", all);
            res.put("categories", cats);
            res.put("message", month + " 接诊 " + m.optInt("count") + " 人次，收入 ¥"
                    + money(m.optDouble("total")) + "，欠款 ¥" + money(m.optDouble("owed"))
                    + "（" + m.optInt("owedCount") + " 条）；今日 " + t.optInt("count")
                    + " 人次 ¥" + money(t.optDouble("total")) + "；累计 " + all.optInt("count")
                    + " 人次 ¥" + money(all.optDouble("total")) + "，总欠款 ¥"
                    + money(all.optDouble("owed")) + "（" + all.optInt("owedCount") + " 条）");
            return new CmdResult(res, false);
        }

        List<JSONObject> found = findRecords(records, cmd);
        if (found.isEmpty()) {
            JSONObject res = new JSONObject();
            res.put("ok", false);
            res.put("message", "没找到这条记录，请核对姓名和就诊日期。");
            return new CmdResult(res, false);
        }
        if (found.size() > 1) {
            JSONArray candidates = new JSONArray();
            for (int i = 0; i < Math.min(10, found.size()); i++) {
                candidates.put(summary(found.get(i)));
            }
            JSONObject res = new JSONObject();
            res.put("ok", false);
            res.put("ambiguous", true);
            res.put("candidates", candidates);
            res.put("message", "匹配到 " + found.size()
                    + " 条记录，没有执行。请让用户选一条（带就诊日期或 id）再试。");
            return new CmdResult(res, false);
        }
        JSONObject r = found.get(0);

        if ("update".equals(op)) {
            JSONObject f = cmd.optJSONObject("fields");
            if (f == null) f = new JSONObject();
            String[] textKeys = {"name", "phone", "gender", "age", "treatment"};
            for (String k : textKeys) {
                String v = strVal(f, k);
                if (v != null) r.put(k, v);
            }
            if (f.optJSONArray("teeth") != null) {
                r.put("teeth", normalizeTeeth(f.optJSONArray("teeth")));
            }
            if (f.optJSONArray("planGroups") != null) {
                r.put("planGroups", deepCopy(f.optJSONArray("planGroups")));
            }
            if (f.has("amount") && !f.isNull("amount")) {
                r.put("amount", round2(f.optDouble("amount", 0.0)));
            }
            if (f.has("paid")) {
                if (f.isNull("paid") || f.optDouble("paid", 0.0) >= r.optDouble("amount", 0.0)) {
                    r.remove("paid");
                } else {
                    r.put("paid", round2(f.optDouble("paid", 0.0)));
                }
            }
            String date = strVal(f, "date");
            if (date != null && !date.isEmpty()) {
                String old = r.optString("createdAt");
                String time = old.length() > 11 ? old.substring(11) : "00:00:00";
                r.put("createdAt", date + " " + time);
                r.put("yearMonth", date.length() >= 7 ? date.substring(0, 7) : date);
            }
            r.put("initials", getNameInitials(r.optString("name")));
            r.put("_syncAt", now);
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("changed", true);
            res.put("record", summary(r));
            res.put("message", "已修改：" + r.optString("name") + " "
                    + r.optString("treatment") + " ¥" + money(r.optDouble("amount")));
            return new CmdResult(res, true);
        }
        if ("delete".equals(op)) {
            records.remove(r);
            JSONObject entry = new JSONObject();
            entry.put("rec", r);
            entry.put("at", now);
            trash.add(0, entry);
            String id = r.optString("id");
            tombs.removeIf(t -> id.equals(t.optString("id")));
            JSONObject tomb = new JSONObject();
            tomb.put("id", id);
            tomb.put("at", now);
            tombs.add(tomb);
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("changed", true);
            res.put("record", summary(r));
            res.put("message", "已删除：" + r.optString("name") + " "
                    + r.optString("treatment") + " ¥" + money(r.optDouble("amount"))
                    + "（在最近删除里可恢复）");
            return new CmdResult(res, true);
        }
        if ("pay".equals(op)) {
            double owed = owedOf(r);
            if (owed <= 0) {
                JSONObject res = new JSONObject();
                res.put("ok", false);
                res.put("record", summary(r));
                res.put("message", r.optString("name") + " 这条没有欠款，不用收款。");
                return new CmdResult(res, false);
            }
            double a = cmd.optBoolean("payAll", false) ? owed : cmd.optDouble("amount", 0.0);
            if (!(a > 0)) {
                JSONObject res = new JSONObject();
                res.put("ok", false);
                res.put("message", "收款金额不对，请确认本次收多少。");
                return new CmdResult(res, false);
            }
            if (a > owed) a = owed;
            r.put("paid", round2(r.optDouble("paid", 0.0) + a));
            JSONArray payLog = r.optJSONArray("payLog");
            if (payLog == null) {
                payLog = new JSONArray();
                r.put("payLog", payLog);
            }
            JSONObject log = new JSONObject();
            log.put("t", todayStr() + " " + timeStr().substring(0, 5));
            log.put("a", round2(a));
            payLog.put(log);
            r.put("_syncAt", now);
            double left = owedOf(r);
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("changed", true);
            res.put("record", summary(r));
            res.put("message", "已收 " + r.optString("name") + " ¥" + money(a)
                    + (left > 0 ? "，还欠 ¥" + money(left) : "，已收清"));
            return new CmdResult(res, true);
        }
        JSONObject res = new JSONObject();
        res.put("ok", false);
        res.put("message", "不认识的指令：" + op);
        return new CmdResult(res, false);
    }

    private static List<JSONObject> findRecords(List<JSONObject> records, JSONObject cmd) {
        String id = strVal(cmd, "id");
        List<JSONObject> out = new ArrayList<>();
        if (id != null && !id.isEmpty()) {
            for (JSONObject r : records) {
                if (id.equals(r.optString("id"))) out.add(r);
            }
            return out;
        }
        String matchName = strVal(cmd, "matchName");
        String matchDate = strVal(cmd, "matchDate");
        for (JSONObject r : records) {
            if (matchName != null && !matchName.equals(r.optString("name"))) continue;
            if (matchDate != null) {
                String created = r.optString("createdAt");
                String date = created.length() >= 10 ? created.substring(0, 10) : created;
                if (!matchDate.equals(date)) continue;
            }
            out.add(r);
        }
        return out;
    }

    private static JSONObject agg(List<JSONObject> records, String month, String day)
            throws Exception {
        int count = 0;
        int owedCount = 0;
        double total = 0.0;
        double owed = 0.0;
        for (JSONObject r : records) {
            if (month != null && !month.equals(monthOf(r))) continue;
            if (day != null) {
                String created = r.optString("createdAt");
                String date = created.length() >= 10 ? created.substring(0, 10) : created;
                if (!day.equals(date)) continue;
            }
            count++;
            total += r.optDouble("amount", 0.0);
            double o = owedOf(r);
            owed += o;
            if (o > 0) owedCount++;
        }
        JSONObject out = new JSONObject();
        out.put("count", count);
        out.put("total", round2(total));
        out.put("owed", round2(owed));
        out.put("owedCount", owedCount);
        return out;
    }

    private static JSONObject summary(JSONObject r) throws Exception {
        JSONObject s = new JSONObject();
        s.put("id", r.optString("id"));
        s.put("name", r.optString("name"));
        s.put("phone", r.optString("phone"));
        s.put("gender", r.optString("gender"));
        String age = strVal(r, "age");
        s.put("age", age == null ? "" : age);
        JSONArray teeth = r.optJSONArray("teeth");
        s.put("teeth", teeth == null ? new JSONArray() : deepCopy(teeth));
        JSONArray groups = r.optJSONArray("planGroups");
        s.put("planGroups", groups == null ? new JSONArray() : deepCopy(groups));
        s.put("treatment", r.optString("treatment"));
        s.put("amount", r.optDouble("amount", 0.0));
        if (r.has("paid") && !r.isNull("paid")) {
            s.put("paid", r.optDouble("paid", 0.0));
        } else {
            s.put("paid", JSONObject.NULL);
        }
        s.put("owed", owedOf(r));
        String created = r.optString("createdAt");
        s.put("date", created.length() >= 10 ? created.substring(0, 10) : created);
        s.put("createdAt", created);
        s.put("anon", r.optBoolean("anon", false));
        JSONArray payLog = r.optJSONArray("payLog");
        s.put("payLog", payLog == null ? new JSONArray() : deepCopy(payLog));
        return s;
    }

    private static double owedOf(JSONObject r) {
        if (r == null || !r.has("paid") || r.isNull("paid")) return 0.0;
        double o = r.optDouble("amount", 0.0) - r.optDouble("paid", 0.0);
        return o > 0.004 ? round2(o) : 0.0;
    }

    private static String monthOf(JSONObject r) {
        String ym = r.optString("yearMonth");
        if (!ym.isEmpty()) return ym;
        String created = r.optString("createdAt");
        return created.length() >= 7 ? created.substring(0, 7) : created;
    }

    // ---------- 治疗分类（对照 www classifySeg/textCats/recCats） ----------

    private static String classifySeg(String t) {
        String s = t == null ? "" : t;
        String lower = s.toLowerCase(Locale.ROOT);
        if (s.contains("修复") || s.contains("烤瓷") || s.contains("普烤")
                || lower.contains("3d") || s.contains("无铍") || s.contains("全瓷")
                || s.contains("冠") || s.contains("桥") || s.contains("贴面")
                || s.contains("嵌体")) {
            return "修复";
        }
        if (s.contains("拔")) return "拔牙";
        if (s.contains("补") || s.contains("树脂")) return "补牙";
        if (s.contains("根管") || s.contains("治疗") || s.contains("牙髓")
                || s.contains("根充")) {
            return "治疗";
        }
        return "其他";
    }

    private static List<String> textCats(String t) {
        List<String> out = new ArrayList<>();
        String[] segs = (t == null ? "" : t).split("[、；;,，\\\\/+＋\\s]+");
        for (String sg : segs) {
            if (sg.isEmpty()) continue;
            String c = classifySeg(sg);
            if (!out.contains(c)) out.add(c);
        }
        if (out.isEmpty()) out.add("其他");
        return out;
    }

    private static List<String> recCats(JSONObject r) {
        List<String> out = new ArrayList<>();
        JSONArray groups = r.optJSONArray("planGroups");
        if (groups != null && groups.length() > 0) {
            for (int i = 0; i < groups.length(); i++) {
                JSONObject g = groups.optJSONObject(i);
                if (g == null) continue;
                for (String c : textCats(g.optString("treatment"))) {
                    if (!out.contains(c)) out.add(c);
                }
            }
        } else {
            out = textCats(r.optString("treatment"));
        }
        return out;
    }

    // ---------- 拼音首字母（对照 www getNameInitials） ----------

    private static final String[][] PY_BOUNDARY = {
            {"A", "阿"}, {"B", "芭"}, {"C", "擦"}, {"D", "搭"}, {"E", "蛾"},
            {"F", "发"}, {"G", "噶"}, {"H", "哈"}, {"J", "击"}, {"K", "喀"},
            {"L", "垃"}, {"M", "妈"}, {"N", "拿"}, {"O", "哦"}, {"P", "啪"},
            {"Q", "期"}, {"R", "然"}, {"S", "撒"}, {"T", "塌"}, {"W", "挖"},
            {"X", "昔"}, {"Y", "压"}, {"Z", "匝"}
    };
    private static final Map<String, String> POLY_SURNAMES = new HashMap<>();
    static {
        POLY_SURNAMES.put("曾","Z"); POLY_SURNAMES.put("沈","S"); POLY_SURNAMES.put("单","S"); POLY_SURNAMES.put("解","X"); POLY_SURNAMES.put("查","Z"); POLY_SURNAMES.put("仇","Q"); 
        POLY_SURNAMES.put("区","O"); POLY_SURNAMES.put("朴","P"); POLY_SURNAMES.put("繁","P"); POLY_SURNAMES.put("缪","M"); POLY_SURNAMES.put("尉","Y"); POLY_SURNAMES.put("万","W"); 
        POLY_SURNAMES.put("乐","Y"); POLY_SURNAMES.put("翟","Z"); POLY_SURNAMES.put("覃","Q"); POLY_SURNAMES.put("折","S"); POLY_SURNAMES.put("种","C"); POLY_SURNAMES.put("盖","G"); 
        POLY_SURNAMES.put("阚","K"); POLY_SURNAMES.put("晏","Y"); POLY_SURNAMES.put("彭","P"); POLY_SURNAMES.put("肖","X"); POLY_SURNAMES.put("萧","X"); POLY_SURNAMES.put("闫","Y"); 
        POLY_SURNAMES.put("薛","X"); POLY_SURNAMES.put("邓","D"); POLY_SURNAMES.put("冯","F"); POLY_SURNAMES.put("程","C"); POLY_SURNAMES.put("曹","C"); POLY_SURNAMES.put("袁","Y"); 
        POLY_SURNAMES.put("许","X"); POLY_SURNAMES.put("傅","F"); POLY_SURNAMES.put("吕","L"); POLY_SURNAMES.put("苏","S"); POLY_SURNAMES.put("卢","L"); POLY_SURNAMES.put("蒋","J"); 
        POLY_SURNAMES.put("蔡","C"); POLY_SURNAMES.put("贾","J"); POLY_SURNAMES.put("丁","D"); POLY_SURNAMES.put("魏","W"); POLY_SURNAMES.put("叶","Y"); POLY_SURNAMES.put("阎","Y"); 
        POLY_SURNAMES.put("余","Y"); POLY_SURNAMES.put("潘","P"); POLY_SURNAMES.put("杜","D"); POLY_SURNAMES.put("戴","D"); POLY_SURNAMES.put("夏","X"); POLY_SURNAMES.put("钟","Z"); 
        POLY_SURNAMES.put("汪","W"); POLY_SURNAMES.put("田","T"); POLY_SURNAMES.put("任","R"); POLY_SURNAMES.put("姜","J"); POLY_SURNAMES.put("范","F"); POLY_SURNAMES.put("方","F"); 
        POLY_SURNAMES.put("石","S"); POLY_SURNAMES.put("姚","Y"); POLY_SURNAMES.put("谭","T"); POLY_SURNAMES.put("廖","L"); POLY_SURNAMES.put("邹","Z"); POLY_SURNAMES.put("熊","X"); 
        POLY_SURNAMES.put("金","J"); POLY_SURNAMES.put("陆","L"); POLY_SURNAMES.put("郝","H"); POLY_SURNAMES.put("孔","K"); POLY_SURNAMES.put("白","B"); POLY_SURNAMES.put("崔","C"); 
        POLY_SURNAMES.put("康","K"); POLY_SURNAMES.put("毛","M"); POLY_SURNAMES.put("邱","Q"); POLY_SURNAMES.put("秦","Q"); POLY_SURNAMES.put("江","J"); POLY_SURNAMES.put("史","S"); 
        POLY_SURNAMES.put("顾","G"); POLY_SURNAMES.put("侯","H"); POLY_SURNAMES.put("邵","S"); POLY_SURNAMES.put("孟","M"); POLY_SURNAMES.put("龙","L"); POLY_SURNAMES.put("段","D"); 
        POLY_SURNAMES.put("雷","L"); POLY_SURNAMES.put("钱","Q"); POLY_SURNAMES.put("汤","T"); POLY_SURNAMES.put("尹","Y"); POLY_SURNAMES.put("黎","L"); POLY_SURNAMES.put("易","Y"); 
        POLY_SURNAMES.put("常","C"); POLY_SURNAMES.put("武","W"); POLY_SURNAMES.put("乔","Q"); POLY_SURNAMES.put("贺","H"); POLY_SURNAMES.put("赖","L"); POLY_SURNAMES.put("龚","G"); 
        POLY_SURNAMES.put("文","W"); POLY_SURNAMES.put("庞","P"); POLY_SURNAMES.put("樊","F"); POLY_SURNAMES.put("兰","L"); POLY_SURNAMES.put("殷","Y"); POLY_SURNAMES.put("施","S"); 
        POLY_SURNAMES.put("陶","T"); POLY_SURNAMES.put("洪","H"); POLY_SURNAMES.put("安","A"); POLY_SURNAMES.put("颜","Y"); POLY_SURNAMES.put("倪","N"); POLY_SURNAMES.put("严","Y"); 
        POLY_SURNAMES.put("牛","N"); POLY_SURNAMES.put("温","W"); POLY_SURNAMES.put("芦","L"); POLY_SURNAMES.put("季","J"); POLY_SURNAMES.put("俞","Y"); POLY_SURNAMES.put("章","Z"); 
        POLY_SURNAMES.put("鲁","L"); POLY_SURNAMES.put("葛","G"); POLY_SURNAMES.put("伍","W"); POLY_SURNAMES.put("韦","W"); POLY_SURNAMES.put("申","S"); POLY_SURNAMES.put("尤","Y"); 
        POLY_SURNAMES.put("毕","B"); POLY_SURNAMES.put("聂","N"); POLY_SURNAMES.put("丛","C"); POLY_SURNAMES.put("焦","J"); POLY_SURNAMES.put("向","X"); POLY_SURNAMES.put("柳","L"); 
        POLY_SURNAMES.put("邢","X"); POLY_SURNAMES.put("路","L"); POLY_SURNAMES.put("岳","Y"); POLY_SURNAMES.put("齐","Q"); POLY_SURNAMES.put("沿","Y"); POLY_SURNAMES.put("梅","M"); 
        POLY_SURNAMES.put("莫","M"); POLY_SURNAMES.put("庄","Z"); POLY_SURNAMES.put("辛","X"); POLY_SURNAMES.put("管","G"); POLY_SURNAMES.put("祝","Z"); POLY_SURNAMES.put("左","Z"); 
        POLY_SURNAMES.put("涂","T"); POLY_SURNAMES.put("谷","G"); POLY_SURNAMES.put("祁","Q"); POLY_SURNAMES.put("时","S"); POLY_SURNAMES.put("舒","S"); POLY_SURNAMES.put("耿","G"); 
        POLY_SURNAMES.put("牟","M"); POLY_SURNAMES.put("卜","B"); POLY_SURNAMES.put("詹","Z"); POLY_SURNAMES.put("关","G"); POLY_SURNAMES.put("苗","M"); POLY_SURNAMES.put("凌","L"); 
        POLY_SURNAMES.put("费","F"); POLY_SURNAMES.put("纪","J"); POLY_SURNAMES.put("靳","J"); POLY_SURNAMES.put("盛","S"); POLY_SURNAMES.put("童","T"); POLY_SURNAMES.put("欧","O"); 
        POLY_SURNAMES.put("甄","Z"); POLY_SURNAMES.put("项","X"); POLY_SURNAMES.put("曲","Q"); POLY_SURNAMES.put("成","C"); POLY_SURNAMES.put("游","Y"); POLY_SURNAMES.put("阳","Y"); 
        POLY_SURNAMES.put("裴","P"); POLY_SURNAMES.put("席","X"); POLY_SURNAMES.put("卫","W"); POLY_SURNAMES.put("屈","Q"); POLY_SURNAMES.put("鲍","B"); POLY_SURNAMES.put("位","W"); 
        POLY_SURNAMES.put("霍","H"); POLY_SURNAMES.put("翁","W"); POLY_SURNAMES.put("隋","S"); POLY_SURNAMES.put("植","Z"); POLY_SURNAMES.put("甘","G"); POLY_SURNAMES.put("景","J"); 
        POLY_SURNAMES.put("薄","B"); POLY_SURNAMES.put("包","B"); POLY_SURNAMES.put("司","S"); POLY_SURNAMES.put("柏","B"); POLY_SURNAMES.put("宁","N"); POLY_SURNAMES.put("柯","K"); 
        POLY_SURNAMES.put("阮","R"); POLY_SURNAMES.put("桂","G"); POLY_SURNAMES.put("闵","M"); POLY_SURNAMES.put("强","Q"); POLY_SURNAMES.put("柴","C"); POLY_SURNAMES.put("华","H"); 
        POLY_SURNAMES.put("车","C"); POLY_SURNAMES.put("冉","R"); POLY_SURNAMES.put("房","F"); POLY_SURNAMES.put("边","B"); POLY_SURNAMES.put("辜","G"); POLY_SURNAMES.put("吉","J"); 
        POLY_SURNAMES.put("饶","R"); POLY_SURNAMES.put("刁","D"); POLY_SURNAMES.put("瞿","Q"); POLY_SURNAMES.put("戚","Q"); POLY_SURNAMES.put("丘","Q"); POLY_SURNAMES.put("古","G"); 
        POLY_SURNAMES.put("米","M"); POLY_SURNAMES.put("池","C"); POLY_SURNAMES.put("滕","T"); POLY_SURNAMES.put("晋","J"); POLY_SURNAMES.put("苑","Y"); POLY_SURNAMES.put("邬","W"); 
        POLY_SURNAMES.put("臧","Z"); POLY_SURNAMES.put("畅","C"); POLY_SURNAMES.put("宫","G"); POLY_SURNAMES.put("来","L"); POLY_SURNAMES.put("苟","G"); POLY_SURNAMES.put("全","Q"); 
        POLY_SURNAMES.put("褚","C"); POLY_SURNAMES.put("廉","L"); POLY_SURNAMES.put("娄","L"); POLY_SURNAMES.put("符","F"); POLY_SURNAMES.put("奚","X"); POLY_SURNAMES.put("木","M"); 
        POLY_SURNAMES.put("穆","M"); POLY_SURNAMES.put("党","D"); POLY_SURNAMES.put("燕","Y"); POLY_SURNAMES.put("郎","L"); POLY_SURNAMES.put("邸","D"); POLY_SURNAMES.put("冀","J"); 
        POLY_SURNAMES.put("谈","T"); POLY_SURNAMES.put("姬","J"); POLY_SURNAMES.put("屠","T"); POLY_SURNAMES.put("连","L"); POLY_SURNAMES.put("郜","G"); POLY_SURNAMES.put("栾","L"); 
        POLY_SURNAMES.put("郁","Y"); POLY_SURNAMES.put("商","S"); POLY_SURNAMES.put("蒙","M"); POLY_SURNAMES.put("计","J"); POLY_SURNAMES.put("喻","Y"); POLY_SURNAMES.put("揭","J"); 
        POLY_SURNAMES.put("窦","D"); POLY_SURNAMES.put("迟","C"); POLY_SURNAMES.put("宇","Y"); POLY_SURNAMES.put("敖","A"); POLY_SURNAMES.put("糜","M"); POLY_SURNAMES.put("帅","S"); 
        POLY_SURNAMES.put("英","Y"); POLY_SURNAMES.put("仰","Y"); POLY_SURNAMES.put("冷","L"); POLY_SURNAMES.put("卓","Z"); POLY_SURNAMES.put("花","H"); POLY_SURNAMES.put("艾","A"); 
        POLY_SURNAMES.put("蓝","L"); POLY_SURNAMES.put("都","D"); POLY_SURNAMES.put("巩","G"); POLY_SURNAMES.put("稽","J"); POLY_SURNAMES.put("井","J"); POLY_SURNAMES.put("练","L"); 
        POLY_SURNAMES.put("仲","Z"); POLY_SURNAMES.put("虞","Y"); POLY_SURNAMES.put("卞","B"); POLY_SURNAMES.put("封","F"); POLY_SURNAMES.put("竺","Z"); POLY_SURNAMES.put("冼","X"); 
        POLY_SURNAMES.put("原","Y"); POLY_SURNAMES.put("官","G"); POLY_SURNAMES.put("衣","Y"); POLY_SURNAMES.put("楚","C"); POLY_SURNAMES.put("佟","T"); POLY_SURNAMES.put("栗","L"); 
        POLY_SURNAMES.put("匡","K"); POLY_SURNAMES.put("宗","Z"); POLY_SURNAMES.put("应","Y"); POLY_SURNAMES.put("台","T"); POLY_SURNAMES.put("巫","W"); POLY_SURNAMES.put("鞠","J"); 
        POLY_SURNAMES.put("僧","S"); POLY_SURNAMES.put("桑","S"); POLY_SURNAMES.put("荆","J"); POLY_SURNAMES.put("谌","C"); POLY_SURNAMES.put("银","Y"); POLY_SURNAMES.put("扬","Y"); 
        POLY_SURNAMES.put("明","M"); POLY_SURNAMES.put("沙","S"); POLY_SURNAMES.put("伏","F"); POLY_SURNAMES.put("岑","C"); POLY_SURNAMES.put("习","X"); POLY_SURNAMES.put("胥","X"); 
        POLY_SURNAMES.put("保","B"); POLY_SURNAMES.put("和","H"); POLY_SURNAMES.put("蔺","L"); 
    }

    private static String getNameInitials(String name) {
        if (name == null || name.isEmpty()) return "";
        Collator collator = Collator.getInstance(Locale.CHINA);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            String s = String.valueOf(ch);
            if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9')) {
                sb.append(Character.toUpperCase(ch));
            } else if (POLY_SURNAMES.containsKey(s)) {
                sb.append(POLY_SURNAMES.get(s));
            } else if (ch >= 0x4e00 && ch <= 0x9fa5) {
                for (int j = PY_BOUNDARY.length - 1; j >= 0; j--) {
                    if (collator.compare(s, PY_BOUNDARY[j][1]) >= 0) {
                        sb.append(PY_BOUNDARY[j][0]);
                        break;
                    }
                }
            }
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    // ---------- 小工具 ----------

    private static List<JSONObject> toList(JSONArray arr) {
        List<JSONObject> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null) out.add(o);
        }
        return out;
    }

    private static JSONArray toArray(List<JSONObject> list) {
        JSONArray arr = new JSONArray();
        for (JSONObject o : list) arr.put(o);
        return arr;
    }

    private static Map<String, JSONObject> indexRecords(List<JSONObject> records) {
        Map<String, JSONObject> map = new LinkedHashMap<>();
        for (JSONObject r : records) {
            String id = r.optString("id");
            if (!id.isEmpty()) map.put(id, r);
        }
        return map;
    }

    private static String trashId(JSONObject entry) {
        JSONObject rec = entry.optJSONObject("rec");
        if (rec == null) return null;
        String id = rec.optString("id");
        return id.isEmpty() ? null : id;
    }

    private static void sortRecords(List<JSONObject> records) {
        Collections.sort(records, new Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject a, JSONObject b) {
                return b.optString("createdAt").compareTo(a.optString("createdAt"));
            }
        });
    }

    private static void sortTrash(List<JSONObject> trash) {
        Collections.sort(trash, new Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject a, JSONObject b) {
                return Long.compare(b.optLong("at", 0L), a.optLong("at", 0L));
            }
        });
    }

    private static JSONArray deepCopy(JSONArray arr) {
        try {
            return new JSONArray(arr.toString());
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    /** 取字符串值：数字转成 JS String() 的样子（30 而不是 30.0），缺失/ null 返回 null。 */
    private static String strVal(JSONObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null;
        Object v = obj.opt(key);
        if (v == null) return null;
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (d == Math.floor(d) && !Double.isInfinite(d)) {
                return String.valueOf((long) d);
            }
            return String.valueOf(d);
        }
        if (v instanceof Boolean) return String.valueOf(v);
        return String.valueOf(v);
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static String money(double v) {
        return String.format(Locale.US, "%.2f", v);
    }

    private static String todayStr() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    private static String timeStr() {
        return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
    }

    private static String isoNow() {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(new Date());
    }

    private static String sha256(String content) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(content.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format(Locale.US, "%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(content.hashCode()) + ":" + content.length();
        }
    }
}
