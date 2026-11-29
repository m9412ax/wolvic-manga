/* -*- Mode: Java; c-basic-offset: 4; tab-width: 4; indent-tabs-mode: nil; -*-
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package com.igalia.wolvic.manga;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Downloads ONE online chapter into a local cache folder, page by page in the
 * EXACT order of the file browser (SMB/115 links are constant-speed, so
 * parallel downloads only punch holes and stall at the slowest page).
 *
 * Videos are NOT downloaded: a tiny marker file is written and the reader
 * opens a MediaDataSource that streams the bytes on demand, so playback starts
 * instantly (crucial for LAN SMB). The whole remote cache is capped by the
 * REMOTE_CACHE_MB setting with oldest-chapter-first eviction.
 */
public final class RemoteChapterLoader {

    private static final String TAG = "RemoteLoader";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** One download per chapter folder. The reader's loadChapter and the
     *  library's prefetch can both request the same dir; without this guard
     *  several threads fetch the SAME pages into the SAME .tmp path, racing
     *  rename() and producing endless "SMB 下载为空" / black pages. */
    private static final Map<String, ActiveDownload> ACTIVE = new ConcurrentHashMap<>();

    /** Chapter folders a warm-up thread is already filling (capacity prefetch
     *  is asked for on every page turn while the reader sits at an edge). */
    private static final java.util.Set<String> PREFETCHING =
            ConcurrentHashMap.newKeySet();

    private static final class ActiveDownload {
        final String key;
        final List<Progress> progresses = new ArrayList<>();
        final List<Callback> callbacks = new ArrayList<>();
        int lastDone, lastTotal;
        String lastName;
        long lastCurDone, lastCurTotal;
        /** Pages a late joiner needs first, in priority order. */
        final java.util.Set<Integer> urgent = new java.util.LinkedHashSet<>();
        /** A jump inside this chapter asked for a new transfer origin. */
        private int restart = -1;
        ActiveDownload(String key) { this.key = key; }

        synchronized void reanchor(int page) {
            // A chapter entered "at its end" asks for page Integer.MAX_VALUE;
            // that is a marker, not a page number, and must not become an
            // urgent request (it would be silently dropped anyway).
            if (page > 0 && page < Integer.MAX_VALUE - 1) {
                urgent.add(page);
            }
        }

        /** Redefines the origin of the whole transfer (progress-bar jump). */
        synchronized void restartFrom(int page) {
            if (page >= 0) {
                restart = page;
                urgent.clear();
            }
        }

        synchronized int takeRestart() {
            int p = restart;
            restart = -1;
            return p;
        }

        synchronized int takeUrgent() {
            if (urgent.isEmpty()) {
                return -1;
            }
            java.util.Iterator<Integer> it = urgent.iterator();
            int p = it.next();
            it.remove();
            return p;
        }

        synchronized void add(Progress p, Callback c) {
            if (p != null) {
                progresses.add(p);
                // Replay the latest snapshot so a late joiner sees real progress.
                if (lastTotal > 0) {
                    try { p.onProgress(lastDone, lastTotal, lastName, lastCurDone, lastCurTotal); }
                    catch (Throwable ignored) { }
                }
            }
            if (c != null) callbacks.add(c);
        }
        synchronized void progress(int done, int total, String name, long cd, long ct) {
            lastDone = done; lastTotal = total; lastName = name;
            lastCurDone = cd; lastCurTotal = ct;
            for (Progress p : progresses) {
                try { p.onProgress(done, total, name, cd, ct); } catch (Throwable ignored) { }
            }
        }
        /** Delivers the one-shot onDir result. Progress listeners stay attached
         *  so the reader keeps growing its page list as the rest lands. */
        synchronized void result(File dir, String error) {
            for (Callback c : callbacks) {
                try { c.onResult(dir, error); } catch (Throwable ignored) { }
            }
            callbacks.clear();
        }
        synchronized void finish() {
            progresses.clear();
            callbacks.clear();
        }
    }

    /** Progress of a sequential chapter download.
     *  done/total = pages finished / pages in chapter.
     *  curName/curDone/curTotal = the page currently being fetched, for the
     *  "downloading <file> (x/y)" progress line. curTotal<0 means unknown. */
    public interface Progress {
        void onProgress(int done, int total, String curName,
                        long curDone, long curTotal);
    }
    public interface Callback { void onResult(File dir, String error); }

    private RemoteChapterLoader() {}

    /** One monitor per target file, shared by the bulk pass and on-demand
     *  fetches so two writers never stream into the same .tmp file. */
    private static final Map<String, Object> PAGE_LOCKS = new ConcurrentHashMap<>();

    private static Object pageLock(File out) {
        return PAGE_LOCKS.computeIfAbsent(out.getAbsolutePath(), k -> new Object());
    }

    /** Root of all remote chapter caches: <cache>/remote-manga/<hash>/<chapter>. */
    public static File remoteCacheRoot(Context context) {
        File base = context.getExternalCacheDir();
        if (base == null) base = context.getCacheDir();
        return new File(base, "remote-manga");
    }

    public static void download(final Context context,
                                final RemoteManga manga,
                                final RemoteManga.ChapterInfo chapter,
                                final File dir,
                                final int startPage,
                                final Progress progress,
                                final Callback callback) {
        final String key = dir.getAbsolutePath();
        final ActiveDownload active = new ActiveDownload(key);
        ActiveDownload existing = ACTIVE.putIfAbsent(key, active);
        if (existing != null) {
            // Same chapter is already streaming. Piggyback on it, but if the
            // reader entered at a different page, pull that anchor forward:
            // otherwise tapping image #90 joins a download that started at #0
            // and the user stares at "从头下载" for minutes.
            existing.reanchor(startPage);
            existing.add(progress, callback);
            Log.i(TAG, "dedup join " + key + " anchor=" + startPage);
            return;
        }
        active.add(progress, callback);
        new Thread(() -> {
            try {
                final List<RemoteManga.PageInfo> pages = manga.listPages(chapter);
                if (pages == null || pages.isEmpty()) {
                    throw new IllegalStateException("章节没有可读取的图片或视频");
                }
                if (!dir.exists() && !dir.mkdirs()) {
                    throw new IllegalStateException("无法创建缓存目录: " + dir.getAbsolutePath());
                }
                final int total = pages.size();
                final int[] done = {0};
                Log.i(TAG, "download " + manga.key() + "/" + chapter.name
                        + " pages=" + total + " (sequential)");
                // Announce the TRUE page count immediately, before any page
                // lands. Otherwise the reader shows "1 / 1" until the user
                // turns a page and the first onProgress arrives.
                MAIN.post(() -> active.progress(0, total, null, 0, 0));

                // Download order: the page the user actually tapped first, then
                // FORWARD to the end, and only afterwards the earlier pages.
                // Reading always moves forward, so front-loading the already
                // read past was pure waste ("从第 1 张开始下载").
                java.util.List<Integer> order = new java.util.ArrayList<>(total);
                int anchor = Math.max(0, Math.min(startPage, total - 1));
                order.addAll(forwardFirst(anchor, total));

                boolean opened = false;
                // A late joiner (tap on a specific file) can push its page to
                // the front of an already-running download via reanchor().
                java.util.Set<Integer> urgentDone = new java.util.HashSet<>();
                int processed = 0;
                // NOTE: the head of [order] MUST be removed on every pass.
                // An earlier revision read order.get(0) and relied on the
                // urgent branch to remove it, so without an urgent page the
                // loop re-fetched the SAME anchor page `total` times: the
                // chapter folder ended up holding one page while `done`
                // reached `total`, which is why paging stayed "one page at a
                // time" and why a chapter opened at its "end" then jumped to
                // page 1 on the next turn.
                while (!order.isEmpty()) {
                    int restartPage = active.takeRestart();
                    if (restartPage >= 0 && restartPage < total) {
                        // The reader jumped inside this chapter: stop feeding
                        // the old position, keep only pages that are still
                        // missing and continue from the new page.
                        java.util.List<Integer> next = new java.util.ArrayList<>();
                        for (int i = restartPage; i < total; i++) {
                            if (!isValidCached(cachedFile(dir, i, pages.get(i).nameHint))) {
                                next.add(i);
                            }
                        }
                        for (int i = restartPage - 1; i >= 0; i--) {
                            if (!isValidCached(cachedFile(dir, i, pages.get(i).nameHint))) {
                                next.add(i);
                            }
                        }
                        order.clear();
                        order.addAll(next);
                        if (order.isEmpty()) {
                            break;
                        }
                        Log.i(TAG, "download re-anchored at page " + restartPage
                                + " (" + order.size() + " left)");
                    }
                    int urgentIdx = active.takeUrgent();
                    int idx;
                    if (urgentIdx >= 0 && urgentIdx < total && !urgentDone.contains(urgentIdx)
                            && order.remove((Integer) urgentIdx)) {
                        urgentDone.add(urgentIdx);
                        idx = urgentIdx;
                    } else {
                        if (urgentIdx >= 0) {
                            urgentDone.add(urgentIdx);
                        }
                        idx = order.remove(0);
                    }
                    processed++;
                    final int i = idx;
                    RemoteManga.PageInfo p = pages.get(i);
                    final File out = cachedFile(dir, i, p.nameHint);
                    final String curName = p.nameHint == null ? out.getName() : p.nameHint;
                    final long[] curBytes = {0L, p.size > 0 ? p.size : -1L};
                    final int pageIdx = i;
                    boolean landed = isValidCached(out);
                    if (!landed) {
                        // One writer per target file: the bulk pass and an
                        // on-demand fetch for the SAME page used to stream into
                        // the same .tmp and fight over rename(), which surfaced
                        // as "切下一张失败，再切又好了".
                        synchronized (pageLock(out)) {
                        landed = isValidCached(out);
                        if (!landed)
                        try {
                            if (isVideoName(p.nameHint)) {
                                // Marker instead of the full video: reader will
                                // stream it lazily through MediaDataSource.
                                RemoteManga.writeVideoMarker(out, p);
                                landed = out.exists() && out.length() > 0;
                                Log.i(TAG, "video marker " + out.getName()
                                        + " for " + p.nameHint);
                            } else {
                                // Retry once: a transient SMB "下载为空" (server
                                // hiccup / connection rush) is common. Without a
                                // retry the page is a permanent black hole while
                                // the progress bar still counts it as done.
                                for (int attempt = 0; attempt < 2 && !landed; attempt++) {
                                    try {
                                        manga.fetchPage(p, out, (d0, t0) -> {
                                            curBytes[0] = d0;
                                            if (t0 > 0) curBytes[1] = t0;
                                            final long cd = curBytes[0], ct = curBytes[1];
                                            MAIN.post(() -> active.progress(done[0], total,
                                                    curName, cd, ct));
                                        });
                                        landed = out.exists() && out.length() > 0;
                                    } catch (Throwable e) {
                                        Log.w(TAG, "page " + pageIdx + " attempt " + attempt
                                                + " failed: " + e.getMessage());
                                        // A failed attempt may leave an empty .tmp/target;
                                        // remove it so the next attempt starts clean.
                                        File tmp = new File(out.getAbsolutePath() + ".tmp");
                                        if (tmp.exists()) tmp.delete();
                                        if (out.exists() && out.length() == 0) out.delete();
                                    }
                                }
                            }
                        } catch (Throwable e) {
                            Log.w(TAG, "page " + pageIdx + " failed: " + e.getMessage());
                        }
                        }
                    }
                    // Only pages that really landed count as done. Failed pages
                    // stay out of the counter, so the bar matches what is readable.
                    if (landed) done[0]++;
                    final int d = done[0];
                    final long cd = curBytes[0], ct = curBytes[1];
                    MAIN.post(() -> active.progress(d, total, curName, cd, ct));
                    // Hand the folder back as soon as the first page lands.
                    if (!opened) {
                        opened = true;
                        MAIN.post(() -> active.result(dir, null));
                    }
                    // Gate the cap scan on pages PROCESSED, not on pages that
                    // newly landed: a chapter that is already on disk would
                    // otherwise re-scan the whole cache tree on every page.
                    if (processed % 8 == 0) enforceCacheCap(context, dir);
                }
                enforceCacheCap(context, dir);
                Log.i(TAG, "download done " + chapter.name + " pages=" + done[0]);
                MAIN.post(() -> {
                    active.progress(done[0], total, null, 0, 0);
                    active.result(dir, null);   // idempotent: callbacks already cleared
                    active.finish();
                    ACTIVE.remove(key, active);
                });
            } catch (Throwable e) {
                Log.e(TAG, "download failed " + e.getMessage(), e);
                final String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                MAIN.post(() -> {
                    active.result(null, msg);
                    active.finish();
                    ACTIVE.remove(key, active);
                });
            }
        }, "remote-chapter-download").start();
    }

    /**
     * Fetches ONE page on demand (the reader scrubbed to it and the bulk pass
     * has not reached it yet). Uses the same cachedFile() layout so a refresh
     * of the chapter folder sees the page at the correct index.
     */
    public static void fetchSingle(final Context context, final RemoteManga manga,
                                   final RemoteManga.ChapterInfo chapter,
                                   final File dir, final int pageIndex,
                                   final Callback callback) {
        new Thread(() -> {
            try {
                List<RemoteManga.PageInfo> pages = manga.listPages(chapter);
                if (pages == null || pageIndex < 0 || pageIndex >= pages.size()) {
                    throw new IllegalStateException("页码超出范围");
                }
                if (!dir.exists() && !dir.mkdirs()) {
                    throw new IllegalStateException("无法创建缓存目录");
                }
                RemoteManga.PageInfo p = pages.get(pageIndex);
                File out = cachedFile(dir, pageIndex, p.nameHint);
                boolean ok = fetchOne(manga, p, out);
                Log.i(TAG, "fetchSingle " + chapter.name + " #" + pageIndex + " ok=" + ok
                        + " file=" + out.getName());
                if (callback != null) {
                    MAIN.post(() -> callback.onResult(ok ? dir : null,
                            ok ? null : "该页下载为空"));
                }
            } catch (Throwable e) {
                Log.w(TAG, "fetchSingle failed: " + e.getMessage());
                if (callback != null) {
                    MAIN.post(() -> callback.onResult(null,
                            e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                }
            }
        }, "remote-page-fetch").start();
    }

    /** Re-lists a chapter and pulls missing pages near the front, so a
     *  truncated page list ("最后几页打不开") can recover. */
    public static void refreshPageList(final RemoteManga manga,
                                       final RemoteManga.ChapterInfo chapter,
                                       final File dir, final Callback callback) {
        new Thread(() -> {
            int added = 0;
            try {
                List<RemoteManga.PageInfo> pages = manga instanceof SmbRemoteManga
                        ? ((SmbRemoteManga) manga).listPagesFresh(chapter)
                        : manga.listPages(chapter);
                if (pages == null || pages.isEmpty()) {
                    throw new IllegalStateException("刷新页面列表为空");
                }
                if (!dir.exists() && !dir.mkdirs()) {
                    throw new IllegalStateException("无法创建缓存目录");
                }
                // A short burst is enough to expose a truncated head; the
                // bulk downloader keeps filling the rest in the background.
                int n = Math.min(pages.size(), 12);
                for (int i = 0; i < n; i++) {
                    RemoteManga.PageInfo p = pages.get(i);
                    File out = cachedFile(dir, i, p.nameHint);
                    if (fetchOne(manga, p, out)) added++;
                }
                Log.i(TAG, "refreshPageList " + chapter.name + " added=" + added);
                if (callback != null) MAIN.post(() -> callback.onResult(dir, null));
            } catch (Throwable e) {
                Log.w(TAG, "refreshPageList failed: " + e.getMessage());
                if (callback != null) MAIN.post(() -> callback.onResult(null, e.getMessage()));
            }
        }, "remote-list-refresh").start();
    }

    /** Warms up only the first [maxPages] pages (sequential, silent). */
    public static void prefetch(final RemoteManga manga,
                                final RemoteManga.ChapterInfo chapter,
                                final File dir, final int maxPages) {
        prefetch(manga, chapter, dir, maxPages, 0);
    }

    /**
     * Warms up [maxPages] pages of a chapter STARTING AT [startPage] and moving
     * forward, skipping whatever is already on disk. The reader passes the page
     * that chapter was left at, so a neighbour chapter is cached exactly where
     * the user would resume instead of from page 1.
     */
    public static void prefetch(final RemoteManga manga,
                                final RemoteManga.ChapterInfo chapter,
                                final File dir, final int maxPages, final int startPage) {
        final String key = dir.getAbsolutePath();
        // Never prefetch a chapter that is actively downloading: two threads
        // writing the same page's .tmp is exactly what causes "下载为空".
        if (ACTIVE.containsKey(key)) {
            Log.i(TAG, "prefetch skipped (active) " + key);
            return;
        }
        // Capacity-based callers ask on every page turn while the reader sits
        // at the chapter edge; without this guard each tick started ANOTHER
        // prefetch thread for the same folder.
        if (!PREFETCHING.add(key)) {
            Log.i(TAG, "prefetch skipped (already warming) " + key);
            return;
        }
        new Thread(() -> {
            try {
                List<RemoteManga.PageInfo> pages = manga.listPages(chapter);
                if (pages == null || pages.isEmpty()) return;
                if (!dir.exists() && !dir.mkdirs()) return;
                int start = Math.max(0, Math.min(startPage, pages.size() - 1));
                int n = Math.min(maxPages, pages.size() - start);
                int got = 0;
                for (int i = start; i < start + n; i++) {
                    RemoteManga.PageInfo p = pages.get(i);
                    File out = cachedFile(dir, i, p.nameHint);
                    if (fetchOne(manga, p, out)) got++;
                }
                Log.i(TAG, "prefetch " + chapter.name + " from#" + start
                        + " " + got + "/" + n + " pages");
            } catch (Throwable e) {
                Log.w(TAG, "prefetch failed: " + e.getMessage());
            } finally {
                PREFETCHING.remove(key);
            }
        }, "remote-prefetch").start();
    }

    /** Re-anchors a running chapter download (progress-bar jump). */
    public static void restart(File dir, int page) {
        ActiveDownload active = dir == null ? null : ACTIVE.get(dir.getAbsolutePath());
        if (active == null) {
            return;
        }
        active.restartFrom(page);
        Log.i(TAG, "restart requested at page " + page + " for " + dir.getName());
    }

    /** [anchor] first, then everything after it, then the earlier pages. */
    private static List<Integer> forwardFirst(int anchor, int total) {
        List<Integer> out = new ArrayList<>(Math.max(0, total));
        int a = Math.max(0, Math.min(anchor, Math.max(0, total - 1)));
        for (int i = a; i < total; i++) {
            out.add(i);
        }
        for (int i = a - 1; i >= 0; i--) {
            out.add(i);
        }
        return out;
    }

    // ------------------------------------------------ disk budget (capacity)

    private static volatile long sUsageBytes = -1L;
    private static volatile long sUsageAtMs = 0L;
    private static final java.util.concurrent.atomic.AtomicBoolean sUsageScanning =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** Total bytes currently held by the remote caches. Never blocks: returns
     *  the last known value and kicks one background scan at most every 20 s.
     *  Called from the UI thread on every page turn, so it must stay cheap. */
    public static long cacheUsageBytes(Context context) {
        long now = android.os.SystemClock.elapsedRealtime();
        if ((sUsageBytes < 0 || now - sUsageAtMs > 20000L)
                && sUsageScanning.compareAndSet(false, true)) {
            final Context app = context.getApplicationContext();
            new Thread(() -> {
                try {
                    measureUsage(app);
                } catch (Throwable e) {
                    Log.w(TAG, "usage scan failed: " + e.getMessage());
                } finally {
                    sUsageScanning.set(false);
                }
            }, "cache-usage").start();
        }
        return sUsageBytes < 0 ? 0L : sUsageBytes;
    }

    /** Synchronous usage measurement (IO threads only). */
    public static long cacheUsageBytesNow(Context context) {
        try {
            return measureUsage(context.getApplicationContext());
        } catch (Throwable e) {
            return sUsageBytes < 0 ? 0L : sUsageBytes;
        }
    }

    private static long measureUsage(Context context) {
        long total = 0L;
        File[] chunks = new File[]{remoteCacheRoot(context),
                new File(remoteCacheRoot(context).getParentFile(), "remote-single"),
                new File(context.getExternalCacheDir(), "video-cache")};
        for (File root : chunks) {
            if (root == null || !root.isDirectory()) continue;
            File[] subs = root.listFiles();
            if (subs == null) continue;
            for (File s : subs) {
                if (s.isDirectory()) total += dirSize(s);
                else if (s.isFile()) total += s.length();
            }
        }
        sUsageBytes = total;
        sUsageAtMs = android.os.SystemClock.elapsedRealtime();
        return total;
    }

    /** Disk preload is CAPACITY based, not page based: keep pulling pages until
     *  the cache reaches the user's 硬盘上限 (设置 → 图片缓存上限 · 硬盘).
     *  [avgPageBytes] is the average size of a page in the current chapter; 0
     *  falls back to a 4 MB guess. */
    public static int pagesByBudget(Context context, long avgPageBytes) {
        long cap = MangaSettings.get(context).integer(MangaSettings.IMAGE_CACHE_MB)
                * 1024L * 1024L;
        long remain = cap - cacheUsageBytes(context);
        if (remain <= 0L) {
            return 1;
        }
        long avg = avgPageBytes > 0 ? avgPageBytes : 4L * 1024L * 1024L;
        int pages = (int) (remain / avg);
        return Math.max(1, Math.min(400, pages));
    }

    /** Evicts oldest chapter folders until the remote cache is under the cap.
     *  Never deletes [protectDir] (the chapter currently being read). */
    public static void enforceCacheCap(Context context, File protectDir) {
        try {
            File root = remoteCacheRoot(context);
            if (!root.isDirectory()) return;
            long cap = MangaSettings.get(context).integer(MangaSettings.IMAGE_CACHE_MB)
                    * 1024L * 1024L;
            // Evict down to the user's configured cap. The ONLY hard protection
            // is the current chapter (skipped by absolute path below); a fixed
            // multi-GB floor made the setting meaningless - users saw 3.6 GB
            // cached with a 512 MB limit ("1g+3g"). Keep a small 256 MB slack
            // so we don't thrash on every page, but honour the setting.
            long floor = Math.max(256L * 1024L * 1024L, cap * 4L / 5L);
            List<File> chapters = new ArrayList<>();
            File[] mangas = root.listFiles();
            if (mangas != null) {
                for (File m : mangas) {
                    if (!m.isDirectory()) continue;
                    File[] chs = m.listFiles();
                    if (chs == null) continue;
                    for (File ch : chs) if (ch.isDirectory()) chapters.add(ch);
                }
            }
            // Single-file viewer cache lives in a SIBLING directory and used to
            // be ignored entirely (piled up 500+ MB, breaking the user's cap).
            // Include its folders as eviction candidates now.
            File singleRoot = new File(root.getParentFile(), "remote-single");
            File[] singles = singleRoot.listFiles();
            if (singles != null) {
                for (File s : singles) if (s.isDirectory()) chapters.add(s);
            }
            // Clean .tmp leftovers first (never readable, always count against cap).
            for (File ch : chapters) {
                File[] fs = ch.listFiles();
                if (fs == null) continue;
                for (File f : fs) if (f.isFile() && f.getName().endsWith(".tmp")) f.delete();
            }
            long total = 0L;
            for (File ch : chapters) total += dirSize(ch);
            if (total <= floor) return;
            chapters.sort((a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            String protect = protectDir == null ? "" : protectDir.getAbsolutePath();
            for (File ch : chapters) {
                if (total <= floor) break;
                if (ch.getAbsolutePath().equals(protect)) continue;
                long s = dirSize(ch);
                // File.delete() fails on a NON-EMPTY directory - that bug let
                // the cache grow to 3 GB. Delete the files inside first.
                if (deleteRecursively(ch)) {
                    total -= s;
                    Log.i(TAG, "evicted " + ch.getAbsolutePath() + " (" + s + " bytes)");
                }
            }
            // Let the next budget query re-measure instead of trusting a
            // pre-eviction number (otherwise prefetch stays idle for 20 s).
            sUsageAtMs = 0L;
        } catch (Throwable e) {
            Log.w(TAG, "enforceCacheCap failed: " + e.getMessage());
        }
    }

    /** Deletes a directory and everything under it (File.delete() alone
     *  cannot remove a non-empty dir - the cause of the unbounded cache). */
    private static boolean deleteRecursively(File dir) {
        if (dir == null) return false;
        File[] fs = dir.listFiles();
        if (fs != null) {
            for (File f : fs) {
                if (f.isDirectory()) deleteRecursively(f);
                else f.delete();
            }
        }
        return dir.delete();
    }

    private static long dirSize(File dir) {
        long n = 0L;
        File[] fs = dir.listFiles();
        if (fs == null) return 0L;
        for (File f : fs) if (f != null && f.isFile() && !f.getName().endsWith(".tmp")) n += f.length();
        return n;
    }

    private static boolean isVideoName(String name) {
        if (name == null) return false;
        String[] V = {"mp4", "mkv", "webm", "avi", "mov", "3gp", "ts", "m4v", "hevc", "h265", "av1"};
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return false;
        String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        for (String e : V) if (e.equals(ext)) return true;
        return false;
    }

    /** File name layout shared by the bulk downloader and single-page
     *  top-ups: the reader's page list is built from these files, so both
     *  paths MUST agree or a fetched page never appears in the list. */
    public static File cachedFile(File dir, int index, String nameHint) {
        String ext = "jpg";
        if (nameHint != null) {
            int dot = nameHint.lastIndexOf('.');
            if (dot >= 0 && dot < nameHint.length() - 1) {
                String e = nameHint.substring(dot + 1).toLowerCase(Locale.ROOT);
                if (e.length() <= 5) ext = e;
            }
        }
        return new File(dir, String.format(Locale.ROOT, "%04d.%s", index, ext));
    }

    private static boolean isValidCached(File f) {
        return f.exists() && !f.getName().endsWith(".tmp") && f.length() > 0;
    }

    /**
     * Fetches ONE page into its cache file, serialised against every other
     * writer of the same target (bulk download, on-demand read-ahead, chapter
     * prefetch). Without the shared lock two threads streamed into the same
     * .tmp and fought over rename(), which surfaced as "最后一张一直加载不出来"
     * / "下载为空": the page never became valid, so the reader waited forever.
     */
    private static boolean fetchOne(RemoteManga manga, RemoteManga.PageInfo page, File out) {
        if (page == null || out == null) {
            return false;
        }
        synchronized (pageLock(out)) {
            if (isValidCached(out)) {
                return true;
            }
            if (isVideoName(page.nameHint)) {
                try {
                    RemoteManga.writeVideoMarker(out, page);
                } catch (Throwable e) {
                    Log.w(TAG, "video marker " + out.getName() + " failed: " + e.getMessage());
                }
                return isValidCached(out);
            }
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    manga.fetchPage(page, out);
                    if (isValidCached(out)) {
                        return true;
                    }
                } catch (Throwable e) {
                    Log.w(TAG, "fetchOne " + out.getName() + " attempt " + attempt
                            + " failed: " + e.getMessage());
                }
                File tmp = new File(out.getAbsolutePath() + ".tmp");
                if (tmp.exists()) tmp.delete();
                if (out.exists() && out.length() == 0) out.delete();
            }
            return false;
        }
    }
}
