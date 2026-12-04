/* -*- Mode: Java; c-basic-offset: 4; tab-width: 4; indent-tabs-mode: nil; -*-
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package com.igalia.wolvic.manga;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Cross-device progress sync through a plain JSON file in an SMB share or a
 * 115 folder. The file is deliberately human-readable so a PC script (or a
 * curious user) can read and write it without this app.
 *
 * <pre>
 *   &lt;share root&gt;/manga-sync/mangahub-sync.json
 *   {
 *     "format": "mangahub-sync/1",
 *     "device": "VR-阅读器",
 *     "updatedAt": 1732700000000,
 *     "chapters": [ {"id":"E:/Manga/书/第01话","page":12,"total":30,"ts":17327...} ],
 *     "history":  [ {"id":"E:/Manga/书","title":"书","source":"SMB","ts":...} ],
 *     "books":    [ "E:/Manga/书" ]
 *   }
 * </pre>
 *
 * <p>Book identity is a path in PC notation. A mapping line such as
 * {@code smb://192.168.1.10/e/ => E:/} turns the VR-side SMB path into the
 * exact same id the PC uses, so both sides refer to the same book. Timestamps
 * (Unix ms) decide conflicts: the newer record wins, and page indices never
 * move backwards when both sides agree on the page count.</p>
 */
public final class MangaSync {

    private static final String TAG = "MangaSync";
    public static final String FORMAT = "mangahub-sync/1";
    public static final String FILE_NAME = "mangahub-sync.json";

    public static final int BACKEND_SMB = 0;
    public static final int BACKEND_115 = 1;

    private MangaSync() { }

    /** Result of one sync operation, safe to show in a Toast. */
    public static final class Result {
        public boolean ok;
        public String message = "";
        public int chapters;
        public int history;
        public int books;
        public long ts;

        static Result ok(String message) {
            Result r = new Result();
            r.ok = true;
            r.message = message;
            r.ts = System.currentTimeMillis();
            return r;
        }

        static Result fail(String message) {
            Result r = new Result();
            r.ok = false;
            r.message = message;
            return r;
        }
    }

    // ------------------------------------------------------- path mapping

    /** Normalises a path for use as a cross-device identity. The scheme
     *  separator of smb:// URLs must survive — collapsing it used to turn a
     *  valid shelf key into "smb:/host/…", which the file browser cannot open. */
    static String norm(String path) {
        if (path == null) {
            return "";
        }
        String s = path.trim().replace('\\', '/');
        String prefix = "";
        if (s.startsWith("smb://")) {
            prefix = "smb://";
            s = s.substring(prefix.length());
        }
        while (s.contains("//")) {
            s = s.replace("//", "/");
        }
        if (s.length() > 1 && s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return prefix + s;
    }

    /** Repairs an SMB key: collapses "smb:/host/share/…" (old bug) to a proper
     *  "smb://host/share/…" and re-points a stale host/share to the values the
     *  user last configured in 文件管理 → SMB. Only the relative path survives. */
    public static String repairSmbKey(String key, MangaSettings settings) {
        if (key == null || key.isEmpty()) {
            return key;
        }
        String s = key.trim().replace('\\', '/');
        int at = s.indexOf("smb:/");
        if (at < 0) {
            return key;
        }
        String rest = s.substring(at + 5);   // after "smb:/" (also matches "smb://")
        while (rest.startsWith("/")) {
            rest = rest.substring(1);
        }
        String host = settings.text(MangaSettings.SMB_HOST);
        String share = settings.text(MangaSettings.SMB_SHARE);
        int slash = rest.indexOf('/');
        if (slash > 0) {
            rest = rest.substring(slash + 1);   // drop the saved host
        }
        if (!share.isEmpty()) {
            slash = rest.indexOf('/');
            if (slash > 0 && rest.substring(0, slash).equalsIgnoreCase(share)) {
                rest = rest.substring(slash + 1);
            } else if (rest.equalsIgnoreCase(share)) {
                rest = "";
            }
        }
        String base = host.isEmpty() ? "" : SmbRemoteManga.keyFor(host, share, rest);
        return s.substring(0, at) + base;
    }

    /** Mapping line generated from the SMB settings when the user has not
     *  configured one: share "e" == PC drive "E:". */
    static String defaultMapping(MangaSettings settings) {
        String share = settings.text(MangaSettings.SMB_SHARE);
        String host = settings.text(MangaSettings.SMB_HOST);
        if (share.isEmpty() || host.isEmpty()) {
            return "";
        }
        String drive = share.length() == 1
                ? share.toUpperCase(Locale.ROOT) + ":/" : share + "/";
        return "smb://" + host + "/" + share + "/ => " + drive;
    }

    /** Applies the configured (or inferred) VR→PC prefix mapping. */
    public static String syncId(Context context, MangaSettings settings, String path) {
        String raw = norm(path);
        if (raw.isEmpty()) {
            return "";
        }
        // 115: the user mounts the netdisk as X: on the PC. Chapter keys are
        // recorded with their real folder name when a chapter is opened;
        // shelf keys carry the book title after the '|'.
        String learned = settings.path115(raw);
        if (!learned.isEmpty()) {
            return learned;
        }
        String lowerRaw = raw.toLowerCase(Locale.ROOT);
        if (lowerRaw.startsWith("remote:115:")) {
            String rest = raw.substring("remote:115:".length());
            int bar = rest.indexOf('|');
            String title = bar >= 0 ? rest.substring(bar + 1) : rest;
            return "X:/" + norm(title).replaceFirst("^/+", "");
        }
        if (lowerRaw.startsWith("115:")) {
            return "X:/" + raw.substring(4);
        }
        String config = settings.text(MangaSettings.SYNC_PATH_MAP);
        if (config.trim().isEmpty()) {
            config = defaultMapping(settings);
        }
        if (!config.isEmpty()) {
            for (String line : config.split("\\r?\\n")) {
                int arrow = line.indexOf("=>");
                if (arrow <= 0) {
                    continue;
                }
                String from = norm(line.substring(0, arrow));
                String to = norm(line.substring(arrow + 2));
                if (from.isEmpty() || !raw.startsWith(from)) {
                    continue;
                }
                String rest = raw.substring(from.length());
                if (rest.startsWith("/")) {
                    rest = rest.substring(1);
                }
                return to.isEmpty() ? rest : to + "/" + rest;
            }
        }
        // Fallback: for a remote key strip the protocol/host, keeping the path.
        String lower = raw.toLowerCase(Locale.ROOT);
        if (lower.startsWith("smb://")) {
            int slash = raw.indexOf('/', "smb://".length());
            if (slash > 0) {
                int next = raw.indexOf('/', slash + 1);
                return next > 0 ? raw.substring(next + 1) : "";
            }
        }
        return raw;
    }

    /** Best-effort inverse of {@link #syncId} (used to re-link shelf entries). */
    public static String fromSyncId(Context context, MangaSettings settings, String id) {
        String raw = norm(id);
        if (raw.isEmpty()) {
            return "";
        }
        String learned = settings.key115ForPath(raw);
        if (!learned.isEmpty()) {
            return learned;
        }
        if (raw.toLowerCase(Locale.ROOT).startsWith("x:/")) {
            for (String shelf : settings.bookshelf()) {
                if (raw.equals(syncId(context, settings, shelf))) {
                    return shelf;
                }
            }
        }
        String config = settings.text(MangaSettings.SYNC_PATH_MAP);
        if (config.trim().isEmpty()) {
            config = defaultMapping(settings);
        }
        if (!config.isEmpty()) {
            for (String line : config.split("\\r?\\n")) {
                int arrow = line.indexOf("=>");
                if (arrow <= 0) {
                    continue;
                }
                String from = norm(line.substring(0, arrow));
                String to = norm(line.substring(arrow + 2));
                if (to.isEmpty() || !raw.startsWith(to)) {
                    continue;
                }
                String tail = raw.substring(to.length());
                if (tail.startsWith("/")) {
                    tail = tail.substring(1);
                }
                return from + (tail.isEmpty() ? "" : "/" + tail);
            }
        }
        return raw;
    }

    /** Maps a MangaReadingState chapter key (which may carry a {@code |chapter}
     *  suffix) to the canonical cross-device id. */
    public static String chapterSyncId(Context context, MangaSettings settings, String key) {
        String raw = norm(key);
        int bar = raw.lastIndexOf('|');
        if (bar < 0) {
            return syncId(context, settings, raw);
        }
        String book = syncId(context, settings, raw.substring(0, bar));
        String chapter = norm(raw.substring(bar + 1)).replace('/', '_');
        return book + "/" + chapter;
    }

    // ------------------------------------------------------------ export

    /** Builds the manifest from the local reading state + shelf. */
    public static JSONObject exportState(Context context, MangaSettings settings) {
        JSONObject root = new JSONObject();
        try {
            root.put("format", FORMAT);
            root.put("device", settings.text(MangaSettings.SYNC_DEVICE));
            root.put("updatedAt", System.currentTimeMillis());

            MangaReadingState state = MangaReadingState.get(context);
            JSONArray chapters = new JSONArray();
            for (MangaReadingState.Chapter c : state.allChapters()) {
                JSONObject item = new JSONObject();
                item.put("id", chapterSyncId(context, settings, c.key));
                item.put("page", c.page);
                item.put("total", c.total);
                item.put("ts", c.ts);
                // Exact resume position (may be behind "page" when the user
                // re-read an earlier image). Older peers ignore this key.
                item.put("last", c.lastPage);
                chapters.put(item);
            }
            root.put("chapters", chapters);

            // Only the single most recent 历史 row crosses devices. A PC with
            // thousands of books must not accumulate a second full history.
            // Chapter marks above are still complete, so 继续阅读 works for
            // every book; only the 历史页 shortcut is deliberately minimal.
            JSONArray history = new JSONArray();
            List<MangaReadingState.Record> records = state.records();
            if (!records.isEmpty()) {
                MangaReadingState.Record r = records.get(0); // newest first
                JSONObject item = new JSONObject();
                item.put("id", syncId(context, settings,
                        r.path.isEmpty() ? r.id : r.path));
                item.put("title", r.title);
                item.put("source", r.source);
                item.put("chapter", r.chapterKey == null ? ""
                        : chapterSyncId(context, settings, r.chapterKey));
                item.put("page", r.page);
                item.put("total", r.total);
                item.put("ts", r.ts);
                history.put(item);
            }
            root.put("history", history);

            JSONArray books = new JSONArray();
            for (String saved : settings.bookshelf()) {
                String id = syncId(context, settings, saved);
                if (!id.isEmpty()) {
                    books.put(id);
                }
            }
            root.put("books", books);
        } catch (JSONException e) {
            Log.w(TAG, "exportState: " + e);
        }
        return root;
    }

    // ------------------------------------------------------------ import

    /** Merges a remote manifest. Returns counters for the UI. */
    public static Result importState(Context context, MangaSettings settings, JSONObject remote) {
        if (remote == null) {
            return Result.fail("同步文件为空或格式错误");
        }
        String format = remote.optString("format", "");
        if (!format.startsWith("mangahub-sync/")) {
            return Result.fail("同步文件格式不兼容：" + format);
        }
        MangaReadingState state = MangaReadingState.get(context);
        Result result = Result.ok("已同步");

        // id -> local chapter key, built from marks we already own.
        Map<String, String> localChapters = new HashMap<>();
        for (MangaReadingState.Chapter c : state.allChapters()) {
            localChapters.put(chapterSyncId(context, settings, c.key), c.key);
        }
        List<String> changedKeys = new ArrayList<>();
        JSONArray chapters = remote.optJSONArray("chapters");
        for (int i = 0; chapters != null && i < chapters.length(); i++) {
            JSONObject item = chapters.optJSONObject(i);
            if (item == null) {
                continue;
            }
            String id = item.optString("id", "");
            if (id.isEmpty()) {
                continue;
            }
            String key = localChapters.get(id);
            if (key == null) {
                // Unknown book: store under the canonical id so a later local
                // folder with the same mapped path can pick the mark up.
                key = id;
            }
            boolean changed = state.importChapter(mark(
                    key, item.optInt("page", 0), item.optInt("total", 0),
                    item.optLong("ts", 0), item.has("last") ? item.optInt("last", 0) : -1));
            if (changed) {
                result.chapters++;
                changedKeys.add(key);
            }
        }
        // The reader still resumes from its legacy "chap:" preference. Mirror
        // imported marks there as well, otherwise the progress bar moves but
        // 继续阅读 opens page 1.
        updateLegacyResume(context, settings, state, changedKeys);

        Map<String, String> localRecords = new HashMap<>();
        for (MangaReadingState.Record r : state.records()) {
            localRecords.put(syncId(context, settings,
                    r.path.isEmpty() ? r.id : r.path), r.id);
        }
        JSONArray history = remote.optJSONArray("history");
        for (int i = 0; history != null && i < history.length(); i++) {
            JSONObject item = history.optJSONObject(i);
            if (item == null) {
                continue;
            }
            String id = item.optString("id", "");
            if (id.isEmpty()) {
                continue;
            }
            MangaReadingState.Record record = new MangaReadingState.Record();
            record.id = localRecords.containsKey(id) ? localRecords.get(id) : id;
            record.title = item.optString("title", id);
            record.source = item.optString("source", "");
            record.path = fromSyncId(context, settings, id);
            record.chapterKey = item.optString("chapter", "");
            record.page = item.optInt("page", 0);
            record.total = item.optInt("total", 0);
            record.ts = item.optLong("ts", 0);
            if (state.importRecord(record)) {
                result.history++;
            }
        }

        // Bookshelf: only re-link ids that map to a real local directory, so a
        // PC-only book can never leave a broken tile on the shelf.
        Set<String> existing = new HashSet<>(settings.bookshelf());
        int added = 0;
        JSONArray books = remote.optJSONArray("books");
        for (int i = 0; books != null && i < books.length(); i++) {
            String id = books.optString(i, "");
            if (id.isEmpty() || existing.contains(id)) {
                continue;
            }
            String localPath = fromSyncId(context, settings, id);
            if (localPath != null && !localPath.isEmpty()
                    && new File(localPath).isDirectory()) {
                settings.addToBookshelf(localPath);
                existing.add(localPath);
                added++;
            }
        }
        result.books = added;
        result.message = "章节 +" + result.chapters + " · 历史 +" + result.history
                + (added > 0 ? " · 书架 +" + added : "");
        return result;
    }

    /** Builds one chapter mark from a sync-file row. */
    private static MangaReadingState.Chapter mark(String key, int page, int total,
                                                  long ts, int last) {
        MangaReadingState.Chapter c = new MangaReadingState.Chapter(key);
        c.page = Math.max(0, page);
        c.total = Math.max(0, total);
        c.ts = ts > 0 ? ts : System.currentTimeMillis();
        c.lastPage = last >= 0 ? last : c.page;
        return c;
    }

    /** Writes the imported chapter/page into the key the reader actually
     *  resumes from. Without this, remote progress only colours the cards. */
    public static void updateLegacyResume(Context context, MangaSettings settings,
                                           MangaReadingState state, List<String> changedKeys) {
        if (changedKeys.isEmpty()) {
            return;
        }
        SharedPreferences prefs = context.getSharedPreferences(
                MangaSettings.PROGRESS_PREFS, Context.MODE_PRIVATE);
        SharedPreferences.Editor editor = prefs.edit();
        List<MangaReadingState.Chapter> all = state.allChapters();
        for (String key : changedKeys) {
            MangaReadingState.Chapter mark = state.chapter(key);
            if (mark == null) {
                continue;
            }
            int bar = key.lastIndexOf('|');
            String book = bar > 0 ? key.substring(0, bar) : new File(key).getParent();
            if (book == null || book.isEmpty()) {
                continue;
            }
            String legacyKey;
            if (book.startsWith("src:")) {
                legacyKey = book;
            } else if (book.startsWith("smb://") || book.startsWith("115:")) {
                legacyKey = "remote:" + book;
            } else {
                legacyKey = "local:" + book;
                // A chapter folder opened directly reads this per-page pref.
                editor.putInt("page:" + key, mark.resumePage());
            }
            List<String> siblings = new ArrayList<>();
            for (MangaReadingState.Chapter c : all) {
                if (MangaReadingState.underPrefix(c.key, book)) {
                    siblings.add(c.key);
                }
            }
            siblings.sort(NaturalOrder.INSTANCE);
            int index = Math.max(0, siblings.indexOf(key));
            // The chapter's own key rides along after a TAB: this list only
            // holds MARKED chapters, so [index] is not the real playlist index
            // and the bookshelf must be able to resolve the chapter directly.
            editor.putString("chap:" + legacyKey,
                    index + "|" + mark.resumePage() + "|0\t" + key);
        }
        editor.apply();
        Log.i(TAG, "updated legacy resume for " + changedKeys.size() + " chapters");
    }

    // -------------------------------------------------------------- I/O

    private static MangaSmb.Auth smbAuth(MangaSettings settings) {
        return new MangaSmb.Auth(
                settings.text(MangaSettings.SMB_HOST),
                settings.text(MangaSettings.SMB_SHARE),
                settings.text(MangaSettings.SMB_DOMAIN),
                settings.text(MangaSettings.SMB_USER),
                settings.text(MangaSettings.SMB_PASS));
    }

    private static String relativePath(MangaSettings settings) {
        String folder = norm(settings.text(MangaSettings.SYNC_FOLDER));
        if (folder.isEmpty() || "/".equals(folder)) {
            folder = "manga-sync";
        }
        return folder + "/" + FILE_NAME;
    }

    /** SMB share and the 115 drive can BOTH be enabled: three-way sync
     *  (VR + SMB + 115) instead of the old either/or choice. */
    public static final int BIT_SMB = 1;
    public static final int BIT_115 = 2;

    /** Enabled sync destinations as a bit mask (0 = none selected). */
    public static int targets(MangaSettings settings) {
        int mask = 0;
        if (settings.bool(MangaSettings.SYNC_SMB_ENABLED)) {
            mask |= BIT_SMB;
        }
        if (settings.bool(MangaSettings.SYNC_115_ENABLED)) {
            mask |= BIT_115;
        }
        return mask;
    }

    /** Reads ONE remote manifest. Returns null when it does not exist yet. */
    public static JSONObject pullOne(MangaSettings settings, int target) throws Exception {
        String raw;
        if ((target & BIT_115) != 0) {
            String cookie = settings.text(MangaSettings.P115_COOKIE);
            if (cookie.isEmpty()) {
                throw new IllegalStateException("请先登录 115");
            }
            String parent = settings.text(MangaSettings.SYNC_115_CID);
            String folderCid = Manga115Api.ensureFolder(cookie, parent,
                    settings.text(MangaSettings.SYNC_FOLDER));
            String fileId = Manga115Api.findFile(cookie, folderCid, FILE_NAME);
            if (fileId == null) {
                return null;
            }
            raw = new String(Manga115Api.fileBytes(cookie, fileId), StandardCharsets.UTF_8);
        } else {
            raw = MangaSmb.readText(smbAuth(settings), relativePath(settings));
        }
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        return new JSONObject(raw);
    }

    /** Writes ONE already-merged document to one destination. */
    public static void pushOne(MangaSettings settings, int target, JSONObject doc)
            throws Exception {
        String body = doc.toString(2);
        if ((target & BIT_115) != 0) {
            String cookie = settings.text(MangaSettings.P115_COOKIE);
            if (cookie.isEmpty()) {
                throw new IllegalStateException("请先登录 115");
            }
            String parent = settings.text(MangaSettings.SYNC_115_CID);
            String folderCid = Manga115Api.ensureFolder(cookie, parent,
                    settings.text(MangaSettings.SYNC_FOLDER));
            Manga115Api.uploadText(cookie, folderCid, FILE_NAME, body);
        } else {
            MangaSmb.writeText(smbAuth(settings), relativePath(settings), body);
        }
    }

    /**
     * Pull every enabled remote → merge → push the SAME merged document to all
     * of them. Safe to call from a background thread only.
     *
     * <p>Nothing is ever overwritten with one side's snapshot: each chapter is
     * merged field by field (see {@link MangaReadingState.Chapter#merge}), so
     * a backend that is momentarily unreachable cannot erase the others, and
     * the second run always converges on the same document.
     */
    public static Result sync(Context context, MangaSettings settings) {
        int mask = targets(settings);
        if (mask == 0) {
            return Result.fail("未选择同步位置：SMB 共享 / 115 网盘 至少启用一个");
        }
        List<String> errors = new ArrayList<>();
        Result merged = Result.ok("已同步");
        boolean pulledAny = false;
        // Fixed order (SMB, then 115) keeps counters and logs reproducible;
        // the merge itself does not depend on the order.
        for (int target : new int[]{BIT_SMB, BIT_115}) {
            if ((mask & target) == 0) {
                continue;
            }
            String name = target == BIT_115 ? "115" : "SMB";
            try {
                JSONObject remote = pullOne(settings, target);
                if (remote == null) {
                    continue;
                }
                Result part = importState(context, settings, remote);
                merged.chapters += part.chapters;
                merged.history += part.history;
                merged.books += part.books;
                pulledAny = true;
            } catch (Exception e) {
                errors.add(name + " 读取：" + e.getMessage());
                Log.w(TAG, name + " pull failed: " + e);
            }
        }

        JSONObject doc = exportState(context, settings);
        int pushed = 0;
        for (int target : new int[]{BIT_SMB, BIT_115}) {
            if ((mask & target) == 0) {
                continue;
            }
            String name = target == BIT_115 ? "115" : "SMB";
            try {
                pushOne(settings, target, doc);
                pushed++;
            } catch (Exception e) {
                errors.add(name + " 写入：" + e.getMessage());
                Log.w(TAG, name + " push failed: " + e);
            }
        }
        if (pushed == 0) {
            return Result.fail("同步失败：" + android.text.TextUtils.join("；", errors));
        }
        settings.put(MangaSettings.SYNC_LAST_TS, System.currentTimeMillis());
        merged.ok = true;
        merged.message = (pushed > 1 ? "双端同步完成" : "同步完成")
                + " · " + (pulledAny ? "章节 +" + merged.chapters + " · 历史 +"
                + merged.history + " · 书架 +" + merged.books : "远端还没有同步文件，已创建")
                + (errors.isEmpty() ? "" : " · 部分失败：" + android.text.TextUtils.join("；", errors));
        Log.i(TAG, merged.message);
        return merged;
    }
}
