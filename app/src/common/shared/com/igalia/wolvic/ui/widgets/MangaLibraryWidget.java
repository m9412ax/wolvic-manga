/* -*- Mode: Java; c-basic-offset: 4; tab-width: 4; indent-tabs-mode: nil; -*-
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package com.igalia.wolvic.ui.widgets;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.graphics.Bitmap;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.core.content.FileProvider;

import androidx.preference.EditTextPreference;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceGroup;
import androidx.preference.PreferenceManager;
import androidx.preference.PreferenceScreen;
import androidx.preference.TwoStatePreference;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.igalia.wolvic.R;
import com.igalia.wolvic.VRBrowserActivity;
import com.igalia.wolvic.browser.SettingsStore;
import com.igalia.wolvic.browser.api.WSession;
import com.igalia.wolvic.manga.MangaChapterSession;
import com.igalia.wolvic.manga.MangaDownloader;
import com.igalia.wolvic.manga.MangaFileCore;
import com.igalia.wolvic.manga.MangaKeyCapture;
import com.igalia.wolvic.manga.MangaPaidFilter;
import com.igalia.wolvic.manga.MangaPanelScale;
import com.igalia.wolvic.manga.MangaReadingState;
import com.igalia.wolvic.manga.MangaSmb;
import com.igalia.wolvic.manga.Manga115Api;
import com.igalia.wolvic.manga.MangaSettings;
import com.igalia.wolvic.manga.MangaSettingsPanel;
import com.igalia.wolvic.manga.MangaSourceManager;
import com.igalia.wolvic.manga.MangaSourceRepository;
import com.igalia.wolvic.manga.MangaSync;
import com.igalia.wolvic.manga.MangaNeeViewSync;
import com.igalia.wolvic.manga.MangaWebDav;
import com.igalia.wolvic.manga.RemoteManga;
import com.igalia.wolvic.manga.SmbRemoteManga;
import com.igalia.wolvic.manga.Netdisk115RemoteManga;
import com.igalia.wolvic.manga.SortUtil;
import com.igalia.wolvic.manga.browser.MangaFileBrowser;
import com.igalia.wolvic.manga.browser.MangaQuickSheet;
import com.igalia.wolvic.ui.adapters.MangaCoverAdapter;
import com.igalia.wolvic.ui.adapters.SourceCoverAdapter;
import com.igalia.wolvic.ui.views.CustomRecyclerView;

import eu.kanade.tachiyomi.source.ConfigurableSource;
import eu.kanade.tachiyomi.source.Source;
import eu.kanade.tachiyomi.source.model.Filter;
import eu.kanade.tachiyomi.source.model.FilterList;
import eu.kanade.tachiyomi.source.model.MangasPage;
import eu.kanade.tachiyomi.source.model.SChapter;
import eu.kanade.tachiyomi.source.model.SManga;

import java.io.File;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Manga content panel. Page switching is NOT implemented here: the original
 * Wolvic TrayWidget is the control bar (see tray.xml / TrayWidget.setMangaMode).
 * This widget only renders the selected page's content, so the browser and
 * manga modes share one UI and one widget tree.
 */
public class MangaLibraryWidget extends UIWidget {

    private static final String TAG = "MangaHome";
    private static final int MAX_LOCAL_ROWS = 80;
    private static final float PANEL_Z_OFFSET = 40.0f;

    public enum MangaPage {
        LIBRARY("书架"),
        HISTORY("历史记录"),
        LOCAL("本地文件夹"),
        SMB("SMB 共享"),
        WEBDAV("网盘 WebDAV"),
        EXTENSIONS("漫画源扩展"),
        SOURCE_BROWSE("图源浏览"),
        SOURCE_MANGA("漫画详情"),
        SOURCE_SETTINGS("图源设置"),
        SOURCE_OPTIONS("选择选项"),
        SOURCE_TEXT("输入文本"),
        BOOK("书本详情"),
        FOLDER("文件夹"),
        SETTINGS("设置");

        final String label;

        MangaPage(String label) {
            this.label = label;
        }
    }

    private TextView mTitle;
    // Bookshelf toolbar (new pill style) and its multi-select bar.
    private TextView mShelfViewButton;
    private TextView mShelfSizeButton;
    private TextView mShelfSortButton;
    private LinearLayout mShelfSelectionBar;
    private TextView mShelfSelectAll;
    private TextView mShelfSelectInfo;
    private TextView mPanelSource;
    private FrameLayout mPageContainer;
    private LinearLayout mLibraryPage;
    private TextView mEmptyText;
    private CustomRecyclerView mGrid;
    private MangaCoverAdapter mAdapter;
    private View mDragBar;
    private MangaSettingsPanel mSettingsPanel;

    private final Map<MangaPage, View> mPageViews = new EnumMap<>(MangaPage.class);
    /** Full-height browser host for LOCAL / SMB / 115 (below the header). */
    private final Map<MangaPage, FrameLayout> mPageBrowsers = new EnumMap<>(MangaPage.class);
    /** Browser currently attached, so header actions can drive its selection. */
    private MangaFileBrowser mCurrentBrowser;
    /** 历史 page category: 0 全部, 1 本地, 2 SMB, 3 115, 4 扩展图源. */
    private int mHistoryTab;
    /** Scrollable header above the browser (config forms, login UI, errors). */
    private final Map<MangaPage, ScrollView> mPageHeaders = new EnumMap<>(MangaPage.class);
    private final Map<MangaPage, LinearLayout> mPageContents = new EnumMap<>(MangaPage.class);

    private MangaPage mCurrentPage = MangaPage.LIBRARY;
    private MangaSettings mSettings;
    private File mRoot;
    private File mLocalDir;
    /** Folder currently shown in the thumbnail / detail view. */
    private File mFolderDir;
    private boolean mFolderDetail;
    private float mFolderThumbScale = 1.0f;
    private boolean mPermissionRequested;

    /** 书本详情 page: the object the user tapped on the shelf. */
    @Nullable private File mBookDir;
    @Nullable private String mBookRemoteKey;
    private String mBookTitle = "";
    /** Book card was opened from 历史记录: Back returns there, not the shelf. */
    private boolean mBookFromHistory;
    /** Measured grid width the current card geometry was computed for. */
    private int mShelfGridWidth = -1;
    /** Grid items in display order, used by the shelf jump button. */
    private final List<MangaCoverAdapter.MangaItem> mShelfItems = new ArrayList<>();
    /** Floating 最近阅读 button over the shelf / book page. */
    private TextView mPageJumpFab;
    /** Chapter row the book page should jump to (latest read chapter). */
    private View mBookJumpRow;
    /** Remote shelf keys whose cover download is already queued. */
    private final java.util.Set<String> mRemoteCoverPending = new java.util.HashSet<>();
    /** Sync guards: one in-flight job, throttled auto push/pull. */
    private boolean mSyncRunning;
    private long mLastAutoPullMs;
    private long mLastAutoPushMs;
    private boolean mForcePullNext;
    /** A push is owed but was held back by the 30 s gate / a running cycle. */
    private boolean mPushPending;
    private final Runnable mPushRetry = this::maybeAutoPush;

    private String mWebDavUrl = "";
    private String mWebDavStatus = "未连接";

    private MangaSourceManager.LoadedSource mSourceEntry;
    private String mSourceQuery = "";
    private int mSourcePage = 1;
    private boolean mSourceLatest = false;
    private String mSourceStatus = "";
    private final List<SManga> mSourceMangas = new ArrayList<>();
    private boolean mSourceHasNext = false;
    private SManga mSourceManga;
    private String mSourceMangaStatus = "";
    private final List<SChapter> mSourceChapters = new ArrayList<>();
    private final Set<String> mExpandedPkgs = new HashSet<>();
    private MangaSourceManager.LoadedSource mSettingsSource;
    private PreferenceScreen mPrefScreen;
    private FilterList mSourceFilters;
    private boolean mSourceFiltersActive = false;
    private CustomRecyclerView mSourceGrid;
    private SourceCoverAdapter mSourceAdapter;
    private Source mSourceAdapterSource;
    private MangaPage mOptionReturn = MangaPage.SOURCE_SETTINGS;
    private String mOptionTitle = "";
    private String[] mOptionLabels = new String[0];
    private String[] mOptionValues = new String[0];
    private String mOptionCurrent = "";
    private Consumer<String> mOptionPick;
    private MangaPage mTextReturn = MangaPage.SOURCE_SETTINGS;
    private String mTextTitle = "";
    private String mTextValue = "";
    private Consumer<String> mTextSave;
    private final List<MangaWebDav.Entry> mWebDavEntries = new ArrayList<>();
    // SMB2/3 browse state (path is relative to the configured share root).
    private final List<MangaSmb.Entry> mSmbEntries = new ArrayList<>();
    private String mSmbPath = "";
    /** Bumped on every SMB navigation so a slow listing for the old folder
     *  cannot repaint the list after the user already moved on. */
    private int mSmbListGeneration = 0;
    /** Dedicated threads for the "is this folder a chapter?" probe: sharing
     *  the single IO thread made every tap delay the next folder listing. */
    private final ExecutorService mProbeExecutor =
            Executors.newFixedThreadPool(2, r -> new Thread(r, "smb-probe"));
    /** True while an SMB "open at chapter" probe is in flight. */
    private boolean mSmbOpenPending = false;
    private long mSmbOpenSeq = 0L;
    /** folder -> whether that folder is a chapter of a bigger book. */
    private final java.util.Map<String, Boolean> mSmbChapterProbe = new java.util.HashMap<>();
    /** Chapter name to look in first when positioning the reader (set by the
     *  SMB file tap, consumed by the IO task that resolves the start page). */
    private String mOpenChapterHint;
    /** Exact chapter + page forced by "电脑最近阅读 → 继续阅读". Consumed (and
     *  cleared) by the next openRemoteManga(), because the normal resume logic
     *  prefers the furthest recorded chapter and ignored the PC's image. */
    private String mForceChapterKey;
    private int mForcePage = -1;
    private String mSmbStatus = "未连接";
    /** Once credentials are saved, entering the SMB tab auto-connects and
     *  shows the share as a folder list; the config form is hidden behind
     *  "设置". Reset on each fresh app session, not on every refresh. */
    private boolean mSmbAutoConnected = false;
    private boolean mSmbConfigOpen = false;
    /** Local-browser settings fold (default folder set/clear, etc.). */
    private boolean mLocalSettingsOpen = false;
    /** Netdisk (WebDAV/115) settings fold - all config lives here so the page
     *  itself stays a clean file-manager directory. */
    private boolean mNetdiskSettingsOpen = false;
    /** Netdisk browser is at the top-level drive list (vs inside a drive). */
    private boolean mNetdiskAtRoot = true;
    /** Which drive is currently open: "115" or "webdav". */
    private String mNetdiskMode = "";
    /** Shares discovered on the host when SMB_SHARE is left empty. */
    private final List<String> mSmbShares = new ArrayList<>();
    /** Relative path of the folder currently selected as a "manga to read". */
    private String mSmbMangaRoot = "";
    // 115 QR login state
    private Manga115Api.QrSession mP115Qr;
    private android.graphics.Bitmap mP115QrBitmap;
    /** 115 online browser state (cid "0" = root). */
    private String mP115Cid = "0";
    private String mP115Title = "115 漫画";
    /** Parent (cid,title) stack so "← 上级" returns to the real parent instead
     *  of always jumping to root. */
    private final java.util.Deque<String[]> mP115ParentStack = new java.util.ArrayDeque<>();
    /** cid -> how many sub-folders that folder had when it was listed. */
    private final java.util.Map<String, Integer> mP115DirCounts = new java.util.HashMap<>();
    private boolean mP115Restored = false;
    private final List<Manga115Api.DirEntry> mP115Entries = new ArrayList<>();
    private String mP115DirStatus = "";
    private String mP115Status = "未登录";
    private final Handler mP115PollHandler = new Handler(Looper.getMainLooper());
    private final Runnable mP115Poll = new Runnable() {
        @Override public void run() { poll115Qr(); }
    };
    /** True while the (expensive) extension scan runs in the background. */
    private boolean mSourceScanning;
    /** Guards against a retry loop when a scan keeps failing. */
    private int mSourceScanTries;
    private final ExecutorService mIoExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "manga-io");
        thread.setDaemon(true);
        return thread;
    });
    /** Remote cover downloads run apart from the scan queue: a dead SMB host
     *  must never delay rebuilding the shelf. */
    private final ExecutorService mCoverExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "manga-cover");
        thread.setDaemon(true);
        return thread;
    });
    /** Sync has its own queue: an unreachable SMB host must not block scans. */
    private final ExecutorService mSyncExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "manga-sync");
        thread.setDaemon(true);
        return thread;
    });
    private final Handler mMain = new Handler(Looper.getMainLooper());
    /** Timestamp guard: a VR pointer can fire several click events for one
     *  physical press; opening the reader repeatedly stacks windows. */
    private long mLastOpenReaderMs = 0L;

    public MangaLibraryWidget(Context aContext) {
        super(aContext);
        initialize();
    }

    private void initialize() {
        mSettings = MangaSettings.get(getContext());
        mSettings.ensureDefaultBindings();
        LayoutInflater.from(getContext()).inflate(R.layout.manga_library, this, true);

        // The old 28sp title row and its shortcut button are gone.
        mTitle = null;
        mPanelSource = findViewById(R.id.panelSourceLabel);
        mPageContainer = findViewById(R.id.pageContainer);
        mLibraryPage = findViewById(R.id.libraryPage);
        mEmptyText = findViewById(R.id.emptyText);
        mGrid = findViewById(R.id.mangaGrid);
        mDragBar = findViewById(R.id.dragBar);

        mFolderThumbScale = Math.max(0.5f, Math.min(2.0f,
                mSettings.getFloat(MangaSettings.FOLDER_THUMB_SCALE, 1.0f)));
        mGrid.setLayoutManager(new GridLayoutManager(getContext(), spanCount()));
        mAdapter = new MangaCoverAdapter(getContext(),
                new MangaCoverAdapter.OnMangaClickListener() {
                    @Override
                    public void onMangaClick(File folder) {
                        // A shelf tap opens the book card, NOT the folder. The
                        // card offers 阅读 / 打开本地文件夹, and back returns to
                        // the shelf instead of walking up the file tree.
                        openBookPage(folder);
                    }
                    @Override
                    public void onRemoteMangaClick(String remoteKey) {
                        openRemoteBookPage(remoteKey);
                    }
                }, this::resetProgress);
        mAdapter.setCompact(mSettings.integer(MangaSettings.LIBRARY_VIEW_MODE) == 1);
        mAdapter.setCardWidth(gridCardWidthPx(spanCount()));
        mGrid.setAdapter(mAdapter);
        setupPageJumpFab();
        // The first layout pass has no measured width yet, so the card width
        // computed above is only a guess (it used a fallback panel width). Once
        // the grid is measured, re-derive columns / cover size. Without this
        // the shelf showed wrong-sized thumbnails until the user switched tabs.
        mGrid.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int width = r - l;
            if (width > 0 && width != mShelfGridWidth) {
                mShelfGridWidth = width;
                // Post: notifyDataSetChanged() during a layout pass throws.
                mMain.post(this::applyShelfGeometry);
            }
        });
        setupLibraryToolbar();
        setupPanelDrag();

        mRoot = new File(mSettings.text(MangaSettings.SOURCE_ROOT));
        String last = mSettings.lastDir();
        mLocalDir = (!last.isEmpty() && new File(last).isDirectory())
                ? new File(last) : Environment.getExternalStorageDirectory();
        mWebDavUrl = mSettings.text(MangaSettings.WEBDAV_URL);

        // Loading 8 extension APKs is a DexClassLoader pass that takes seconds;
        // doing it when the 扩展 page is first opened made the "home" look hung.
        // Warm it up here, off the main thread, so the page is instant.
        mIoExecutor.execute(() -> {
            // Keep the thumbnail cache bounded; it is what makes the shelf
            // appear instantly on a warm start.
            try {
                com.igalia.wolvic.manga.MangaThumbCache.trim(getContext(), 600);
            } catch (Throwable ignored) { }
            try {
                MangaSourceManager.INSTANCE.init(getContext());
            } catch (Throwable t) {
                Log.w(TAG, "source warm-up failed: " + t);
            }
        });

        mPageViews.put(MangaPage.LIBRARY, mLibraryPage);
        for (MangaPage page : MangaPage.values()) {
            if (page == MangaPage.LIBRARY) {
                continue;
            }
            View pageView = createPage(page);
            pageView.setVisibility(GONE);
            mPageContainer.addView(pageView, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT));
            mPageViews.put(page, pageView);
        }
        switchPage(MangaPage.LIBRARY);
    }

    // ------------------------------------------------------------- dragging

    /** Grab the bottom bar to reposition the whole panel.
     *  This deliberately delegates to the SAME native WidgetMover the browser
     *  windows use: BrowserWorld::StartWidgetMove takes the controller ray,
     *  intersects it with the widget plane every frame, converts the hit point
     *  to world metres and clamps translation to +/-1.5m / +/-1.0m. That is why
     *  browser windows glide smoothly and never fly off-screen. A Java-side
     *  onTouch delta cannot reproduce it: MotionEvent coordinates here are 2D
     *  texture pixels (and jump coordinate space on the first MOVE in VR),
     *  while translationX/Y are world units (1 m = 360 units), so adding a raw
     *  pixel delta with no world-space clamp flings the panel out of view. */
    private void setupPanelDrag() {
        if (mDragBar == null) {
            return;
        }
        mDragBar.setOnTouchListener((view, event) -> {
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    if (mWidgetManager != null) {
                        mWidgetManager.startWidgetMove(this,
                                WidgetManagerDelegate.WIDGET_MOVE_BEHAVIOUR_MANGA);
                    }
                    return true;
                case MotionEvent.ACTION_MOVE:
                    // The native mover runs in the render loop; do nothing here.
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (mWidgetManager != null) {
                        mWidgetManager.finishWidgetMove();
                    }
                    return true;
                default:
                    return false;
            }
        });
    }

    /** Long-press a cover to forget its saved reading progress. */
    private void resetProgress(File folder) {
        if (folder == null) {
            return;
        }
        MangaSettings.get(getContext()).progressPrefs().edit()
                .remove("page:" + folder.getAbsolutePath())
                .apply();
        Toast.makeText(getContext(), "已重置阅读进度：" + folder.getName(), Toast.LENGTH_SHORT).show();
        refreshCurrentPage();
        Log.i(TAG, "resetProgress " + folder.getAbsolutePath());
    }

    @Override
    protected void initializeWidgetPlacement(WidgetPlacement aPlacement) {
        Context context = getContext();
        float sizeFactor = MangaSettings.librarySizeFactor(
                MangaSettings.get(context).integer(MangaSettings.LIBRARY_SIZE));
        int windowWidth = (int) (SettingsStore.getInstance(context).getWindowWidth() * sizeFactor);
        int windowHeight = (int) (SettingsStore.getInstance(context).getWindowHeight() * sizeFactor);

        aPlacement.width = windowWidth + mBorderWidth * 2;
        aPlacement.height = windowHeight + mBorderWidth * 2;
        aPlacement.worldWidth = WidgetPlacement.floatDimension(context, R.dimen.window_world_width)
                * (float) windowWidth / (float) SettingsStore.WINDOW_WIDTH_DEFAULT;
        aPlacement.translationY = WidgetPlacement.unitFromMeters(context, R.dimen.window_world_y);
        // Lift the panel so its bottom clears the tray, which floats at the window
        // bottom. The drag bar lets the user reposition it anyway.
        float worldHeightUnits = aPlacement.worldWidth
                * ((float) aPlacement.height / (float) aPlacement.width) * 360.0f;
        // Lift the whole panel well above the tray (which floats at the window
        // bottom). The drag bar lets the user reposition it afterwards.
        aPlacement.translationY += worldHeightUnits * 0.40f;
        // Slightly in front of the browser window so the (detached) tray and the
        // manga content stay alive while the browser window is hidden.
        aPlacement.translationZ = WidgetPlacement.getWindowWorldZMeters(context) + PANEL_Z_OFFSET;
        aPlacement.anchorX = 0.5f;
        aPlacement.anchorY = 0.5f;
        aPlacement.parentHandle = -1;
        aPlacement.cylinder = false;
        aPlacement.visible = false;
        // Same reasoning as the reader: the panel is a VR layer, so the
        // compositor minifies this texture to screen pixels with one bilinear
        // tap. MangaPanelScale sizes it to an exact multiple of the panel's
        // on-screen footprint, derived from the placement itself so calling
        // this again (applyLibrarySize) cannot compound the factor.
        aPlacement.textureScale = MangaPanelScale.textureScale(context, aPlacement);
        Log.i(TAG, "placement y=" + aPlacement.translationY + " z=" + aPlacement.translationZ
                + " tex=" + aPlacement.textureWidth() + "x" + aPlacement.textureHeight()
                + " footprint=" + Math.round(MangaPanelScale.screenFootprintPx(aPlacement))
                + " texScale=" + aPlacement.textureScale);
    }

    @Override
    public void show(@ShowFlags int aShowFlags) {
        refreshCurrentPage();
        super.show(aShowFlags);
        Log.i(TAG, "show page=" + mCurrentPage.name() + " visible=" + isVisible());
    }

    @Override
    public void onResume() {
        applyLibrarySize();
        if (hasStoragePermission()) {
            refreshCurrentPage();
        }
        Log.i(TAG, "onResume page=" + mCurrentPage.name());
    }

    /** Re-applies the 小/中/大 window size and cover scale. Same native path
     *  as the browser window resize (placement -> updateWidgetNative). */
    public void applyLibrarySize() {
        initializeWidgetPlacement(mWidgetPlacement);
        updateWidget();
        if (mAdapter != null) {
            mAdapter.notifyDataSetChanged();
        }
        if (mSourceAdapter != null) {
            mSourceAdapter.notifyDataSetChanged();
        }
    }

    @Override
    public void setVisible(boolean aVisible) {
        super.setVisible(aVisible);
        if (aVisible) {
            refreshCurrentPage();
        }
    }

    @Override
    protected void onDismiss() {
        // Root manga panel: the system Back must not destroy it.
    }

    // ------------------------------------------------------------- pages

    /** Called by VRBrowserActivity when a manga tray tab is pressed. */
    public void showPage(String page) {
        MangaPage target = MangaPage.LIBRARY;
        try {
            target = MangaPage.valueOf(page);
        } catch (Exception ignored) {
        }
        switchPage(target);
    }

    public MangaPage getCurrentPage() {
        return mCurrentPage;
    }

    private View createPage(MangaPage page) {
        LinearLayout content = new LinearLayout(getContext());
        content.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        // Bottom padding is kept minimal: the grid should use every pixel down
        // to the small source label under the panel.
        content.setPadding(pad, pad, pad, dp(6));

        if (page == MangaPage.SOURCE_BROWSE) {
            // Cover grid needs the whole page height; a ScrollView wrapper
            // would fight the RecyclerView for scroll gestures.
            mSourceGrid = new CustomRecyclerView(getContext());
            mSourceGrid.setLayoutManager(new GridLayoutManager(getContext(), spanCount()));
            mPageContents.put(page, content);
            fillPage(page, content);
            return content;
        }

        // Local / SMB / 115 use the full-height unified browser: a compact
        // scrollable header (connection state + actions) on top, the file grid
        // below. A RecyclerView nested in a ScrollView fights it for scrolling,
        // so these pages get their own two-part layout.
        if (page == MangaPage.LOCAL || page == MangaPage.SMB
                || page == MangaPage.WEBDAV || page == MangaPage.HISTORY) {
            LinearLayout root = new LinearLayout(getContext());
            root.setOrientation(LinearLayout.VERTICAL);
            final ScrollView header = new ScrollView(getContext());
            header.addView(content, new ScrollView.LayoutParams(
                    ScrollView.LayoutParams.MATCH_PARENT,
                    ScrollView.LayoutParams.WRAP_CONTENT));
            FrameLayout host = new FrameLayout(getContext());
            root.addView(header, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
            root.addView(host, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
            mPageBrowsers.put(page, host);
            mPageHeaders.put(page, header);
            mPageContents.put(page, content);
            fillPage(page, content);
            syncHeaderVisibility(content);
            return root;
        }

        ScrollView scroll = new ScrollView(getContext());
        scroll.addView(content, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT,
                ScrollView.LayoutParams.WRAP_CONTENT));
        mPageContents.put(page, content);
        fillPage(page, content);
        return scroll;
    }

    private void refreshPage(MangaPage page) {
        LinearLayout content = mPageContents.get(page);
        if (content == null) {
            return;
        }
        content.removeAllViews();
        FrameLayout browserHost = mPageBrowsers.get(page);
        if (browserHost != null) {
            browserHost.removeAllViews();
        }
        fillPage(page, content);
        syncHeaderVisibility(content);
        updateHeaderSize(page);
        updatePageJumpFab();
    }

    /**
     * The header above a browser may only take a slice of the page, otherwise
     * the grid gets squeezed. When there is no browser (config forms, 115 QR
     * login, SMB settings) the header owns the whole page instead, so long
     * forms stay usable and scrollable.
     */
    private void updateHeaderSize(MangaPage page) {
        final ScrollView header = mPageHeaders.get(page);
        final FrameLayout host = mPageBrowsers.get(page);
        final LinearLayout content = mPageContents.get(page);
        if (header == null) {
            return;
        }
        header.post(() -> {
            boolean hasBrowser = host != null && host.getChildCount() > 0;
            ViewGroup.LayoutParams lp = header.getLayoutParams();
            int parentH = ((View) header.getParent()).getHeight();
            int target;
            if (!hasBrowser) {
                target = LinearLayout.LayoutParams.MATCH_PARENT;
            } else {
                int max = parentH * 2 / 5;
                int contentH = content == null ? 0 : content.getHeight();
                target = (max > 0 && contentH > max)
                        ? max : LinearLayout.LayoutParams.WRAP_CONTENT;
            }
            if (lp.height != target) {
                lp.height = target;
                header.setLayoutParams(lp);
            }
        });
    }

    /** Each page keeps its own ScrollView, so hiding and re-showing it used to
     *  preserve the PREVIOUS folder's scroll offset. Always start at the top
     *  when entering a page / opening a different folder. */
    private void scrollPageToTop(MangaPage page) {
        View view = mPageViews.get(page);
        if (view instanceof ScrollView) {
            final ScrollView scroll = (ScrollView) view;
            scroll.post(() -> scroll.scrollTo(0, 0));
        }
    }

    private void openFolderView(File dir, boolean detail) {
        mFolderDir = dir;
        mFolderDetail = detail;
        switchPage(MangaPage.FOLDER);   // switchPage resets the scroll
    }

    private void refreshFolderPage(boolean toTop) {
        refreshPage(MangaPage.FOLDER);
        if (toTop) {
            scrollPageToTop(MangaPage.FOLDER);
        }
    }

    private void fillPage(MangaPage page, LinearLayout content) {
        switch (page) {
            case HISTORY:
                fillHistoryPage(content);
                break;
            case LOCAL:
                fillLocalPage(content);
                break;
            case SMB:
                fillSmbPage(content);
                break;
            case WEBDAV:
                fillWebDavPage(content);
                break;
            case EXTENSIONS:
                fillExtensionsPage(content);
                break;
            case SOURCE_BROWSE:
                fillSourceBrowsePage(content);
                break;
            case SOURCE_MANGA:
                fillSourceMangaPage(content);
                break;
            case SOURCE_SETTINGS:
                fillSourceSettingsPage(content);
                break;
            case SOURCE_OPTIONS:
                fillSourceOptionsPage(content);
                break;
            case SOURCE_TEXT:
                fillSourceTextPage(content);
                break;
            case FOLDER:
                fillFolderPage(content);
                break;
            case BOOK:
                fillBookPage(content);
                break;
            case SETTINGS:
                fillSettingsPage(content);
                break;
            default:
                break;
        }
    }

    private void refreshCurrentPage() {
        if (mCurrentPage == MangaPage.LIBRARY) {
            scanLibrary();
        } else {
            refreshPage(mCurrentPage);
        }
    }

    /** Handles the controller's back button while the bookshelf is showing.
     *  Mirrors the on-screen "返回" buttons: step up one folder / leave a
     *  source sub-page, otherwise fall back to the main bookshelf. */
    public boolean goBack() {
        // A book card is a leaf of the shelf: Back returns to the shelf, never
        // to the parent directory of the book.
        if (mCurrentPage == MangaPage.BOOK) {
            switchPage(MangaPage.LIBRARY);
            return true;
        }
        if (mCurrentPage == MangaPage.FOLDER) {
            File parent = mFolderDir != null ? mFolderDir.getParentFile() : null;
            if (parent != null) {
                openFolderView(parent, false);
                return true;
            }
            switchPage(MangaPage.LIBRARY);
            return true;
        }
        if (mCurrentPage == MangaPage.LOCAL) {
            // Step up one directory, but stop at the configured manga root.
            File parent = mLocalDir != null ? mLocalDir.getParentFile() : null;
            if (parent != null && (mRoot == null || !mLocalDir.equals(mRoot))) {
                mLocalDir = parent;
                mSettings.setLastDir(parent.getAbsolutePath());
                refreshPage(MangaPage.LOCAL);
                return true;
            }
            switchPage(MangaPage.LIBRARY);
            return true;
        }
        if (mCurrentPage == MangaPage.SMB) {
            // The controller back used to fall through to "return to shelf",
            // skipping one directory level (the on-screen ← already worked).
            int slash = mSmbPath == null ? -1 : mSmbPath.lastIndexOf('/');
            if (slash >= 0) {
                mSmbPath = slash > 0 ? mSmbPath.substring(0, slash) : "";
                refreshPage(MangaPage.SMB);
                return true;
            }
            switchPage(MangaPage.LIBRARY);
            return true;
        }
        if (mCurrentPage == MangaPage.WEBDAV) {
            if ("115".equals(mNetdiskMode)) {
                if (!mP115ParentStack.isEmpty()) {
                    String[] parent = mP115ParentStack.pop();
                    mP115Cid = parent[0];
                    mP115Title = parent[1];
                } else {
                    mP115Cid = "0";
                    mP115Title = "115 网盘";
                }
                refreshPage(MangaPage.WEBDAV);
                return true;
            }
            int slash = mWebDavUrl == null ? -1 : mWebDavUrl.lastIndexOf('/', Math.max(0, mWebDavUrl.length() - 2));
            if (slash > 8) {
                mWebDavUrl = mWebDavUrl.substring(0, slash + 1);
                refreshPage(MangaPage.WEBDAV);
                return true;
            }
            switchPage(MangaPage.LIBRARY);
            return true;
        }
        // Back from a manga detail belongs to that source's catalogue, not to
        // the extension list - otherwise every back tap skipped a whole level.
        if (mCurrentPage == MangaPage.SOURCE_MANGA) {
            switchPage(MangaPage.SOURCE_BROWSE);
            return true;
        }
        if (mCurrentPage == MangaPage.SOURCE_SETTINGS
                || mCurrentPage == MangaPage.SOURCE_OPTIONS || mCurrentPage == MangaPage.SOURCE_TEXT) {
            switchPage(MangaPage.EXTENSIONS);
            return true;
        }
        if (mCurrentPage == MangaPage.SOURCE_BROWSE) {
            switchPage(MangaPage.EXTENSIONS);
            return true;
        }
        if (mCurrentPage != MangaPage.LIBRARY) {
            switchPage(MangaPage.LIBRARY);
            return true;
        }
        return false; // already at the bookshelf root
    }

    /** Removes any floating quick sheet (page changes must not keep it). */
    private void dismissQuickSheet() {
        if (mPageContainer == null) {
            return;
        }
        for (int i = mPageContainer.getChildCount() - 1; i >= 0; i--) {
            if (mPageContainer.getChildAt(i) instanceof MangaQuickSheet) {
                mPageContainer.removeViewAt(i);
            }
        }
    }

    private void switchPage(MangaPage page) {
        // Leaving the settings page cancels any in-progress key capture.
        if (mCurrentPage == MangaPage.SETTINGS && page != MangaPage.SETTINGS) {
            MangaKeyCapture.stop();
            if (mSettingsPanel != null) {
                mSettingsPanel.cancelCapture();
            }
        }
        dismissQuickSheet();
        mCurrentPage = page;
        if (page == MangaPage.LIBRARY && mGrid != null && mAdapter != null) {
            // Re-derive columns from the shelf's own tile size: changing the
            // setting must affect the shelf the next time it is shown.
            applyShelfGeometry();
        }
        for (Map.Entry<MangaPage, View> entry : mPageViews.entrySet()) {
            entry.getValue().setVisibility(entry.getKey() == page ? VISIBLE : GONE);
        }
        // The old 28sp title row is gone. The location is now a small centred
        // label in the empty strip at the bottom of the panel.
        if (mPanelSource != null) {
            mPanelSource.setText(sourceLabel(page));
        }
        if (mTitle != null) {
            mTitle.setText(page.label);
        }
        refreshCurrentPage();
        if (page == MangaPage.LIBRARY) {
            maybeAutoPull();
        }
        scrollPageToTop(page);
        updatePageJumpFab();
        // SMB: once configured, auto-connect on entry and show the share as a
        // plain folder list (no repeated setup screen).
        if (page == MangaPage.SMB && smbConfigured() && !mSmbAutoConnected) {
            mSmbAutoConnected = true;
            mSmbConfigOpen = false;
            String def = mSettings.text(MangaSettings.SMB_DEFAULT_PATH);
            mSmbPath = def.isEmpty() ? mSettings.text(MangaSettings.SMB_PATH) : def;
            connectSmb();
        }
        Log.i(TAG, "switchPage " + page.name());
    }

    // --------------------------------------------------------- bookshelf

    /** Card width in px for a grid with [span] columns. */
    private int gridCardWidthPx(int span) {
        int width = mGrid != null && mGrid.getWidth() > 0
                ? mGrid.getWidth() : getWidth();
        if (width <= 0 && mPageContainer != null) {
            width = mPageContainer.getWidth();
        }
        if (width <= 0) {
            width = Math.round(800 * getResources().getDisplayMetrics().density);
        }
        // 12dp margins + 16dp inner padding of one tile.
        return Math.max(1, width / Math.max(1, span) - dp(28));
    }

    private int shelfThumbDp() {
        return Math.max(100, Math.min(300, mSettings.integer(MangaSettings.SHELF_THUMB_SIZE)));
    }

    private int spanCount() {
        if (mSettings.integer(MangaSettings.LIBRARY_VIEW_MODE) == 1) {
            return 1;
        }
        // The shelf has its OWN tile size. It used to share THUMB_SIZE with the
        // file browsers, so shrinking SMB file tiles also shrank the shelf.
        int size = shelfThumbDp();
        int widthPx = mGrid != null && mGrid.getWidth() > 0
                ? mGrid.getWidth() : getWidth();
        int widthDp = widthPx > 0
                ? (int) (widthPx / getResources().getDisplayMetrics().density)
                : 800;
        return Math.max(2, Math.min(10, widthDp / size));
    }

    /**
     * Re-derives columns and cover size from the measured grid and applies the
     * current view mode. Safe to call any time; it is a no-op when nothing
     * changed, which keeps the layout listener from looping.
     */
    private void applyShelfGeometry() {
        if (mGrid == null || mAdapter == null) {
            return;
        }
        int span = spanCount();
        boolean list = mSettings.integer(MangaSettings.LIBRARY_VIEW_MODE) == 1;
        RecyclerView.LayoutManager lm = mGrid.getLayoutManager();
        if (!(lm instanceof GridLayoutManager)
                || ((GridLayoutManager) lm).getSpanCount() != span) {
            mGrid.setLayoutManager(new GridLayoutManager(getContext(), span));
        }
        mAdapter.setCompact(list);
        mAdapter.setCardWidth(list ? 0 : gridCardWidthPx(span));
    }

    private boolean hasStoragePermission() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || mWidgetManager.isPermissionGranted(Manifest.permission.READ_EXTERNAL_STORAGE);
    }

    private void requestStoragePermission() {
        if (mPermissionRequested || Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || Build.VERSION.SDK_INT > Build.VERSION_CODES.Q) {
            return;
        }
        mPermissionRequested = true;
        mWidgetManager.requestPermission(
                mRoot.getAbsolutePath(),
                Manifest.permission.READ_EXTERNAL_STORAGE,
                WidgetManagerDelegate.OriginatorType.APPLICATION,
                new WSession.PermissionDelegate.Callback() {
                    @Override
                    public void grant() {
                        mPermissionRequested = false;
                        Log.i(TAG, "storage permission granted");
                        refreshCurrentPage();
                    }

                    @Override
                    public void reject() {
                        mPermissionRequested = false;
                        Log.w(TAG, "storage permission rejected");
                        if (mCurrentPage == MangaPage.LIBRARY) {
                            showEmptyState("需要存储权限才能读取漫画根目录。请在设置中允许后重新进入。");
                        }
                    }
                });
    }

    private int mScanGeneration = 0;
    /** Bumped by every shelf mutation so a stale background scan is dropped. */
    private int mShelfGeneration = 0;

    // -------------------------------------------------- 最近阅读 floating button

    /** Bottom-right "jump to where I was reading" button for the pages that are
     *  not a file browser (shelf grid and book detail). The browser has its own
     *  copy inside MangaFileBrowser so it can scroll its own list. */
    private void setupPageJumpFab() {
        if (mPageContainer == null || mPageJumpFab != null) {
            return;
        }
        mPageJumpFab = new TextView(getContext());
        mPageJumpFab.setText("▼ 最近阅读");
        mPageJumpFab.setTextSize(15f);
        mPageJumpFab.setTextColor(0xFF80D5D2);
        mPageJumpFab.setBackgroundResource(R.drawable.manga_pill_bg);
        mPageJumpFab.setPadding(dp(18), dp(10), dp(18), dp(10));
        mPageJumpFab.setClickable(true);
        mPageJumpFab.setFocusable(true);
        mPageJumpFab.setVisibility(GONE);
        mPageJumpFab.setOnClickListener(v -> onPageJumpClicked());
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM | Gravity.END;
        lp.setMargins(0, 0, dp(18), dp(18));
        mPageContainer.addView(mPageJumpFab, lp);
    }

    /** Index of the book the user is reading on the shelf; -1 when nothing has
     *  been read yet. */
    private int shelfJumpIndex() {
        int lastMarked = -1;
        for (int i = 0; i < mShelfItems.size(); i++) {
            int state = mShelfItems.get(i).state;
            if (state == MangaReadingState.READING) {
                return i;
            }
            if (state != MangaReadingState.NONE) {
                lastMarked = i;
            }
        }
        return lastMarked;
    }

    private void updatePageJumpFab() {
        if (mPageJumpFab == null) {
            return;
        }
        boolean show = false;
        if (mCurrentPage == MangaPage.LIBRARY) {
            show = shelfJumpIndex() >= 0;
            mPageJumpFab.setText("▼ 最近阅读");
        } else if (mCurrentPage == MangaPage.BOOK) {
            show = mBookJumpRow != null;
            mPageJumpFab.setText("▼ 最近章节");
        }
        mPageJumpFab.setVisibility(show ? VISIBLE : GONE);
        if (show) {
            mPageJumpFab.bringToFront();
        }
    }

    private void onPageJumpClicked() {
        if (mCurrentPage == MangaPage.LIBRARY && mGrid != null) {
            int target = shelfJumpIndex();
            if (target < 0) {
                return;
            }
            RecyclerView.LayoutManager lm = mGrid.getLayoutManager();
            int first = lm instanceof GridLayoutManager
                    ? ((GridLayoutManager) lm).findFirstVisibleItemPosition() : 0;
            mGrid.smoothScrollToPosition(first > 0 ? 0 : target);
            return;
        }
        if (mCurrentPage == MangaPage.BOOK && mBookJumpRow != null) {
            View page = mPageViews.get(MangaPage.BOOK);
            if (!(page instanceof ScrollView)) {
                return;
            }
            ScrollView scroll = (ScrollView) page;
            if (scroll.getScrollY() > dp(8)) {
                scroll.smoothScrollTo(0, 0);
            } else {
                scroll.smoothScrollTo(0, Math.max(0, mBookJumpRow.getTop() - dp(12)));
            }
        }
    }

    /** Directory enumeration and cover discovery run off the UI thread: a
     *  large manga tree must never block app startup or freeze the loading
     *  screen. Only the adapter update is posted back to the main thread. */
    private void scanLibrary() {
        if (!hasStoragePermission()) {
            showEmptyState("需要存储权限才能读取漫画根目录。");
            requestStoragePermission();
            return;
        }
        mRoot = new File(mSettings.text(MangaSettings.SOURCE_ROOT));
        applyShelfGeometry();
        final int generation = ++mScanGeneration;
        final String rootPath = mRoot.getAbsolutePath();
        mIoExecutor.execute(() -> {
            final List<MangaCoverAdapter.MangaItem> items = buildLibraryItems();
            mMain.post(() -> {
                if (generation != mScanGeneration) {
                    return;
                }
                mAdapter.update(items);
                mShelfItems.clear();
                mShelfItems.addAll(items);
                updatePageJumpFab();
                // The adapter may have been measured before the very first
                // layout; re-apply geometry now that there is data to draw.
                applyShelfGeometry();
                if (mCurrentPage == MangaPage.LIBRARY) {
                    if (items.isEmpty()) {
                        showEmptyState("未找到漫画。请把漫画文件夹放到 " + rootPath);
                    } else {
                        mEmptyText.setVisibility(GONE);
                        mGrid.setVisibility(VISIBLE);
                    }
                }
                startRemoteCoverLoads(items);
                Log.i(TAG, "scanLibrary items=" + items.size() + " root=" + rootPath);
            });
        });
    }

    /** Immediately rebuilds the shelf (after 加入书架 / 移出 / 删除). */
    private void refreshShelf() {
        mShelfGeneration++;
        scanLibrary();
    }

    private List<MangaCoverAdapter.MangaItem> buildLibraryItems() {
        final File root = new File(mSettings.text(MangaSettings.SOURCE_ROOT));
        List<File> dirs = new ArrayList<>();
        File[] top = root.listFiles();
        if (top != null) {
            for (File child : top) {
                if (child.isDirectory()) {
                    dirs.add(child);
                }
            }
        }
        // Remote (SMB/115) bookshelf entries are tagged strings, not paths.
        List<String> remoteShelfKeys = new ArrayList<>();
        for (String saved : mSettings.bookshelf()) {
            // NeeView bookmarks are imported as bare smb:// keys; they are
            // remote entries too, not local paths.
            if (saved.startsWith(SHELF_SMB) || saved.startsWith(SHELF_115)
                    || saved.startsWith(SHELF_SRC) || saved.startsWith("smb://")) {
                if (saved.startsWith("smb://")) {
                    saved = SHELF_SMB + saved;   // normalise for all the helpers
                }
                remoteShelfKeys.add(saved);
                continue;
            }
            File extra = new File(saved);
            if (extra.isDirectory() && !dirs.contains(extra)) {
                dirs.add(extra);
            }
        }
        final int libSort = mSettings.integer(MangaSettings.SORT_MODE);
        final java.util.Comparator<File> libCmp =
                SortUtil.comparator(libSort, File::getName, File::lastModified);
        dirs.sort(libCmp);
        // Hard ceiling: an accidental root with thousands of folders must not
        // turn into an unbounded I/O walk.
        if (dirs.size() > 200) {
            dirs = new ArrayList<>(dirs.subList(0, 200));
        }

        final MangaReadingState state = MangaReadingState.get(getContext());
        List<MangaCoverAdapter.MangaItem> items = new ArrayList<>();
        String[] images = mSettings.imageExtensions();
        String[] videos = mSettings.videoExtensions();
        boolean includeHidden = mSettings.bool(MangaSettings.SOURCE_INCLUDE_HIDDEN);
        for (File dir : dirs) {
            if (!includeHidden && dir.getName().startsWith(".")) {
                continue;
            }
            // Covers are always the FIRST IMAGE, even when chapters start with
            // a video: findCoverRecursive only ever looks at image extensions.
            File cover = findCoverRecursive(dir, images, 4);
            boolean hasVideo = hasMediaRecursive(dir, videos, 4);
            if (cover == null && !hasVideo) {
                continue;
            }
            MangaCoverAdapter.MangaItem item =
                    new MangaCoverAdapter.MangaItem(dir, dir.getName(), cover, hasVideo);
            fillLocalShelfMeta(item, dir, state);
            items.add(item);
        }
        // Remote entries first (online, cover downloaded lazily).
        for (String key : remoteShelfKeys) {
            // folder may be @NonNull in MangaItem; use a harmless placeholder.
            MangaCoverAdapter.MangaItem item = new MangaCoverAdapter.MangaItem(
                    new File("/remote"), remoteShelfTitle(key), null, false, key);
            item.cover = cachedRemoteCover(key);
            item.badge = shelfBadge(key);
            fillRemoteShelfMeta(item, key, state);
            items.add(0, item);
        }
        return items;
    }

    /** "12 章 · 42%" for a local folder, plus its read frame state. */
    private void fillLocalShelfMeta(MangaCoverAdapter.MangaItem item, File dir,
                                    MangaReadingState state) {
        String path = dir.getAbsolutePath();
        MangaReadingState.Progress progress = state.progressOfFolder(path);
        item.percent = progress.percent;
        item.state = state.stateOfFolder(path);
        int chapters = countChapterDirs(dir);
        if (hasDirectMedia(dir)) {
            // The folder's own pages are a chapter of the playlist too.
            chapters++;
        }
        StringBuilder meta = new StringBuilder();
        if (chapters > 0) {
            meta.append(chapters).append(" 章");
        } else {
            meta.append("单章");
        }
        if (progress.percent >= 0) {
            meta.append(" · 已读 ").append(progress.percent).append('%');
            if (progress.chapters > 0) {
                meta.append("（").append(progress.doneChapters)
                        .append('/').append(progress.chapters).append(" 章）");
            }
        } else if (item.percent < 0) {
            meta.append(" · 未读");
        }
        item.meta = meta.toString();
    }

    private void fillRemoteShelfMeta(MangaCoverAdapter.MangaItem item, String key,
                                     MangaReadingState state) {
        String prefix = remoteProgressKey(key);
        MangaReadingState.Progress progress = prefix == null
                ? new MangaReadingState.Progress() : state.progressOfFolder(prefix);
        item.percent = progress.percent;
        item.state = prefix == null ? MangaReadingState.NONE : state.stateOfFolder(prefix);
        StringBuilder meta = new StringBuilder(item.badge.isEmpty() ? "在线" : item.badge);
        if (progress.percent >= 0) {
            meta.append(" · 已读 ").append(progress.percent).append('%');
        } else {
            meta.append(" · 未读");
        }
        item.meta = meta.toString();
    }

    private int countChapterDirs(File dir) {
        File[] kids = dir.listFiles();
        if (kids == null) {
            return 0;
        }
        int n = 0;
        for (File kid : kids) {
            if (kid.isDirectory() && !kid.getName().startsWith(".")) {
                n++;
            }
        }
        return n;
    }

    @Nullable
    private static String shelfBadge(String key) {
        if (key.startsWith(SHELF_SMB)) {
            return "SMB";
        }
        if (key.startsWith(SHELF_115)) {
            return "115";
        }
        if (key.startsWith(SHELF_SRC)) {
            return "图源";
        }
        return "";
    }

    /**
     * Canonical progress prefix of a remote shelf entry, matching the chapter
     * keys the reader/loader writes (RemoteManga#key() and the extension key).
     */
    @Nullable
    private String remoteProgressKey(String shelfKey) {
        if (shelfKey.startsWith(SHELF_SMB)) {
            return shelfKey.substring(SHELF_SMB.length());
        }
        if (shelfKey.startsWith(SHELF_115)) {
            String rest = shelfKey.substring(SHELF_115.length());
            int sep = rest.indexOf('|');
            String cid = sep > 0 ? rest.substring(0, sep) : rest;
            return "115:" + cid;
        }
        if (shelfKey.startsWith(SHELF_SRC)) {
            String rest = shelfKey.substring(SHELF_SRC.length());
            int first = rest.indexOf('|');
            int last = rest.lastIndexOf('|');
            if (first < 0 || last <= first) {
                return null;
            }
            return "src:" + rest.substring(0, first) + ":" + rest.substring(first + 1, last);
        }
        return null;
    }

    // ------------------------------------------------- remote shelf covers

    /** Deterministic cache path, so a fetched cover survives restarts. */
    private File shelfCoverFile(String shelfKey) {
        File base = getContext().getExternalCacheDir();
        if (base == null) {
            base = getContext().getCacheDir();
        }
        File dir = new File(base, "shelf-covers");
        dir.mkdirs();
        return new File(dir, stableHash(shelfKey) + ".jpg");
    }

    @Nullable
    private File cachedRemoteCover(String shelfKey) {
        File file = shelfCoverFile(shelfKey);
        return file.isFile() && file.length() > 0 ? file : null;
    }

    /** Kicks off one background download per remote book without a cover. */
    private void startRemoteCoverLoads(List<MangaCoverAdapter.MangaItem> items) {
        for (MangaCoverAdapter.MangaItem item : items) {
            if (item.remoteKey == null || item.cover != null
                    || !item.remoteKey.startsWith(SHELF_SMB)
                    && !item.remoteKey.startsWith(SHELF_115)) {
                continue;
            }
            final String key = item.remoteKey;
            if (!mRemoteCoverPending.add(key)) {
                continue;
            }
            item.coverPending = true;
            mCoverExecutor.execute(() -> {
                File cover = fetchRemoteCover(key);
                mMain.post(() -> {
                    mRemoteCoverPending.remove(key);
                    if (cover != null && mAdapter != null) {
                        mAdapter.setCover(key, cover);
                    }
                    if (cover != null && mCurrentPage == MangaPage.BOOK
                            && key.equals(mBookRemoteKey)) {
                        refreshPage(MangaPage.BOOK);
                    }
                });
            });
        }
    }

    /** Downloads the first image of the first chapter of a remote book. */
    @Nullable
    private File fetchRemoteCover(String shelfKey) {
        try {
            File dest = shelfCoverFile(shelfKey);
            if (dest.isFile() && dest.length() > 0) {
                return dest;
            }
            RemoteManga manga = remoteMangaFor(shelfKey);
            if (manga == null) {
                return null;
            }
            List<RemoteManga.ChapterInfo> chapters = manga.listChapters();
            String[] images = mSettings.imageExtensions();
            for (int c = 0; c < chapters.size() && c < 3; c++) {
                List<RemoteManga.PageInfo> pages = manga.listPages(chapters.get(c));
                for (RemoteManga.PageInfo page : pages) {
                    String hint = page.nameHint == null ? "" : page.nameHint;
                    // Skip videos: a video thumb is a black frame, so the shelf
                    // falls through to the first real image instead.
                    if (!MangaSettings.hasExtension(hint, images)) {
                        continue;
                    }
                    File tmp = new File(dest.getAbsolutePath() + ".tmp");
                    manga.fetchPage(page, tmp);
                    if (tmp.isFile() && tmp.length() > 0) {
                        if (!tmp.renameTo(dest)) {
                            tmp.delete();
                            return null;
                        }
                        return dest;
                    }
                    tmp.delete();
                    return null;
                }
            }
            return null;
        } catch (Throwable t) {
            Log.w(TAG, "shelf cover failed for " + shelfKey + ": " + t);
            return null;
        }
    }

    @Nullable
    private RemoteManga remoteMangaFor(String shelfKey) {
        if (shelfKey.startsWith(SHELF_SMB)) {
            String key = shelfKey.substring(SHELF_SMB.length());
            String rest = key.startsWith("smb://") ? key.substring("smb://".length()) : key;
            int slash = rest.indexOf('/');
            String host = slash > 0 ? rest.substring(0, slash) : rest;
            String shareAndPath = slash > 0 ? rest.substring(slash + 1) : "";
            int s2 = shareAndPath.indexOf('/');
            String share = s2 > 0 ? shareAndPath.substring(0, s2) : shareAndPath;
            String path = s2 > 0 ? shareAndPath.substring(s2 + 1) : "";
            if (host.isEmpty() || share.isEmpty()) {
                return null;
            }
            MangaSmb.Auth auth = new MangaSmb.Auth(host, share,
                    mSettings.text(MangaSettings.SMB_DOMAIN),
                    mSettings.text(MangaSettings.SMB_USER),
                    mSettings.text(MangaSettings.SMB_PASS));
            return smbManga(auth, path);
        }
        if (shelfKey.startsWith(SHELF_115)) {
            String rest = shelfKey.substring(SHELF_115.length());
            int sep = rest.indexOf('|');
            String cid = sep > 0 ? rest.substring(0, sep) : rest;
            String title = sep > 0 ? rest.substring(sep + 1) : "115";
            String cookie = mSettings.text(MangaSettings.P115_COOKIE);
            if (cookie == null || cookie.isEmpty()) {
                return null;
            }
            return p115Manga(cookie, cid, title);
        }
        return null;
    }

    private void showEmptyState(String message) {
        mAdapter.update(new ArrayList<>());
        mEmptyText.setText(message.trim());
        mEmptyText.setVisibility(VISIBLE);
        mGrid.setVisibility(GONE);
    }

    private void openReader(File folder) {
        openLocalSession(folder, null, true);
    }

    /** A local manga is one folder whose media sub-folders are chapters.
     *  Opening a chapter folder directly resolves its parent manga so page
     *  turns can cross into sibling chapters. */
    private void openLocalSession(File folder, String startFilePath, boolean resume) {
        if (folder == null) {
            return;
        }
        long nowOpen = System.currentTimeMillis();
        if (nowOpen - mLastOpenReaderMs < 900L) {
            Log.i(TAG, "openLocalSession suppressed duplicate click");
            return;
        }
        mLastOpenReaderMs = nowOpen;
        Context context = getContext();
        if (!(context instanceof VRBrowserActivity)) {
            return;
        }
        File root = folder;
        List<File> chapters = chapterPlaylist(folder);
        if (chapters.size() < 2) {
            // A lone chapter still belongs to its book, so climb one level and
            // let page turns cross into the sibling chapters - including the
            // parent's own pages when it holds both pages and folders.
            File parent = folder.getParentFile();
            List<File> siblings = chapterPlaylist(parent);
            if (siblings.size() >= 2 && siblings.contains(folder)) {
                root = parent;
                chapters = siblings;
            }
        }
        // A folder that directly contains pages IS a chapter of the manga, not
        // the manga itself. Opening it must stay inside that chapter and only
        // restore its own page - jumping to whichever chapter the whole book
        // was left at is exactly what made "继续阅读" open the wrong chapter.
        final boolean folderIsChapter = hasDirectMedia(folder);
        // ... unless this folder IS the root of the playlist being opened: then
        // the saved index was written by this very list and resuming at it is
        // exactly right (it may point at one of the sub-chapters).
        final boolean ownPlaylist = root.equals(folder);
        int index = Math.max(0, chapters.indexOf(folder));
        int page = 0;
        float frac = 0f;
        if (resume) {
            float[] saved = MangaReaderWidget.readChapterProgress(
                    progressPrefs(), "local:" + root.getAbsolutePath());
            // Resolve the chapter by its KEY when the stored value carries one:
            // the playlist index is only a hint (the PC sync writes it from a
            // partial list of marks) and a wrong index reopened a different
            // chapter, whose page then clamped to the last image.
            String savedKey = MangaReaderWidget.readChapterKey(
                    progressPrefs(), "local:" + root.getAbsolutePath());
            int savedIdx = savedKey == null || savedKey.isEmpty()
                    ? -1 : chapters.indexOf(new File(savedKey));
            if (saved != null && savedIdx < 0) {
                savedIdx = (int) saved[0];
            }
            boolean savedIsThisFolder = savedIdx >= 0 && savedIdx < chapters.size()
                    && chapters.get(savedIdx).equals(folder);
            if (saved != null && (!folderIsChapter || ownPlaylist || savedIsThisFolder)) {
                index = Math.max(0, Math.min(savedIdx, chapters.size() - 1));
                page = (int) saved[1];
                frac = saved[2];
            } else if (saved != null) {
                if (savedIdx == index) {
                    page = (int) saved[1];
                    frac = saved[2];
                } else {
                    page = progressPrefs().getInt(
                            "page:" + chapters.get(index).getAbsolutePath(), 0);
                }
            } else {
                page = progressPrefs().getInt(
                        "page:" + chapters.get(index).getAbsolutePath(), 0);
            }
        } else if (startFilePath != null) {
            for (int i = 0; i < chapters.size(); i++) {
                if (startFilePath.startsWith(
                        chapters.get(i).getAbsolutePath() + File.separator)) {
                    index = i;
                    break;
                }
            }
        } else {
            index = 0;
        }
        MangaChapterSession session = MangaChapterSession.local(
                root, chapters, index, page, frac, startFilePath);
        if (!chapters.isEmpty() && index < chapters.size()) {
            noteHistory(HIST_LOCAL, "local:" + root.getAbsolutePath(), root.getName(),
                    root.getAbsolutePath(), chapters.get(index).getAbsolutePath());
        }
        ((VRBrowserActivity) context).openMangaReaderSession(session);
        Log.i(TAG, "openLocalSession root=" + root.getAbsolutePath()
                + " chapters=" + chapters.size() + " index=" + index + " page=" + page
                + " order=" + summarizeChapters(chapters));
    }

    /** First few chapter names of a playlist, for the log only. */
    private static String summarizeChapters(List<File> chapters) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < chapters.size() && i < 6; i++) {
            if (i > 0) {
                sb.append(" > ");
            }
            sb.append(chapters.get(i).getName());
        }
        if (chapters.size() > 6) {
            sb.append(" > …");
        }
        return sb.toString();
    }

    /** True when [dir] holds image/video files itself (so it is a chapter). */
    private boolean hasDirectMedia(File dir) {
        File[] files = dir == null ? null : dir.listFiles();
        if (files == null) {
            return false;
        }
        String[] images = mSettings.imageExtensions();
        String[] videos = mSettings.videoExtensions();
        for (File file : files) {
            if (file.isFile() && (MangaSettings.hasExtension(file.getName(), images)
                    || MangaSettings.hasExtension(file.getName(), videos))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Chapter playlist of a local manga root, in reading order.
     *
     * <p>A folder that holds pages itself is a chapter of its own, and it comes
     * first: reading a folder that holds both pages and sub-folders shows the
     * pages, then walks into the sub-folders one by one, and only after the
     * last sub-chapter does the reader cross into the next chapter of the book.
     * Turning back goes the other way round - sub-chapters in reverse, then the
     * folder's own pages. Before this, such a folder's own images could not be
     * reached at all: the playlist only ever contained its sub-folders.
     *
     * <p>Folders that hold no pages are pure containers (a "卷" folder, a
     * mirrored download root) and are expanded in place instead of becoming an
     * empty chapter.
     */
    private List<File> chapterPlaylist(File root) {
        List<File> out = new ArrayList<>();
        if (root == null || !root.isDirectory()) {
            return out;
        }
        if (hasDirectMedia(root)) {
            out.add(root);
        }
        appendChapterDirs(root, out, 0);
        if (out.isEmpty()) {
            out.add(root);
        }
        return out;
    }

    private void appendChapterDirs(File dir, List<File> out, int depth) {
        // Deep nesting is rare and a cycle would be fatal: cap the walk.
        if (depth >= 5) {
            return;
        }
        for (File child : mediaSubDirs(dir)) {
            if (hasDirectMedia(child)) {
                if (!out.contains(child)) {
                    out.add(child);
                }
                appendChapterDirs(child, out, depth + 1);
            } else {
                // Container only: its own entry would open an empty chapter.
                appendChapterDirs(child, out, depth + 1);
            }
        }
    }

    private List<File> mediaSubDirs(File dir) {
        List<File> out = new ArrayList<>();
        File[] children = dir == null ? null : dir.listFiles();
        if (children == null) {
            return out;
        }
        String[] images = mSettings.imageExtensions();
        String[] videos = mSettings.videoExtensions();
        boolean includeHidden = mSettings.bool(MangaSettings.SOURCE_INCLUDE_HIDDEN);
        for (File child : children) {
            if (!child.isDirectory()
                    || (!includeHidden && child.getName().startsWith("."))) {
                continue;
            }
            if (hasMediaRecursive(child, images, 2) || hasMediaRecursive(child, videos, 2)) {
                out.add(child);
            }
        }
        out.sort((a, b) -> mSettings.bool(MangaSettings.SOURCE_NATURAL_SORT)
                ? MangaCoverAdapter.naturalCompare(a.getName(), b.getName())
                : a.getName().compareToIgnoreCase(b.getName()));
        return out;
    }

    // ---------------------------------------------- bookshelf toolbar

    private void setupLibraryToolbar() {
        // Defer adding the extra row until after the initial layout pass. A
        // synchronous insertion into a weighted LinearLayout during startup
        // forces an extra full measure while the RecyclerView is binding.
        post(this::buildLibraryToolbar);
    }

    private void buildLibraryToolbar() {
        if (mLibraryPage == null) {
            return;
        }
        // Same pill language as the file browser header: one rounded strip with
        // transparent buttons, instead of four opaque Buttons in different
        // colours (the last piece of the old UI).
        LinearLayout bar = new LinearLayout(getContext());
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundResource(R.drawable.manga_action_bar_bg);
        bar.setPadding(dp(6), dp(5), dp(6), dp(5));
        mLibraryPage.addView(bar, 0, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        mShelfViewButton = shelfPill("", v -> toggleShelfView());
        mShelfSizeButton = shelfPill("", v -> cycleShelfSize());
        mShelfSortButton = shelfPill("", v -> cycleShelfSort());
        bar.addView(mShelfViewButton);
        bar.addView(mShelfSizeButton);
        bar.addView(mShelfSortButton);
        bar.addView(shelfPill("▶ 继续阅读", v -> continueLastReading()));

        View spacer = new View(getContext());
        bar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        bar.addView(shelfPill("☁ 同步", v -> runSync(false)));
        bar.addView(shelfPill("☑ 多选", v -> setShelfSelectionMode(true)));

        LinearLayout sel = new LinearLayout(getContext());
        sel.setOrientation(LinearLayout.HORIZONTAL);
        sel.setGravity(Gravity.CENTER_VERTICAL);
        sel.setBackgroundResource(R.drawable.manga_action_bar_bg);
        sel.setPadding(dp(6), dp(5), dp(6), dp(5));
        sel.setVisibility(GONE);
        mLibraryPage.addView(sel, 1, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        mShelfSelectionBar = sel;

        mShelfSelectAll = shelfPill("全选", v -> shelfSelectAll());
        mShelfSelectInfo = shelfPill("已选 0 项", null);
        mShelfSelectInfo.setTextColor(0xFF80D5D2);
        sel.addView(mShelfSelectAll);
        sel.addView(mShelfSelectInfo, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        sel.addView(shelfPill("移出书架", v -> removeSelectedFromShelf()));
        sel.addView(shelfPill("🗑 删除", v -> deleteSelectedShelfItems()));
        sel.addView(shelfPill("取消", v -> setShelfSelectionMode(false)));

        if (mAdapter != null) {
            mAdapter.setSelectionListener(this::onShelfSelectionChanged);
        }
        refreshShelfToolbarLabels();
    }

    /** One transparent pill inside the shelf action strip. */
    private TextView shelfPill(String text, View.OnClickListener click) {
        TextView pill = new TextView(getContext());
        pill.setText(text);
        pill.setTextSize(15f);
        pill.setTextColor(0xFFDCE4E2);
        pill.setSingleLine(true);
        pill.setGravity(Gravity.CENTER);
        pill.setBackgroundResource(R.drawable.manga_pill_bg);
        pill.setPadding(dp(14), dp(8), dp(14), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(6);
        pill.setLayoutParams(lp);
        if (click != null) {
            pill.setClickable(true);
            pill.setFocusable(true);
            pill.setOnClickListener(click);
        }
        return pill;
    }

    private void refreshShelfToolbarLabels() {
        if (mShelfViewButton != null) {
            mShelfViewButton.setText(mSettings.integer(MangaSettings.LIBRARY_VIEW_MODE) == 1
                    ? "☰ 列表" : "▦ 图标");
        }
        if (mShelfSizeButton != null) {
            int size = shelfThumbDp();
            String name = size <= 130 ? "小" : size >= 220 ? "大" : "中";
            // Tile size of the SHELF only. The file browsers keep their own
            // size (设置 → 缩略图大小), so one never resizes the other.
            mShelfSizeButton.setText("⤢ 缩略图 " + name);
        }
        if (mShelfSortButton != null) {
            mShelfSortButton.setText("↕ " + SortUtil.label(mSettings.integer(MangaSettings.SORT_MODE)));
        }
    }

    private void toggleShelfView() {
        int next = mSettings.integer(MangaSettings.LIBRARY_VIEW_MODE) == 1 ? 0 : 1;
        mSettings.put(MangaSettings.LIBRARY_VIEW_MODE, next);
        applyShelfGeometry();
        refreshShelfToolbarLabels();
    }

    /** Quick presets for the shelf tile size; the precise value is a slider
     *  in 设置 → 书架缩略图大小. */
    private void cycleShelfSize() {
        int size = shelfThumbDp();
        int next = size <= 130 ? 170 : size < 220 ? 240 : 120;
        mSettings.put(MangaSettings.SHELF_THUMB_SIZE, next);
        mSettings.put(MangaSettings.LIBRARY_VIEW_MODE, 0); // tiles only make sense in the grid
        applyShelfGeometry();
        refreshShelfToolbarLabels();
        Toast.makeText(getContext(), "缩略图 " + next + " dp", Toast.LENGTH_SHORT).show();
    }

    private void cycleShelfSort() {
        int next = SortUtil.next(mSettings.integer(MangaSettings.SORT_MODE));
        mSettings.put(MangaSettings.SORT_MODE, next);
        refreshShelfToolbarLabels();
        scanLibrary();
    }

    // ------------------------------------------------------ cross-device sync

    /** External trigger (ADB broadcast / automation): enable the direct
     *  NeeView sync and run one cycle. */
    public void syncFromExternal() {
        mSettings.put(MangaSettings.SYNC_ENABLED, true);
        mSettings.put(MangaSettings.SYNC_NEEV_DIRECT, true);
        runSync(false);
    }

    /** Runs a pull→merge→push cycle off the UI thread. */
    private void runSync(boolean automatic) {
        if (!mSettings.bool(MangaSettings.SYNC_ENABLED)) {
            if (!automatic) {
                Toast.makeText(getContext(), "请先在设置 → 跨设备同步中启用", Toast.LENGTH_LONG).show();
            }
            return;
        }
        if (mSyncRunning) {
            if (!automatic) {
                Toast.makeText(getContext(), "上次同步还没结束", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        mSyncRunning = true;
        if (!automatic) {
            Toast.makeText(getContext(), "正在同步…", Toast.LENGTH_SHORT).show();
        }
        mSyncExecutor.execute(() -> {
            final MangaSync.Result result = mSettings.bool(MangaSettings.SYNC_NEEV_DIRECT)
                    ? MangaNeeViewSync.sync(getContext(), mSettings)
                    : MangaSync.sync(getContext(), mSettings);
            mLastAutoPullMs = System.currentTimeMillis();
            mLastAutoPushMs = mLastAutoPullMs;
            mMain.post(() -> {
                mSyncRunning = false;
                // A push that arrived while this cycle was running.
                if (mPushPending) {
                    mMain.post(mPushRetry);
                }
                // Silent when automatic: an unreachable share must not
                // interrupt someone who just opened a book.
                if (!automatic || !result.ok) {
                    Toast.makeText(getContext(), result.message,
                            result.ok ? Toast.LENGTH_SHORT : Toast.LENGTH_LONG).show();
                }
                if (result.ok) {
                    refreshShelf();
                    refreshPage(MangaPage.HISTORY);
                    if (mCurrentPage == MangaPage.BOOK) {
                        refreshPage(MangaPage.BOOK);
                    }
                }
            });
        });
    }

    /** Entering the shelf may pull remote changes (1 min; 20 s when a book
     *  was just opened so a page left on the PC is picked up quickly). */
    private void maybeAutoPull() {
        if (!mSettings.bool(MangaSettings.SYNC_ENABLED)
                || !mSettings.bool(MangaSettings.SYNC_AUTO_PULL)) {
            return;
        }
        long gap = System.currentTimeMillis() - mLastAutoPullMs;
        if (gap < (mForcePullNext ? 20_000L : 60_000L)) {
            return;
        }
        mForcePullNext = false;
        runSync(true);
    }

    /** After reading, push the freshly written chapter mark (debounced).
     *  Leaving the reader can happen twice inside the 30 s window (read two
     *  pages, back, read two more); the second exit used to be dropped and the
     *  PC never saw that progress, so a blocked push is re-armed instead. */
    private void maybeAutoPush() {
        if (!mSettings.bool(MangaSettings.SYNC_ENABLED)
                || !mSettings.bool(MangaSettings.SYNC_AUTO_PUSH)) {
            mPushPending = false;
            return;
        }
        mPushPending = true;
        long wait = 30 * 1000L - (System.currentTimeMillis() - mLastAutoPushMs);
        if (wait > 0) {
            mMain.removeCallbacks(mPushRetry);
            mMain.postDelayed(mPushRetry, wait + 300L);
            return;
        }
        // A cycle is already running: runSync() would drop the request
        // silently. Keep the flag and retry from the completion callback.
        if (mSyncRunning) {
            return;
        }
        mPushPending = false;
        runSync(true);
    }

    private void continueLastReading() {
        String path = mSettings.lastReadFolder();
        File folder = path.isEmpty() ? null : new File(path);
        if (folder == null || !folder.isDirectory()) {
            Toast.makeText(getContext(), "还没有阅读记录", Toast.LENGTH_SHORT).show();
            return;
        }
        continueReading(folder);
    }

    // -------------------------------------------------- shelf multi-select

    private void setShelfSelectionMode(boolean on) {
        if (mAdapter == null) {
            return;
        }
        mAdapter.setSelectionMode(on);
        if (mShelfSelectionBar != null) {
            mShelfSelectionBar.setVisibility(on ? VISIBLE : GONE);
        }
        if (!on) {
            onShelfSelectionChanged(0, mAdapter.totalCount());
        }
    }

    private void onShelfSelectionChanged(int selected, int total) {
        if (mShelfSelectInfo == null) {
            return;
        }
        mShelfSelectInfo.setText(selected == 0
                ? "点选漫画，长按也可多选" : ("已选 " + selected + " 项"));
        if (mShelfSelectAll != null) {
            mShelfSelectAll.setText(total > 0 && selected == total ? "取消全选" : "全选");
        }
    }

    private void shelfSelectAll() {
        if (mAdapter == null) {
            return;
        }
        boolean all = mAdapter.selectedCount() > 0
                && mAdapter.selectedCount() == mAdapter.totalCount();
        mAdapter.selectAll(!all);
    }

    private void removeSelectedFromShelf() {
        if (mAdapter == null) {
            return;
        }
        List<MangaCoverAdapter.MangaItem> items = mAdapter.selectedItems();
        if (items.isEmpty()) {
            Toast.makeText(getContext(), "请先选择漫画", Toast.LENGTH_SHORT).show();
            return;
        }
        int removed = 0;
        for (MangaCoverAdapter.MangaItem item : items) {
            String key = item.remoteKey != null ? item.remoteKey : item.folder.getAbsolutePath();
            if (mSettings.isInBookshelf(key)) {
                mSettings.removeFromBookshelf(key);
                removed++;
            }
        }
        if (removed == 0) {
            Toast.makeText(getContext(), "根目录下的文件夹会自动显示，删除请用「🗑 删除」",
                    Toast.LENGTH_LONG).show();
            return;
        }
        Toast.makeText(getContext(), "已移出 " + removed + " 部", Toast.LENGTH_SHORT).show();
        setShelfSelectionMode(false);
        scanLibrary();
    }

    private void deleteSelectedShelfItems() {
        if (mAdapter == null) {
            return;
        }
        final List<MangaCoverAdapter.MangaItem> items = mAdapter.selectedItems();
        if (items.isEmpty() || mPageContainer == null) {
            Toast.makeText(getContext(), "请先选择漫画", Toast.LENGTH_SHORT).show();
            return;
        }
        StringBuilder names = new StringBuilder();
        int localCount = 0;
        for (int i = 0; i < items.size() && i < 4; i++) {
            if (i > 0) {
                names.append("、");
            }
            names.append(items.get(i).title);
        }
        if (items.size() > 4) {
            names.append(" 等 ").append(items.size()).append(" 部");
        }
        for (MangaCoverAdapter.MangaItem item : items) {
            if (item.remoteKey == null) {
                localCount++;
            }
        }
        final int localTotal = localCount;
        int remoteCount = 0;
        int srcCount = 0;
        for (MangaCoverAdapter.MangaItem item : items) {
            if (item.remoteKey == null) {
                continue;
            }
            if (item.remoteKey.startsWith(SHELF_SRC)) {
                srcCount++;
            } else {
                remoteCount++;
            }
        }
        final int remoteTotal = remoteCount;
        final int srcTotal = srcCount;
        MangaQuickSheet sheet = MangaQuickSheet.open(mPageContainer, "删除", s -> {
            s.section("将处理");
            s.caption(names.toString());
            s.divider();
            if (localTotal > 0) {
                s.hint("本地：" + localTotal + " 部，会删除文件夹里的图片 / 视频，无法恢复。");
            }
            if (remoteTotal > 0) {
                // Same as the file browser's delete: the whole book folder goes
                // away on the NAS / 115, not just the shelf entry. "移出书架"
                // (the NeeView bookmark equivalent) is a separate button.
                s.hint("SMB / 115：" + remoteTotal + " 部，会删除共享 / 网盘上的"
                        + "整本文件夹（含全部章节），无法恢复。");
            }
            if (srcTotal > 0) {
                s.hint("扩展源：" + srcTotal + " 部，只能移出书架（网站内容无法删除）。");
            }
            if (remoteTotal > 0 || localTotal > 0) {
                s.hint("只想取消收藏请用「移出书架」，它不会删任何文件。");
            }
        }, new MangaQuickSheet.DismissListener() {
            @Override
            public void onConfirm() {
                performShelfDelete(items);
            }
        });
        sheet.withFooter(false);
    }

    /** Path of an SMB shelf key relative to the share root, or null. */
    private String smbRelFromShelfKey(String shelfKey) {
        if (shelfKey == null || !shelfKey.startsWith(SHELF_SMB)) {
            return null;
        }
        String key = MangaSync.repairSmbKey(shelfKey.substring(SHELF_SMB.length()), mSettings);
        String prefix = "smb://" + mSettings.text(MangaSettings.SMB_HOST) + "/"
                + mSettings.text(MangaSettings.SMB_SHARE) + "/";
        if (key == null || !key.startsWith(prefix)) {
            return null;
        }
        String rel = key.substring(prefix.length());
        while (rel.endsWith("/")) {
            rel = rel.substring(0, rel.length() - 1);
        }
        return rel.isEmpty() ? null : rel;
    }

    /** 115 cid of a shelf key (the part before '|'), or null. */
    private String cidFromShelfKey(String shelfKey) {
        if (shelfKey == null || !shelfKey.startsWith(SHELF_115)) {
            return null;
        }
        String rest = shelfKey.substring(SHELF_115.length());
        int sep = rest.indexOf('|');
        String cid = sep > 0 ? rest.substring(0, sep) : rest;
        return cid.isEmpty() ? null : cid;
    }

    private void performShelfDelete(final List<MangaCoverAdapter.MangaItem> items) {
        mIoExecutor.execute(() -> {
            int deleted = 0;
            int unlinked = 0;
            int failed = 0;
            String lastError = null;
            final MangaReadingState state = MangaReadingState.get(getContext());
            for (MangaCoverAdapter.MangaItem item : items) {
                final String key = item.remoteKey != null
                        ? item.remoteKey : (item.folder == null ? "" : item.folder.getAbsolutePath());
                if (item.remoteKey == null) {
                    if (item.folder != null && item.folder.isDirectory()
                            && deleteRecursiveLocal(item.folder)) {
                        deleted++;
                    }
                    state.forgetPrefix(item.folder == null ? "" : item.folder.getAbsolutePath());
                } else if (item.remoteKey.startsWith(SHELF_SMB)) {
                    String rel = smbRelFromShelfKey(item.remoteKey);
                    if (rel == null) {
                        failed++;
                        lastError = "SMB 地址无法解析（主机 / 共享已改变？）";
                    } else {
                        try {
                            MangaSmb.delete(smbAuth(),
                                    java.util.Collections.singletonList(rel));
                            deleted++;
                            state.forgetPrefix("remote:smb://"
                                    + mSettings.text(MangaSettings.SMB_HOST) + "/"
                                    + mSettings.text(MangaSettings.SMB_SHARE) + "/" + rel);
                        } catch (Exception e) {
                            failed++;
                            lastError = e.getMessage();
                            Log.w(TAG, "shelf delete SMB failed " + rel + ": " + e.getMessage());
                        }
                    }
                } else if (item.remoteKey.startsWith(SHELF_115)) {
                    String cid = cidFromShelfKey(item.remoteKey);
                    String cookie = mSettings.text(MangaSettings.P115_COOKIE);
                    if (cid == null || cookie == null || cookie.isEmpty()) {
                        failed++;
                        lastError = "115 未登录，无法删除网盘文件";
                    } else {
                        try {
                            String parent = Manga115Api.findParentCid(cookie, cid);
                            Manga115Api.deleteFiles(cookie, parent,
                                    java.util.Collections.singletonList(cid));
                            deleted++;
                            state.forgetPrefix("115:" + cid);
                        } catch (Exception e) {
                            failed++;
                            lastError = e.getMessage();
                            Log.w(TAG, "shelf delete 115 failed " + cid + ": " + e.getMessage());
                        }
                    }
                }
                // Extension entries have no deletable file: unlink only.
                if (mSettings.isInBookshelf(key)) {
                    mSettings.removeFromBookshelf(key);
                    unlinked++;
                }
            }
            final int d = deleted;
            final int u = unlinked;
            final int f = failed;
            final String err = lastError;
            mMain.post(() -> {
                String msg = "已删除并移出 " + d + " 部";
                if (u > d) {
                    msg = "已从书架移除 " + u + " 部";
                }
                if (f > 0) {
                    msg += " · " + f + " 部失败：" + (err == null ? "未知错误" : err);
                }
                Toast.makeText(getContext(), msg, Toast.LENGTH_LONG).show();
                setShelfSelectionMode(false);
                scanLibrary();
            });
        });
    }

    // ------------------------------------------- ONLINE remote manga (SMB/115)

    private static final String SHELF_SMB = "remote:smb:";
    private static final String SHELF_115 = "remote:115:";
    /** Extension entry: remote:src:&lt;sourceId&gt;|&lt;mangaUrl&gt;|&lt;title&gt; */
    private static final String SHELF_SRC = "remote:src:";

    /** Cycles the shared sort mode and refreshes the relevant listing page. */
    private void cycleSortAndApply(MangaPage page) {
        int next = SortUtil.next(mSettings.integer(MangaSettings.SORT_MODE));
        mSettings.put(MangaSettings.SORT_MODE, next);
        Toast.makeText(getContext(), "排序：" + SortUtil.label(next), Toast.LENGTH_SHORT).show();
        if (page == MangaPage.LIBRARY) {
            scanLibrary();
        } else {
            refreshPage(page);
        }
    }

    /** Stable cache dir for one remote chapter: <cache>/remote-manga/<hash(key)>/<chapterIdx>. */
    private File remoteChapterDir(RemoteManga manga, int chapterIndex) {
        File base = getContext().getExternalCacheDir();
        if (base == null) base = getContext().getCacheDir();
        return new File(new File(base, "remote-manga"),
                stableHash(manga.key()) + File.separator + chapterIndex);
    }

    private static String stableHash(String s) {
        int h = (s == null ? 0 : s.hashCode()) & 0x7fffffff;
        return String.format(java.util.Locale.ROOT, "%08x", h);
    }

    /** Video prefetch buffer in bytes, clamped to the app-heap-safe range.
     *  Old builds allowed up to 256 MB which OOM-crashed on open. */
    private int videoBufferBytes() {
        int mb = mSettings.integer(MangaSettings.VIDEO_BUFFER_MB);
        mb = Math.max(4, Math.min(20, mb));
        return mb * 1024 * 1024;
    }

    /** Builds a remote source with the SAME sort config the file browser uses,
     *  so the reader's page order == the folder listing order. */
    private RemoteManga smbManga(MangaSmb.Auth auth, String path) {
        return new SmbRemoteManga(auth, path,
                concat(mSettings.imageExtensions(), mSettings.videoExtensions()),
                mSettings.videoExtensions(),
                mSettings.integer(MangaSettings.SORT_MODE),
                mSettings.bool(MangaSettings.SORT_VIDEO_FIRST),
                videoBufferBytes());
    }

    /** Opens an SMB folder at [pageName], promoting to the parent manga when
     *  this folder is one chapter among several — so the reader can turn
     *  chapters just like the local file browser. */
    private void openSmbAtChapter(final MangaSmb.Auth auth, final String folder,
                                  final String pageName) {
        // Probing the share takes a couple of SMB round trips. Without a gate
        // every tap of the same file queued another probe on the single IO
        // thread and they all opened a reader once they came back — which
        // looked like "no response, then several readers at once".
        long now = System.currentTimeMillis();
        if (mSmbOpenPending || now - mLastOpenReaderMs < 700L) {
            Log.i(TAG, "openSmbAtChapter suppressed (pending=" + mSmbOpenPending + ")");
            return;
        }
        mSmbOpenPending = true;
        final long seq = ++mSmbOpenSeq;
        if (getContext() != null) {
            Toast.makeText(getContext(), "正在打开…", Toast.LENGTH_SHORT).show();
        }
        mProbeExecutor.execute(() -> {
            String root = folder;
            boolean promote = false;
            try {
                Boolean known = mSmbChapterProbe.get(folder);
                promote = known != null ? known : probeChapterSiblings(auth, folder);
                if (known == null && seq == mSmbOpenSeq) {
                    mSmbChapterProbe.put(folder, promote);
                }
                if (promote) {
                    int slash = folder.lastIndexOf('/');
                    if (slash > 0) {
                        root = folder.substring(0, slash);
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "openSmbAtChapter probe failed: " + e.getMessage());
            }
            final String openRoot = root;
            final String hint = promote
                    ? folder.substring(folder.lastIndexOf('/') + 1) : null;
            mMain.post(() -> {
                mSmbOpenPending = false;
                mOpenChapterHint = hint;
                openRemoteManga(smbManga(auth, openRoot), pageName);
            });
        });
    }

    /** True when [folder] is itself a chapter (loose media) living next to
     *  other chapter folders, i.e. the parent is the book to open.
     *  onOpen only fires for media files, so the folder is known to hold pages
     *  already — the extra "list itself" round trip is skipped and only a few
     *  siblings are probed, keeping the wait short on a slow share. */
    private boolean probeChapterSiblings(MangaSmb.Auth auth, String folder) throws Exception {
        String[] media = concat(mSettings.imageExtensions(), mSettings.videoExtensions());
        int slash = folder.lastIndexOf('/');
        if (slash <= 0) {
            return false;
        }
        String parent = folder.substring(0, slash);
        int checked = 0;
        int withMedia = 0;
        for (MangaSmb.Entry e : MangaSmb.list(auth, parent)) {
            if (!e.directory) {
                continue;
            }
            if (++checked > 3) {
                break;
            }
            for (MangaSmb.Entry kid : MangaSmb.list(auth, e.path)) {
                if (!kid.directory && MangaSmb.isMediaFile(kid.name, media)) {
                    withMedia++;
                    break;
                }
            }
        }
        return checked >= 2 && withMedia >= 2;
    }

    private RemoteManga p115Manga(String cookie, String cid, String title) {
        return new Netdisk115RemoteManga(cookie, cid, title,
                concat(mSettings.imageExtensions(), mSettings.videoExtensions()),
                mSettings.videoExtensions(),
                mSettings.integer(MangaSettings.SORT_MODE),
                mSettings.bool(MangaSettings.SORT_VIDEO_FIRST),
                videoBufferBytes());
    }

    /** Opens a remote manga ONLINE: chapters are listed first (no image
     *  download), then the reader fetches pages on demand with the same
     *  layered/concurrent pipeline as extension sources. */
    private void openRemoteManga(final RemoteManga manga) {
        openRemoteManga(manga, null);
    }

    /** [startPageName] positions the reader at a specific image of the folder
     *  (used when the user taps one file: open the WHOLE manga at that page). */
    private void openRemoteManga(final RemoteManga manga, final String startPageName) {
        openRemoteManga(manga, startPageName, false);
    }

    /** @param fromStart true = "开始阅读" (chapter 1, page 1), false = resume. */
    private void openRemoteManga(final RemoteManga manga, final String startPageName,
                                final boolean fromStart) {
        // Guard against repeated VR clicks opening the same reader many times.
        long now = System.currentTimeMillis();
        if (now - mLastOpenReaderMs < 900L) {
            Log.i(TAG, "openRemoteManga suppressed duplicate click");
            return;
        }
        mLastOpenReaderMs = now;
        Toast.makeText(getContext(), "正在读取 " + manga.title() + " 的章节…", Toast.LENGTH_SHORT).show();
        mIoExecutor.execute(() -> {
            try {
                final String chapterHint = mOpenChapterHint;
                mOpenChapterHint = null;
                final List<RemoteManga.ChapterInfo> chapters = manga.listChapters();
                if (chapters.isEmpty()) {
                    mMain.post(() -> {
                        Toast.makeText(getContext(), "该文件夹内没有子章节", Toast.LENGTH_SHORT).show();
                    });
                    return;
                }
                final List<File> dirs = new ArrayList<>();
                for (int i = 0; i < chapters.size(); i++) {
                    dirs.add(remoteChapterDir(manga, i));
                }
                // Restore reading progress by the same key the reader saves.
                int index = 0;
                int page = 0;
                float frac = 0f;
                // A forced position (电脑最近阅读 → 继续阅读) wins over every
                // heuristic: the user asked for THAT chapter and THAT image.
                final String forcedKey = mForceChapterKey;
                final int forcedPage = mForcePage;
                mForceChapterKey = null;
                mForcePage = -1;
                boolean forced = false;
                if (!fromStart && forcedKey != null) {
                    int forcedIndex = indexOfChapterKey(chapters, forcedKey);
                    if (forcedIndex >= 0) {
                        index = forcedIndex;
                        page = Math.max(0, forcedPage);
                        frac = 0f;
                        forced = true;
                    }
                }
                if (!fromStart && !forced) {
                    // 继续阅读 means "go to the furthest chapter that has a
                    // record", not "the chapter opened last": reading 100 then
                    // flicking back to 10 must still resume at 100.
                    int[] furthest = furthestRecordedChapter(manga, chapters);
                    if (furthest != null) {
                        index = furthest[0];
                        page = furthest[1];
                    } else {
                        float[] saved = MangaReaderWidget.readChapterProgress(
                                progressPrefs(), "remote:" + manga.key());
                        if (saved != null) {
                            index = Math.max(0, Math.min((int) saved[0], chapters.size() - 1));
                            page = (int) saved[1];
                            frac = saved[2];
                        }
                    }
                }
                // Tapping a chapter row opens the whole book at that chapter so
                // the reader keeps prev/next chapter navigation.
                if (chapterHint != null && (startPageName == null || startPageName.isEmpty())) {
                    int hinted = indexOfChapter(chapters, chapterHint);
                    if (hinted >= 0) {
                        index = hinted;
                        MangaReadingState.Chapter mark = MangaReadingState.get(getContext())
                                .chapter(manga.chapterKey(chapters.get(hinted)));
                        page = mark == null ? 0 : mark.resumePage();
                        frac = 0f;
                    }
                }
                // If the user tapped a specific file, position the reader at
                // that image instead of at the saved/first page.
                if (startPageName != null && !startPageName.isEmpty()) {
                    int[] found = locateRemotePage(manga, chapters, startPageName, chapterHint);
                    if (found != null) {
                        index = found[0];
                        page = found[1];
                        frac = 0f;
                    }
                }
                final int fi = index, fp = page;
                final float ff = frac;
                mMain.post(() -> {
                    MangaChapterSession session = MangaChapterSession.remote(
                            getContext(), manga, chapters, dirs, fi, fp, ff);
                    if (fi >= 0 && fi < chapters.size()) {
                        if (manga.key().startsWith("115:")) {
                            // Remember the X: path of this chapter so the
                            // NeeView sync can translate 115:<cid> <-> X:/… .
                            String cname = chapters.get(fi).name.replace('\\', '/');
                            String bname = manga.title().replace('\\', '/');
                            String pc = "X:/" + (cname.equals(bname) ? bname : bname + "/" + cname);
                            mSettings.put115Path(manga.chapterKey(chapters.get(fi)), pc);
                        }
                        noteHistory(manga.key().startsWith("115:") ? HIST_115 : HIST_SMB,
                                manga.key(), manga.title(), manga.key(),
                                manga.chapterKey(chapters.get(fi)));
                    }
                    ((VRBrowserActivity) getContext()).openMangaReaderSession(session);
                    Log.i(TAG, "openRemoteManga " + manga.key()
                            + " chapters=" + chapters.size() + " index=" + fi);
                });
            } catch (Exception e) {
                final String msg = e.getMessage();
                mMain.post(() -> Toast.makeText(getContext(),
                        "在线读取失败：" + msg, Toast.LENGTH_LONG).show());
                Log.w(TAG, "openRemoteManga failed: " + msg);
            }
        });
    }

    /**
     * Highest chapter (in reading order) that has any reading record, plus the
     * page that record stopped at. Chapters arrive sorted by name, so the last
     * match is the furthest one — independent of which was opened last.
     */
    @Nullable
    private int[] furthestRecordedChapter(RemoteManga manga,
                                          List<RemoteManga.ChapterInfo> chapters) {
        MangaReadingState state = MangaReadingState.get(getContext());
        int best = -1;
        int page = 0;
        for (int i = 0; i < chapters.size(); i++) {
            MangaReadingState.Chapter mark = state.chapter(manga.chapterKey(chapters.get(i)));
            if (mark != null) {
                best = i;
                page = mark.resumePage();
            }
        }
        return best < 0 ? null : new int[]{best, page};
    }

    private int indexOfChapter(List<RemoteManga.ChapterInfo> chapters, String name) {
        if (name == null) {
            return -1;
        }
        for (int i = 0; i < chapters.size(); i++) {
            String n = chapters.get(i).name;
            if (n == null) {
                continue;
            }
            String base = n.replace('\\', '/');
            base = base.substring(base.lastIndexOf('/') + 1);
            if (base.equals(name)) {
                return i;
            }
        }
        return -1;
    }

    /** Finds a chapter by its canonical key (smb://host/share/rel), falling back
     *  to the folder name so a host/share change still matches. */
    private int indexOfChapterKey(List<RemoteManga.ChapterInfo> chapters, String key) {
        if (key == null || key.isEmpty()) {
            return -1;
        }
        String want = MangaSync.repairSmbKey(key, mSettings);
        if (want == null || want.isEmpty()) {
            want = key;
        }
        String wantName = want.substring(want.lastIndexOf('/') + 1);
        for (int i = 0; i < chapters.size(); i++) {
            RemoteManga.ChapterInfo chapter = chapters.get(i);
            String id = chapter.id == null ? "" : chapter.id.replace('\\', '/');
            String name = chapter.name == null ? "" : chapter.name.replace('\\', '/');
            if ((!id.isEmpty() && (id.equals(want) || want.endsWith("/" + id)))
                    || name.equals(wantName) || name.endsWith("/" + wantName)) {
                return i;
            }
        }
        return -1;
    }

    /** Finds (chapterIndex, pageIndex) of a tapped file by name. Runs on the IO
     *  thread. Returns null when not found (caller keeps saved position). */
    private int[] locateRemotePage(RemoteManga manga,
                                   List<RemoteManga.ChapterInfo> chapters,
                                   String startPageName,
                                   @Nullable String chapterHint) {
        // The tap came from a chapter folder: list that chapter only, instead
        // of walking the whole book one listing at a time.
        if (chapterHint != null && !chapterHint.isEmpty()) {
            for (int c = 0; c < chapters.size(); c++) {
                String name = chapters.get(c).name;
                if (name == null) {
                    continue;
                }
                String base = name.replace('\\', '/');
                base = base.substring(base.lastIndexOf('/') + 1);
                if (base.equals(chapterHint)) {
                    int[] hit = findPageInChapter(manga, chapters.get(c), c, startPageName);
                    if (hit != null) {
                        return hit;
                    }
                }
            }
        }
        for (int c = 0; c < chapters.size(); c++) {
            int[] hit = findPageInChapter(manga, chapters.get(c), c, startPageName);
            if (hit != null) {
                return hit;
            }
        }
        return null;
    }

    @Nullable
    private int[] findPageInChapter(RemoteManga manga, RemoteManga.ChapterInfo chapter,
                                    int index, String startPageName) {
        try {
            List<RemoteManga.PageInfo> pages = manga.listPages(chapter);
            for (int p = 0; p < pages.size(); p++) {
                String hint = pages.get(p).nameHint;
                if (hint != null && (hint.equals(startPageName)
                        || hint.endsWith("/" + startPageName)
                        || startPageName.equals(new File(hint).getName()))) {
                    return new int[]{index, p};
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "locateRemotePage chapter " + index + ": " + e.getMessage());
        }
        return null;
    }

    /** Adds a remote manga to the bookshelf as a tagged string (no download). */
    private void addRemoteToShelf(String shelfKey) {
        if (shelfKey == null || shelfKey.isEmpty()) {
            return;
        }
        mSettings.addToBookshelf(shelfKey);
        Toast.makeText(getContext(), "已加入书架", Toast.LENGTH_SHORT).show();
        // Rebuild the shelf immediately: the adapter used to keep the old list
        // until the app was restarted.
        refreshShelf();
    }

    /** Re-opens a remote bookshelf entry by reconnecting to SMB/115. */
    private void openRemoteFromShelf(String shelfKey) {
        openRemoteFromShelf(shelfKey, false);
    }

    /** @param fromStart true = 从头开始, false = resume the saved position. */
    private void openRemoteFromShelf(String shelfKey, boolean fromStart) {
        if (shelfKey.startsWith(SHELF_SMB)) {
            final String key = shelfKey.substring(SHELF_SMB.length());
            // key = smb://host/share/path
            String rest = key.substring("smb://".length());
            int slash = rest.indexOf('/');
            final String host = slash > 0 ? rest.substring(0, slash) : rest;
            final String shareAndPath = slash > 0 ? rest.substring(slash + 1) : "";
            int s2 = shareAndPath.indexOf('/');
            final String share = s2 > 0 ? shareAndPath.substring(0, s2) : shareAndPath;
            final String path = s2 > 0 ? shareAndPath.substring(s2 + 1) : "";
            final MangaSmb.Auth auth = new MangaSmb.Auth(host, share,
                    mSettings.text(MangaSettings.SMB_DOMAIN),
                    mSettings.text(MangaSettings.SMB_USER),
                    mSettings.text(MangaSettings.SMB_PASS));
            openRemoteManga(smbManga(auth, path), null, fromStart);
        } else if (shelfKey.startsWith(SHELF_115)) {
            String rest = shelfKey.substring(SHELF_115.length());
            int sep = rest.indexOf('|');
            final String cid = sep > 0 ? rest.substring(0, sep) : rest;
            final String title = sep > 0 ? rest.substring(sep + 1) : "115 网盘";
            String cookie = mSettings.text(MangaSettings.P115_COOKIE);
            if (cookie == null || cookie.isEmpty()) {
                Toast.makeText(getContext(), "请先登录 115", Toast.LENGTH_SHORT).show();
                switchPage(MangaPage.WEBDAV);
                return;
            }
            openRemoteManga(p115Manga(cookie, cid, title), null, fromStart);
        } else if (shelfKey.startsWith(SHELF_SRC)) {
            openSourceFromShelf(shelfKey);
        }
    }

    /**
     * Opens an extension entry that was added to the bookshelf. The key holds
     * the source id and the manga URL, so the whole record survives restarts
     * without keeping the Source object itself.
     */
    private void openSourceFromShelf(final String shelfKey) {
        String rest = shelfKey.substring(SHELF_SRC.length());
        int first = rest.indexOf('|');
        int last = rest.lastIndexOf('|');
        if (first < 0 || last <= first) {
            Toast.makeText(getContext(), "书架条目已损坏", Toast.LENGTH_LONG).show();
            return;
        }
        final long sourceId;
        try {
            sourceId = Long.parseLong(rest.substring(0, first));
        } catch (NumberFormatException e) {
            Toast.makeText(getContext(), "书架条目的图源 id 无效", Toast.LENGTH_LONG).show();
            return;
        }
        final String mangaUrl = rest.substring(first + 1, last);
        final String title = rest.substring(last + 1);
        MangaSourceManager.LoadedSource found = null;
        for (MangaSourceManager.LoadedSource candidate : MangaSourceManager.INSTANCE.getSources()) {
            if (candidate.getSource().getId() == sourceId) {
                found = candidate;
                break;
            }
        }
        if (found == null) {
            if (!MangaSourceManager.INSTANCE.isInitialized()) {
                requestSourceScan();
                Toast.makeText(getContext(), "图源还在加载，请稍后再点一次", Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(getContext(), "该条目所属的图源没有加载（扩展被卸载？）",
                        Toast.LENGTH_LONG).show();
            }
            return;
        }
        mSourceEntry = found;
        SManga stub = new eu.kanade.tachiyomi.source.model.SMangaImpl();
        stub.setUrl(mangaUrl);
        stub.setTitle(title == null || title.isEmpty() ? mangaUrl : title);
        mSourceManga = stub;
        mSourceChapters.clear();
        mSourceMangaStatus = "加载详情…";
        Toast.makeText(getContext(), "正在打开 " + stub.getTitle(), Toast.LENGTH_SHORT).show();
        MangaSourceRepository.INSTANCE.details(found.getSource(), stub, (update, error) -> {
            if (update == null) {
                mSourceMangaStatus = "详情加载失败：" + error;
                mMain.post(() -> {
                    switchPage(MangaPage.SOURCE_MANGA);
                    refreshPage(MangaPage.SOURCE_MANGA);
                });
                return;
            }
            mSourceManga = update.getManga();
            mSourceChapters.clear();
            mSourceChapters.addAll(update.getChapters());
            mSourceMangaStatus = mSourceChapters.size() + " 个章节";
            mMain.post(() -> {
                List<SChapter> list = sortedChapters();
                float[] saved = MangaReaderWidget.readChapterProgress(progressPrefs(), srcProgressKey());
                if (list.isEmpty()) {
                    switchPage(MangaPage.SOURCE_MANGA);
                    return;
                }
                int index = saved == null ? 0
                        : Math.max(0, Math.min((int) saved[0], list.size() - 1));
                int page = saved == null ? 0 : (int) saved[1];
                float frac = saved == null ? 0f : saved[2];
                openSourceSession(list, index, page, frac);
            });
        });
    }

    /** Parses a remote shelf key into a display title. */
    private String remoteShelfTitle(String shelfKey) {
        if (shelfKey.startsWith(SHELF_SMB)) {
            String key = shelfKey.substring(SHELF_SMB.length());
            int i = key.lastIndexOf('/');
            return i > 0 ? key.substring(i + 1) : key;
        }
        if (shelfKey.startsWith(SHELF_115)) {
            String rest = shelfKey.substring(SHELF_115.length());
            int sep = rest.indexOf('|');
            return sep > 0 ? rest.substring(sep + 1) : "115 网盘";
        }
        if (shelfKey.startsWith(SHELF_SRC)) {
            String rest = shelfKey.substring(SHELF_SRC.length());
            int sep = rest.lastIndexOf('|');
            return sep >= 0 ? rest.substring(sep + 1) : "扩展漫画";
        }
        return "在线漫画";
    }

    // ------------------------------------------- folder / bookshelf views

    // -------------------------------------------------------- book card

    /** Opens the 书本详情 card of a LOCAL book (a shelf tile was tapped). */
    private void openBookPage(@Nullable File folder) {
        openBookPage(folder, false);
    }

    /** @param fromHistory opened from a 历史记录 row, so Back returns there. */
    private void openBookPage(@Nullable File folder, boolean fromHistory) {
        if (folder == null) {
            return;
        }
        mBookDir = folder;
        mBookRemoteKey = null;
        mBookTitle = folder.getName();
        mBookFromHistory = fromHistory;
        // Opening a book is the natural moment to pick up a page the PC just
        // left off on; 20s throttle keeps it cheap.
        mForcePullNext = true;
        switchPage(MangaPage.BOOK);
        maybeAutoPull();
    }

    /** Opens the 书本详情 card of an SMB / 115 / 图源 book. */
    private void openRemoteBookPage(@Nullable String shelfKey) {
        openRemoteBookPage(shelfKey, false);
    }

    private void openRemoteBookPage(@Nullable String shelfKey, boolean fromHistory) {
        if (shelfKey == null) {
            return;
        }
        mBookDir = null;
        mBookRemoteKey = shelfKey;
        mBookTitle = remoteShelfTitle(shelfKey);
        mBookFromHistory = fromHistory;
        mForcePullNext = true;
        switchPage(MangaPage.BOOK);
        maybeAutoPull();
    }

    /**
     * A book card, not a folder listing: cover, title, progress and the two
     * entry points that matter (阅读 / 打开本地文件夹). Back from here returns to
     * the shelf, which is why tapping a book no longer drops the user into the
     * filesystem (and made Back walk up the folder tree).
     */
    private void fillBookPage(LinearLayout content) {
        final boolean local = mBookDir != null;
        mBookJumpRow = null;
        if (!local && mBookRemoteKey == null) {
            addInfo(content, "书本", "没有选中漫画，请从书架重新进入。");
            return;
        }
        final String progressPrefix = local
                ? mBookDir.getAbsolutePath() : remoteProgressKey(mBookRemoteKey);
        final MangaReadingState state = MangaReadingState.get(getContext());
        final MangaReadingState.Progress progress = progressPrefix == null
                ? new MangaReadingState.Progress()
                : state.progressOfFolder(progressPrefix);

        LinearLayout top = addRow(content);
        addButton(top, mBookFromHistory ? "← 返回历史记录" : "← 返回书架",
                v -> switchPage(mBookFromHistory ? MangaPage.HISTORY : MangaPage.LIBRARY));
        if (local && mSettings.isInBookshelf(mBookDir.getAbsolutePath())) {
            addButton(top, "★ 移出书架", v -> {
                mSettings.removeFromBookshelf(mBookDir.getAbsolutePath());
                Toast.makeText(getContext(), "已移出书架", Toast.LENGTH_SHORT).show();
                refreshShelf();
                switchPage(MangaPage.LIBRARY);
            });
        } else if (!local && mSettings.isInBookshelf(mBookRemoteKey)) {
            addButton(top, "★ 移出书架", v -> {
                mSettings.removeFromBookshelf(mBookRemoteKey);
                Toast.makeText(getContext(), "已移出书架", Toast.LENGTH_SHORT).show();
                refreshShelf();
                switchPage(MangaPage.LIBRARY);
            });
        }

        // Cover on the left, title + progress on the right: the shape of a
        // real book card and readable from a VR panel.
        LinearLayout head = addRow(content);
        final ImageView cover = new ImageView(getContext());
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cover.setBackgroundColor(0xFF26262E);
        LinearLayout.LayoutParams coverLp =
                new LinearLayout.LayoutParams(dp(150), dp(200));
        coverLp.rightMargin = dp(16);
        head.addView(cover, coverLp);

        LinearLayout info = new LinearLayout(getContext());
        info.setOrientation(LinearLayout.VERTICAL);
        head.addView(info, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView title = new TextView(getContext());
        title.setText(mBookTitle);
        title.setTextSize(24f);
        title.setTextColor(0xFFFFFFFF);
        title.setMaxLines(3);
        info.addView(title);

        TextView meta = new TextView(getContext());
        meta.setText(bookMetaText(local, progress));
        meta.setTextSize(15f);
        meta.setTextColor(0xFF9FB3B0);
        meta.setPadding(0, dp(6), 0, dp(8));
        info.addView(meta);

        ProgressBar bar = new ProgressBar(getContext(), null,
                android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgress(Math.max(0, progress.percent));
        if (bar.getProgressDrawable() != null) {
            bar.getProgressDrawable().setColorFilter(
                    progress.percent >= 100 ? 0xFF4CD98A : 0xFF4C9AFF,
                    android.graphics.PorterDuff.Mode.SRC_IN);
        }
        info.addView(bar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(8)));

        loadBookCover(cover, local);

        LinearLayout actions = addRow(content);
        if (local) {
            addButton(actions, progress.percent >= 0
                    ? "▶ 继续阅读" : "▶ 开始阅读", v -> continueReading(mBookDir));
            addButton(actions, "▶ 从头开始", v -> openLocalSession(mBookDir, null, false));
            addButton(actions, "📂 打开本地文件夹", v -> openLocalFolder(mBookDir));
        } else {
            addButton(actions, progress.percent >= 0
                    ? "▶ 继续阅读" : "▶ 开始阅读", v -> openRemoteFromShelf(mBookRemoteKey, false));
            addButton(actions, "▶ 从头开始", v -> openRemoteFromShelf(mBookRemoteKey, true));
            addButton(actions, "📂 打开文件夹", v -> openRemoteFolder(mBookRemoteKey));
        }

        addInfo(content, "章节", progress.chapters > 0
                ? "已读 " + progress.doneChapters + "/" + progress.chapters + " 个章节"
                : "还没有阅读记录。点击章节即可从该章开始。");
        if (local) {
            listBookChapters(content, mBookDir);
        } else {
            listRemoteBookChapters(content, mBookRemoteKey, state);
        }
        updatePageJumpFab();
    }

    /** Jumps the file browser to the folder of an SMB/115 shelf entry. */
    private void openRemoteFolder(String shelfKey) {
        if (shelfKey.startsWith(SHELF_SMB)) {
            String key = MangaSync.repairSmbKey(shelfKey.substring(SHELF_SMB.length()), mSettings);
            String prefix = "smb://" + mSettings.text(MangaSettings.SMB_HOST) + "/"
                    + mSettings.text(MangaSettings.SMB_SHARE) + "/";
            if (!key.startsWith(prefix)) {
                Toast.makeText(getContext(), "SMB 主机或共享已改变，请重新连接。",
                        Toast.LENGTH_SHORT).show();
                return;
            }
            mSmbPath = key.substring(prefix.length());
            mSmbAutoConnected = true;
            switchPage(MangaPage.SMB);
            connectSmb();
        } else if (shelfKey.startsWith(SHELF_115)) {
            String rest = shelfKey.substring(SHELF_115.length());
            int sep = rest.indexOf('|');
            mNetdiskMode = "115";
            mNetdiskAtRoot = false;
            mP115Cid = sep > 0 ? rest.substring(0, sep) : rest;
            mP115Title = sep > 0 ? rest.substring(sep + 1) : "115 网盘";
            mP115ParentStack.clear();
            switchPage(MangaPage.WEBDAV);
            listP115Dir(mP115Cid);
        } else {
            Toast.makeText(getContext(), "该来源没有本地文件夹", Toast.LENGTH_SHORT).show();
        }
    }

    /** Lists a remote book's sub-folders as chapters, off the UI thread. */
    private void listRemoteBookChapters(LinearLayout content, String shelfKey,
                                        final MangaReadingState state) {
        if (shelfKey.startsWith(SHELF_115)) {
            list115BookChapters(content, shelfKey, state);
            return;
        }
        if (!shelfKey.startsWith(SHELF_SMB)) {
            addInfo(content, "章节", "扩展来源请在漫画详情页查看章节。");
            return;
        }
        String key = MangaSync.repairSmbKey(shelfKey.substring(SHELF_SMB.length()), mSettings);
        String prefix = "smb://" + mSettings.text(MangaSettings.SMB_HOST) + "/"
                + mSettings.text(MangaSettings.SMB_SHARE) + "/";
        if (!key.startsWith(prefix)) {
            return;
        }
        final String rel = key.substring(prefix.length());
        final MangaSmb.Auth auth = smbAuth();
        mIoExecutor.execute(() -> {
            List<String> names = new ArrayList<>();
            try {
                for (MangaSmb.Entry e : MangaSmb.list(auth, rel)) {
                    if (e.directory && !e.name.startsWith(".")) {
                        names.add(e.name);
                    }
                }
                names.sort((a, b) -> MangaCoverAdapter.naturalCompare(a, b));
            } catch (Exception e) {
                Log.w(TAG, "listRemoteBookChapters failed: " + e.getMessage());
            }
            final List<String> chapters = names;
            mMain.post(() -> {
                if (mCurrentPage != MangaPage.BOOK) {
                    return;
                }
                int i = 0;
                View latestRow = null;
                for (String name : chapters) {
                    i++;
                    final int idx = i;
                    String chapterKey = key + "/" + name;
                    MangaReadingState.Chapter mark = state.chapter(chapterKey);
                    String markPrefix = mark == null ? "" : mark.isDone() ? "✓ " : "▸ ";
                    String tail = mark == null ? "" : "  ·  "
                            + Math.min(mark.page + 1, Math.max(1, mark.total))
                            + (mark.total > 0 ? "/" + mark.total : "") + " 页";
                    String label = markPrefix + idx + ". " + name + tail;
                    final String relChapter = rel + "/" + name;
                    Button row = addBookChapterButton(content, label, () -> {
                        // Open the BOOK, positioned at this chapter: opening
                        // the chapter folder alone gave a one-chapter playlist,
                        // so prev/next chapter did nothing.
                        mOpenChapterHint = name;
                        openRemoteManga(smbManga(smbAuth(), rel), null, false);
                    }, () -> confirmChapterDelete(idx + ". " + name,
                            "会从 SMB 共享删除整个章节文件夹：\n" + relChapter
                                    + "\n里面的图片 / 视频一并删除，无法恢复。",
                            () -> deleteSmbChapter(relChapter, chapterKey)));
                    if (mark != null) {
                        latestRow = row;
                    }
                }
                mBookJumpRow = latestRow;
                updatePageJumpFab();
                if (chapters.isEmpty()) {
                    addInfo(content, "章节", "该漫画没有子文件夹章节，可直接继续阅读。");
                }
            });
        });
    }

    /** 115 book card: sub-folders are the chapters, listed like the SMB ones. */
    private void list115BookChapters(LinearLayout content, String shelfKey,
                                     final MangaReadingState state) {
        String rest = shelfKey.substring(SHELF_115.length());
        int sep = rest.indexOf('|');
        final String cid = sep > 0 ? rest.substring(0, sep) : rest;
        final String title = sep > 0 ? rest.substring(sep + 1) : "115 网盘";
        final String cookie = mSettings.text(MangaSettings.P115_COOKIE);
        if (cid.isEmpty() || cookie == null || cookie.isEmpty()) {
            addInfo(content, "章节", "请先在设置里登录 115。");
            return;
        }
        mIoExecutor.execute(() -> {
            List<String[]> chapters = new ArrayList<>();   // {cid, name}
            try {
                for (Manga115Api.DirEntry e : Manga115Api.listDir(cookie, cid)) {
                    if (e.isDir && e.cid != null && !e.cid.isEmpty()) {
                        chapters.add(new String[]{e.cid, e.name});
                    }
                }
                chapters.sort((a, b) -> MangaCoverAdapter.naturalCompare(a[1], b[1]));
            } catch (Exception e) {
                Log.w(TAG, "list115BookChapters failed: " + e.getMessage());
            }
            final List<String[]> rows = chapters;
            mMain.post(() -> {
                if (mCurrentPage != MangaPage.BOOK || mBookRemoteKey == null
                        || !mBookRemoteKey.equals(shelfKey)) {
                    return;
                }
                int i = 0;
                View latestRow = null;
                for (String[] row : rows) {
                    i++;
                    final int idx = i;
                    String chapterKey = "115:" + row[0];
                    MangaReadingState.Chapter mark = state.chapter(chapterKey);
                    String markPrefix = mark == null ? "" : mark.isDone() ? "✓ " : "▸ ";
                    String tail = mark == null ? "" : "  ·  "
                            + Math.min(mark.page + 1, Math.max(1, mark.total))
                            + (mark.total > 0 ? "/" + mark.total : "") + " 页";
                    Button button = addBookChapterButton(content,
                            markPrefix + idx + ". " + row[1] + tail, () -> {
                                mOpenChapterHint = row[1];
                                openRemoteManga(p115Manga(cookie, cid, title), null, false);
                            }, () -> confirmChapterDelete(idx + ". " + row[1],
                                    "会从 115 网盘删除整个章节文件夹：\n" + row[1]
                                            + "\n里面的图片 / 视频一并删除，无法恢复。",
                                    () -> delete115Chapter(cid, row[0], chapterKey)));
                    if (mark != null) {
                        latestRow = button;
                    }
                }
                mBookJumpRow = latestRow;
                updatePageJumpFab();
                if (rows.isEmpty()) {
                    addInfo(content, "章节", "该漫画没有子文件夹章节，可直接继续阅读。");
                }
            });
        });
    }

    private Button addBookChapterButton(LinearLayout content, String label, Runnable click) {
        return addBookChapterButton(content, label, click, null);
    }

    /** A chapter row: the label button plus an optional 🗑 button that removes
     *  ONLY this chapter (never its siblings). */
    private Button addBookChapterButton(LinearLayout content, String label,
                                        Runnable click, @Nullable Runnable delete) {
        LinearLayout line = new LinearLayout(getContext());
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);

        Button row = new Button(getContext());
        row.setText(label);
        row.setAllCaps(false);
        row.setTextSize(17f);
        row.setTextColor(0xFFFFFFFF);
        row.setBackgroundColor(0xFF232C38);
        row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        row.setMinHeight(dp(50));
        row.setOnClickListener(v -> click.run());
        line.addView(row, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        if (delete != null) {
            Button del = new Button(getContext());
            del.setText("🗑");
            del.setContentDescription("删除本章");
            del.setAllCaps(false);
            del.setTextSize(16f);
            del.setTextColor(0xFFFF8A80);
            del.setBackgroundColor(0xFF2E2226);
            del.setOnClickListener(v -> delete.run());
            LinearLayout.LayoutParams dlp =
                    new LinearLayout.LayoutParams(dp(54), dp(50));
            dlp.setMargins(dp(6), 0, 0, 0);
            line.addView(del, dlp);
        }

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(3), 0, dp(3));
        content.addView(line, lp);
        return row;
    }

    /** Confirmation sheet for removing ONE chapter (never the whole book). */
    private void confirmChapterDelete(String label, String detail, Runnable ok) {
        if (mPageContainer == null) {
            return;
        }
        MangaQuickSheet sheet = MangaQuickSheet.open(mPageContainer, "删除章节", s -> {
            s.section("将删除");
            s.caption(label);
            s.divider();
            s.hint(detail);
            s.hint("只删除这一章，同书的其他章节不受影响。");
        }, new MangaQuickSheet.DismissListener() {
            @Override
            public void onConfirm() {
                ok.run();
            }
        });
        sheet.withFooter(false);
    }

    private void deleteLocalChapter(final File dir, final String chapterKey) {
        mIoExecutor.execute(() -> {
            final boolean ok = deleteRecursiveLocal(dir);
            if (ok) {
                MangaReadingState.get(getContext()).forgetPrefix(chapterKey);
            }
            mMain.post(() -> {
                Toast.makeText(getContext(), ok ? "已删除本章" : "删除失败",
                        Toast.LENGTH_SHORT).show();
                if (mCurrentPage == MangaPage.BOOK) {
                    refreshPage(MangaPage.BOOK);
                }
            });
        });
    }

    private void deleteSmbChapter(final String rel, final String chapterKey) {
        final MangaSmb.Auth auth = smbAuth();
        mIoExecutor.execute(() -> {
            boolean ok = true;
            String error = null;
            try {
                MangaSmb.delete(auth, java.util.Collections.singletonList(rel));
            } catch (Exception e) {
                ok = false;
                error = e.getMessage();
                Log.w(TAG, "deleteSmbChapter failed " + rel + ": " + e.getMessage());
            }
            if (ok) {
                MangaReadingState.get(getContext()).forgetPrefix(chapterKey);
            }
            final boolean done = ok;
            final String err = error;
            mMain.post(() -> {
                Toast.makeText(getContext(), done ? "已删除本章 · " + rel
                                : "删除失败：" + (err == null ? "未知错误" : err),
                        Toast.LENGTH_LONG).show();
                if (mCurrentPage == MangaPage.BOOK) {
                    refreshPage(MangaPage.BOOK);
                }
            });
        });
    }

    private void delete115Chapter(final String bookCid, final String chapterCid,
                                  final String chapterKey) {
        final String cookie = mSettings.text(MangaSettings.P115_COOKIE);
        mIoExecutor.execute(() -> {
            boolean ok = true;
            String error = null;
            try {
                Manga115Api.deleteFiles(cookie, bookCid,
                        java.util.Collections.singletonList(chapterCid));
            } catch (Exception e) {
                ok = false;
                error = e.getMessage();
                Log.w(TAG, "delete115Chapter failed " + chapterCid + ": " + e.getMessage());
            }
            if (ok) {
                MangaReadingState.get(getContext()).forgetPrefix(chapterKey);
            }
            final boolean done = ok;
            final String err = error;
            mMain.post(() -> {
                Toast.makeText(getContext(), done ? "已删除本章"
                                : "删除失败：" + (err == null ? "未知错误" : err),
                        Toast.LENGTH_LONG).show();
                if (mCurrentPage == MangaPage.BOOK) {
                    refreshPage(MangaPage.BOOK);
                }
            });
        });
    }

    private String bookMetaText(boolean local, MangaReadingState.Progress progress) {
        StringBuilder sb = new StringBuilder();
        sb.append(local ? "本地文件" : shelfBadge(mBookRemoteKey));
        if (local) {
            int chapters = chapterPlaylist(mBookDir).size();
            sb.append(" · ").append(chapters > 1 ? chapters + " 章" : "单章");
        } else if (progress.chapters > 0) {
            // NeeView imported marks give per-chapter progress even before any
            // chapter was opened in VR — surface it on the book card.
            sb.append(" · ").append(progress.chapters).append(" 章")
                    .append(" · 读完 ").append(progress.doneChapters);
        }
        if (progress.percent >= 0) {
            sb.append(" · 已读 ").append(progress.percent).append('%');
            if (progress.pages > 0) {
                sb.append("（").append(progress.readPages).append('/')
                        .append(progress.pages).append(" 页）");
            }
        } else {
            sb.append(" · 未开始");
        }
        return sb.toString();
    }

    private void loadBookCover(ImageView view, boolean local) {
        final File cover;
        if (local) {
            cover = findCoverRecursive(mBookDir, mSettings.imageExtensions(), 4);
        } else {
            cover = cachedRemoteCover(mBookRemoteKey);
            if (cover == null) {
                // No cache yet: fetch it in the background for the next visit.
                startRemoteCoverLoads(java.util.Collections.singletonList(
                        new MangaCoverAdapter.MangaItem(new File("/remote"),
                                mBookTitle, null, false, mBookRemoteKey)));
            }
        }
        if (cover == null) {
            return;
        }
        final String path = cover.getAbsolutePath();
        view.setTag(path);
        mIoExecutor.execute(() -> {
            final Bitmap bitmap = MangaCoverAdapter.decodeScaled(cover, 480, 640);
            mMain.post(() -> {
                if (bitmap == null) {
                    return;
                }
                if (path.equals(view.getTag())) {
                    view.setImageBitmap(bitmap);
                } else {
                    bitmap.recycle();
                }
            });
        });
    }

    /** Chapter rows: tapping one starts reading at that chapter. */
    private void listBookChapters(LinearLayout content, File folder) {
        // Same playlist the reader gets, so the numbering and the order here
        // match what page turns actually do (root pages, then sub-chapters).
        List<File> chapters = chapterPlaylist(folder);
        MangaReadingState state = MangaReadingState.get(getContext());
        // Only real sub-folders are chapters; the book folder itself is never
        // deleted from a chapter row (that would delete the whole book).
        final boolean hasChapters = chapters.size() > 1;
        int index = 0;
        View latestRow = null;
        for (File chapter : chapters) {
            index++;
            final int idx = index;
            MangaReadingState.Chapter mark = state.chapter(chapter.getAbsolutePath());
            String prefix = mark == null ? ""
                    : mark.isDone() ? "✓ " : "▸ ";
            String tail = mark == null ? ""
                    : "  ·  " + Math.min(mark.page + 1, Math.max(1, mark.total))
                    + (mark.total > 0 ? "/" + mark.total : "") + " 页";
            final File chapterDir = chapter;
            final boolean isBookFolder = chapterDir.equals(folder);
            final Runnable deleteAction;
            if (hasChapters && !isBookFolder) {
                deleteAction = () -> confirmChapterDelete(idx + ". " + chapterDir.getName(),
                        "会删除本地文件夹：\n" + chapterDir.getAbsolutePath()
                                + "\n里面的图片 / 视频一并删除，无法恢复。",
                        () -> deleteLocalChapter(chapterDir,
                                chapterDir.getAbsolutePath()));
            } else {
                deleteAction = null;
            }
            Button row = addBookChapterButton(content,
                    prefix + idx + ". " + chapter.getName() + tail,
                    () -> {
                        if (hasChapters) {
                            // Stay inside the book: its playlist is what page
                            // turns walk through, so opening a chapter must not
                            // throw the neighbouring chapters away.
                            openChapterRow(folder, chapterDir);
                        } else {
                            openLocalSession(chapterDir, null, true);
                        }
                    },
                    deleteAction);
            // Chapters are listed in reading order: the last one with a mark
            // is the furthest chapter read, regardless of open order.
            if (mark != null) {
                latestRow = row;
            }
        }
        mBookJumpRow = latestRow;
    }

    /** Opens a book at one of its chapters while keeping the whole playlist,
     *  so page turns still cross into the neighbouring chapters. */
    private void openChapterRow(File book, File chapter) {
        if (book == null || chapter == null) {
            return;
        }
        Context context = getContext();
        if (!(context instanceof VRBrowserActivity)) {
            return;
        }
        List<File> chapters = chapterPlaylist(book);
        int index = Math.max(0, chapters.indexOf(chapter));
        int page = progressPrefs().getInt("page:" + chapter.getAbsolutePath(), 0);
        MangaChapterSession session = MangaChapterSession.local(
                book, chapters, index, page, 0f, null);
        noteHistory(HIST_LOCAL, "local:" + book.getAbsolutePath(), book.getName(),
                book.getAbsolutePath(), chapters.get(index).getAbsolutePath());
        ((VRBrowserActivity) context).openMangaReaderSession(session);
        Log.i(TAG, "openChapterRow book=" + book.getAbsolutePath()
                + " chapter=" + chapter.getName() + " index=" + index
                + " page=" + page + " chapters=" + chapters.size());
    }

    /** Jumps to the file manager at [dir] (used by 打开本地文件夹). */
    private void openLocalFolder(File dir) {
        if (dir == null || !dir.isDirectory()) {
            Toast.makeText(getContext(), "文件夹已不存在", Toast.LENGTH_SHORT).show();
            return;
        }
        mLocalDir = dir;
        mSettings.setLastDir(dir.getAbsolutePath());
        switchPage(MangaPage.LOCAL);
    }

    /** A bookshelf entry is one manga; its sub-folders are chapters. Entries
     *  already on the bookshelf open their detail card first. */
    private void openFolder(File folder) {
        if (folder == null) {
            return;
        }
        openFolderView(folder, mSettings.isInBookshelf(folder.getAbsolutePath()));
    }

    private void openReaderAt(File folder, File file) {
        openLocalSession(folder, file == null ? null : file.getAbsolutePath(), false);
    }

    private void continueReading(File folder) {
        openLocalSession(folder, null, true);
    }

    private SharedPreferences progressPrefs() {
        return getContext().getSharedPreferences(
                MangaSettings.PROGRESS_PREFS, Context.MODE_PRIVATE);
    }

    private int folderColumns() {
        return Math.max(2, Math.min(8,
                Math.round(5.0f / Math.max(0.4f, mFolderThumbScale))));
    }

    private void adjustFolderThumb(float delta) {
        mFolderThumbScale = Math.max(0.5f, Math.min(2.0f,
                Math.round((mFolderThumbScale + delta) * 10f) / 10f));
        mSettings.put(MangaSettings.FOLDER_THUMB_SCALE, mFolderThumbScale);
        refreshPage(MangaPage.FOLDER);
    }

    /** Generic per-source "default position" controls. The same helper can be
     *  used by SMB / WebDAV once those sources get a real browser. */
    /** Compact default-location control: just one "★ 默认位置" button that
     *  jumps to the saved default (or sets the current folder as default when
     *  none is saved). Set/clear live in the settings section. */
    private void addDefaultDirControls(LinearLayout content, String source, File current) {
        String def = mSettings.defaultDir(source);
        LinearLayout row = addRow(content);
        addButton(row, def.isEmpty() ? "★ 设为默认位置" : "★ 默认位置：" + fileNameOf(def), v -> {
            String target = mSettings.defaultDir(source);
            if (target.isEmpty()) {
                if (current == null) return;
                mSettings.setDefaultDir(source, current.getAbsolutePath());
                Toast.makeText(getContext(), "已设为默认位置", Toast.LENGTH_SHORT).show();
                refreshPage(mCurrentPage);
                return;
            }
            File dir = new File(target);
            if (!dir.isDirectory()) {
                Toast.makeText(getContext(), "默认位置已不存在", Toast.LENGTH_SHORT).show();
                return;
            }
            gotoDefaultDir(source, dir);
        });
    }

    private static String fileNameOf(String path) {
        if (path == null) return "";
        int i = path.lastIndexOf(File.separator);
        return i > 0 ? path.substring(i + 1) : path;
    }

    /** Applies a default directory for a given source, using the right nav state. */
    private void gotoDefaultDir(String source, File dir) {
        if ("LOCAL".equals(source)) {
            mLocalDir = dir;
            mSettings.setLastDir(dir.getAbsolutePath());
            openFolderView(dir, false);
        } else if ("SMB".equals(source)) {
            mSmbPath = "";
            connectSmb();
        } else {
            refreshPage(mCurrentPage);
        }
    }

    private void fillFolderPage(LinearLayout content) {
        final File folder = mFolderDir;
        if (folder == null || !folder.isDirectory()) {
            addInfo(content, "文件夹", "目录不可用，请从书架或本地文件夹重新进入。");
            return;
        }
        final String path = folder.getAbsolutePath();
        addInfo(content, "📁 " + folder.getName(), path);

        LinearLayout actions = addRow(content);
        File parent = folder.getParentFile();
        if (parent != null) {
            addButton(actions, "返回上级", v -> openFolderView(parent, false));
        }
        addButton(actions, "▶ 继续阅读", v -> continueReading(folder));
        addButton(actions, "打开首页", v -> openReaderAt(folder, null));
        if (mSettings.isInBookshelf(path)) {
            addButton(actions, "从书架移除", v -> {
                mSettings.removeFromBookshelf(path);
                mFolderDetail = false;
                refreshFolderPage(false);
                refreshShelf();
            });
        } else {
            addButton(actions, "＋ 加入书架", v -> {
                mSettings.addToBookshelf(path);
                refreshFolderPage(false);
                refreshShelf();
            });
        }
        addButton(actions, "设为默认位置", v -> {
            mSettings.setDefaultDir("LOCAL", path);
            Toast.makeText(getContext(), "已设为默认位置", Toast.LENGTH_SHORT).show();
        });

        if (mFolderDetail) {
            int saved = progressPrefs().getInt("page:" + path, 0);
            addInfo(content, "漫画详情",
                    "已加入书架。一个文件夹即一部漫画，里面的子文件夹作为章节。"
                            + "上次阅读到第 " + (saved + 1) + " 页。");
            LinearLayout detail = addRow(content);
            addButton(detail, "▶ 继续阅读（第 " + (saved + 1) + " 页）",
                    v -> continueReading(folder));
            addButton(detail, "浏览文件 / 章节", v -> {
                mFolderDetail = false;
                refreshFolderPage(true);
            });
            listChapters(content, folder);
            return;
        }

        listChapters(content, folder);
        listFolderFiles(content, folder);

        LinearLayout zoom = addRow(content);
        addButton(zoom, "缩略图 −", v -> adjustFolderThumb(-0.2f));
        addButton(zoom, "缩略图 ＋", v -> adjustFolderThumb(0.2f));
        addInfo(content, "缩略图大小",
                "当前 " + mFolderThumbScale + "×，每行 " + folderColumns()
                        + " 个；大小设置会保存，下次进入自动同步。");
    }

    private void listChapters(LinearLayout content, File folder) {
        File[] children = folder.listFiles();
        List<File> dirs = new ArrayList<>();
        if (children != null) {
            for (File child : children) {
                if (child.isDirectory()) {
                    dirs.add(child);
                }
            }
        }
        dirs.sort((a, b) -> MangaCoverAdapter.naturalCompare(a.getName(), b.getName()));
        if (dirs.isEmpty()) {
            return;
        }
        addInfo(content, "章节（子文件夹）", "共 " + dirs.size() + " 个，点击进入该章节。");
        int shown = 0;
        for (File chapter : dirs) {
            if (shown++ >= MAX_LOCAL_ROWS) {
                addInfo(content, "提示", "仅显示前 " + MAX_LOCAL_ROWS + " 个章节。");
                break;
            }
            Button row = new Button(getContext());
            row.setText("📂 " + chapter.getName());
            row.setAllCaps(false);
            row.setTextSize(17f);
            row.setTextColor(0xFFFFFFFF);
            row.setBackgroundColor(0xFF232C38);
            row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            row.setMinHeight(dp(50));
            row.setOnClickListener(v -> {
                openFolderView(chapter, false);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, dp(3), 0, dp(3));
            content.addView(row, lp);
        }
    }

    private void listFolderFiles(LinearLayout content, File folder) {
        File[] children = folder.listFiles();
        List<File> media = new ArrayList<>();
        if (children != null) {
            for (File child : children) {
                if (child.isFile() && isMedia(child.getName())) {
                    media.add(child);
                }
            }
        }
        final java.util.Comparator<File> mediaBase = SortUtil.comparator(
                mSettings.integer(MangaSettings.SORT_MODE), File::getName, File::lastModified);
        java.util.Comparator<File> mediaCmp = mediaBase;
        if (mSettings.bool(MangaSettings.SORT_VIDEO_FIRST)) {
            final String[] videoExt = mSettings.videoExtensions();
            final java.util.Comparator<File> base = mediaBase;
            mediaCmp = (a, b) -> {
                boolean va = MangaSettings.hasExtension(a.getName(), videoExt);
                boolean vb = MangaSettings.hasExtension(b.getName(), videoExt);
                if (va != vb) return va ? -1 : 1;
                return base.compare(a, b);
            };
        }
        media.sort(mediaCmp);
        if (media.isEmpty()) {
            addInfo(content, "文件", "此目录没有图片或视频，可进入上方章节。");
            return;
        }
        addInfo(content, "文件缩略图",
                "共 " + media.size() + " 个文件，点击缩略图直接跳到该页打开。");
        final int cols = folderColumns();
        final int cellHeight = (int) (140 * mFolderThumbScale);
        final int limit = Math.min(media.size(), 120);
        GridLayout grid = new GridLayout(getContext());
        grid.setColumnCount(cols);
        grid.setUseDefaultMargins(false);
        for (int i = 0; i < limit; i++) {
            final File file = media.get(i);
            LinearLayout cell = new LinearLayout(getContext());
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setBackgroundColor(0xFF24242C);
            cell.setPadding(dp(4), dp(4), dp(4), dp(4));
            cell.setClickable(true);

            ImageView thumb = new ImageView(getContext());
            thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
            thumb.setBackgroundColor(0xFF303038);
            cell.addView(thumb, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(cellHeight)));

            TextView label = new TextView(getContext());
            label.setText((i + 1) + ". " + file.getName());
            label.setTextColor(0xFFE0E0E8);
            label.setTextSize(13f);
            label.setSingleLine(true);
            label.setEllipsize(android.text.TextUtils.TruncateAt.END);
            cell.addView(label);

            // Plain (unweighted) specs: weighted GridLayout cells inside a
            // ScrollView trigger a very expensive repeated measure pass.
            GridLayout.LayoutParams gp = new GridLayout.LayoutParams(
                    GridLayout.spec(i / cols), GridLayout.spec(i % cols));
            gp.setMargins(dp(4), dp(4), dp(4), dp(4));
            cell.setLayoutParams(gp);
            cell.setOnClickListener(v -> openReaderAt(folder, file));
            loadThumb(thumb, file);
            grid.addView(cell);
        }
        content.addView(grid, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        if (media.size() > limit) {
            addInfo(content, "提示",
                    "缩略图仅显示前 " + limit + " 个文件，其余页可用阅读器跳页对话框访问。");
        }
    }

    private void loadThumb(ImageView view, File file) {
        view.setTag(file.getAbsolutePath());
        if (!MangaSettings.hasExtension(file.getName(), mSettings.imageExtensions())) {
            return; // video files keep the placeholder tile
        }
        final String path = file.getAbsolutePath();
        mIoExecutor.execute(() -> {
            final Bitmap bitmap = MangaCoverAdapter.decodeScaled(file, 240, 240);
            mMain.post(() -> {
                if (bitmap == null) {
                    return;
                }
                if (path.equals(view.getTag())) {
                    view.setImageBitmap(bitmap);
                } else {
                    bitmap.recycle();
                }
            });
        });
    }

    private File findCoverRecursive(File dir, String[] images, int depth) {
        File direct = findFirstMedia(dir, images);
        if (direct != null || depth <= 0) {
            return direct;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return null;
        }
        List<File> subDirs = new ArrayList<>();
        for (File child : children) {
            if (child.isDirectory()) {
                subDirs.add(child);
            }
        }
        subDirs.sort((a, b) -> MangaCoverAdapter.naturalCompare(a.getName(), b.getName()));
        for (File sub : subDirs) {
            File found = findCoverRecursive(sub, images, depth - 1);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private boolean hasMediaRecursive(File dir, String[] extensions, int depth) {
        File[] children = dir.listFiles();
        if (children == null) {
            return false;
        }
        List<File> subDirs = new ArrayList<>();
        for (File child : children) {
            if (child.isFile() && MangaSettings.hasExtension(child.getName(), extensions)) {
                return true;
            }
            if (child.isDirectory()) {
                subDirs.add(child);
            }
        }
        if (depth <= 0) {
            return false;
        }
        for (File sub : subDirs) {
            if (hasMediaRecursive(sub, extensions, depth - 1)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------- local

    private void fillLocalPage(LinearLayout content) {
        // The browser owns navigation, sorting and settings, so this page has
        // no header at all: only blocking problems (permission / unreadable
        // directory) are printed above it.
        if (!hasStoragePermission()) {
            addInfo(content, "权限", "存储权限未授予，请在「设置」中申请后重试。");
            return;
        }
        File[] children = mLocalDir != null ? mLocalDir.listFiles() : null;
        if (children == null) {
            addInfo(content, "目录", "无法读取该目录。");
            return;
        }
        List<File> dirs = new ArrayList<>();
        int media = 0;
        for (File child : children) {
            if (child == null) {
                continue;
            }
            if (child.isDirectory()) {
                dirs.add(child);
            } else if (isMedia(child.getName())) {
                media++;
            }
        }
        final int localSort = mSettings.integer(MangaSettings.SORT_MODE);
        final java.util.Comparator<File> localCmp =
                SortUtil.comparator(localSort, File::getName, File::lastModified);
        dirs.sort(localCmp);

        // Unified browser: folders and media in one card grid with breadcrumb,
        // sortable view modes and size/date metadata.
        List<MangaFileBrowser.Entry> entries = new ArrayList<>();
        for (File dir : dirs) {
            MangaFileBrowser.Entry e = new MangaFileBrowser.Entry(
                    dir.getName(), dir.getAbsolutePath(), true);
            int childMedia = 0;
            File[] kids = dir.listFiles();
            if (kids != null) {
                for (File kid : kids) {
                    if (kid.isFile() && isMedia(kid.getName())) {
                        childMedia++;
                    }
                }
            }
            e.meta = childMedia > 0 ? ("文件夹 · " + childMedia + " 个媒体") : "文件夹";
            e.modifiedMs = dir.lastModified();
            entries.add(e);
        }
        File[] localFiles = mLocalDir != null ? mLocalDir.listFiles() : null;
        if (localFiles != null) {
            for (File f : localFiles) {
                if (!f.isFile() || !isMedia(f.getName())) {
                    continue;
                }
                MangaFileBrowser.Entry e = new MangaFileBrowser.Entry(
                        f.getName(), f.getAbsolutePath(), false);
                e.size = f.length();
                e.modifiedMs = f.lastModified();
                e.video = MangaSettings.hasExtension(f.getName(), mSettings.videoExtensions());
                e.thumb = e.video ? null : f;
                e.badge = e.video ? "▶" : null;
                entries.add(e);
            }
        }
        applyReadStates(entries, mLocalDir == null ? null : mLocalDir.getAbsolutePath(),
                path -> path);
        final MangaFileBrowser localBrowser = new MangaFileBrowser(getContext());
        localBrowser.setData(entries,
                mLocalDir == null ? "本地" : mLocalDir.getName(),
                localCrumbs(mLocalDir), null);
        localBrowser.setCanGoBack(mLocalDir != null && mRoot != null && !mLocalDir.equals(mRoot));
        localBrowser.setCallback(new MangaFileBrowser.Callback() {
            @Override
            public void onSortChanged(int sortMode) {
                mSettings.put(MangaSettings.SORT_MODE, sortMode);
            }

            @Override
            public void onOpen(MangaFileBrowser.Entry entry) {
                openReaderAt(mLocalDir, new File(entry.path));
            }

            @Override
            public void onNavigate(String path) {
                File target = new File(path);
                if (target.isDirectory()) {
                    mLocalDir = target;
                    mSettings.setLastDir(target.getAbsolutePath());
                    refreshPage(MangaPage.LOCAL);
                }
            }

            @Override
            public void onBack() {
                File parent = mLocalDir != null ? mLocalDir.getParentFile() : null;
                if (parent != null) {
                    mLocalDir = parent;
                    mSettings.setLastDir(parent.getAbsolutePath());
                    refreshPage(MangaPage.LOCAL);
                }
            }
        });
        finishBrowser(localBrowser, MangaPage.LOCAL, () -> switchPage(MangaPage.SETTINGS));
    }

    // -------------------------------------------------------------- SMB

    private boolean smbConfigured() {
        // Share name is optional: when empty we enumerate all shares on the host.
        String host = mSettings.text(MangaSettings.SMB_HOST);
        return !host.trim().isEmpty();
    }

    private MangaSmb.Auth smbAuth() {
        return new MangaSmb.Auth(
                mSettings.text(MangaSettings.SMB_HOST),
                mSettings.text(MangaSettings.SMB_SHARE),
                mSettings.text(MangaSettings.SMB_DOMAIN),
                mSettings.text(MangaSettings.SMB_USER),
                mSettings.text(MangaSettings.SMB_PASS));
    }

    private void fillSmbPage(LinearLayout content) {
        String share = mSettings.text(MangaSettings.SMB_SHARE);
        boolean shareEmpty = share == null || share.trim().isEmpty();

        if (!smbConfigured() || mSmbConfigOpen) {
            addInfo(content, "SMB2/3 共享设置",
                    "填写主机 IP、账号密码并保存。共享名可留空——留空时会自动列出主机上的所有共享供你选择。");
            String[] fields = {
                    MangaSettings.SMB_HOST, "主机 / IP",
                    MangaSettings.SMB_SHARE, "共享名（留空=列出全部）",
                    MangaSettings.SMB_DOMAIN, "域（可留空）",
                    MangaSettings.SMB_USER, "用户名",
                    MangaSettings.SMB_PASS, "密码",
                    MangaSettings.SMB_PATH, "起始远程路径（可留空=共享根）"};
            final List<EditText> inputs = bindConfigFields(content, fields);
            if (smbConfigured()) {
                // Everything that used to sit in a header row on the browse
                // page lives here now; the page itself is pure browser.
                LinearLayout quick = addRow(content);
                addButton(quick, "▷ 在线阅读当前目录", v -> {
                    mSmbConfigOpen = false;
                    refreshPage(MangaPage.SMB);
                    readSmbFolderOnline(mSmbPath);
                });
                addButton(quick, "＋ 加入书架", v -> {
                    String key = SHELF_SMB + "smb://" + mSettings.text(MangaSettings.SMB_HOST)
                            + "/" + mSettings.text(MangaSettings.SMB_SHARE)
                            + (mSmbPath.isEmpty() ? "" : "/" + mSmbPath);
                    addRemoteToShelf(key);
                });
                addButton(quick, "切换共享", v -> {
                    mSettings.put(MangaSettings.SMB_SHARE, "");
                    mSmbShares.clear();
                    mSmbStatus = "";
                    mSmbConfigOpen = false;
                    refreshPage(MangaPage.SMB);
                });
            }

            LinearLayout actions = addRow(content);
            addButton(actions, "保存并连接", v -> {
                saveConfigFields(fields, inputs);
                mSmbPath = mSettings.text(MangaSettings.SMB_PATH);
                mSmbConfigOpen = false;
                mSmbAutoConnected = true;
                mSmbShares.clear();
                connectSmb();
            });
            if (smbConfigured()) {
                addButton(actions, "清除默认位置", v -> {
                    mSettings.put(MangaSettings.SMB_DEFAULT_PATH, "");
                    Toast.makeText(getContext(), "已清除 SMB 默认位置", Toast.LENGTH_SHORT).show();
                });
                addButton(actions, "取消", v -> {
                    mSmbConfigOpen = false;
                    refreshPage(MangaPage.SMB);
                });
            }
            return;
        }

        // If no share chosen yet: show discovered shares (or a "list shares" button).
        if (shareEmpty) {
            addInfo(content, "SMB 主机 · " + mSettings.text(MangaSettings.SMB_HOST), mSmbStatus);
            LinearLayout actions0 = addRow(content);
            addButton(actions0, "列出共享", v -> listSmbShares());
            addButton(actions0, "设置", v -> {
                mSmbConfigOpen = true;
                refreshPage(MangaPage.SMB);
            });
            if (mSmbShares.isEmpty()) {
                addInfo(content, "共享列表", "点「列出共享」查看该主机上可访问的共享；也可在设置里直接填共享名。");
            } else {
                addInfo(content, "可访问的共享（点选进入）", "共 " + mSmbShares.size() + " 个");
                for (final String name : mSmbShares) {
                    Button row = newButton("▣ " + name);
                    row.setOnClickListener(v -> {
                        mSettings.put(MangaSettings.SMB_SHARE, name);
                        mSmbPath = "";
                        connectSmb();
                    });
                    content.addView(row, wrapParams());
                }
            }
            return;
        }

        // No header at all when connected: status, path and sorting all live in
        // the browser (summary line + quick sheet). Only a real failure is
        // surfaced, and it goes to the browser's own status strip.
        String smbStatus = null;
        if (mSmbStatus != null && (mSmbStatus.startsWith("连接失败")
                || mSmbStatus.startsWith("列出共享失败"))) {
            smbStatus = mSmbStatus;
        }

        // Unified browser: identical cards / breadcrumb / sorting as local files.
        final String[] smbVideoExt = mSettings.videoExtensions();
        List<MangaFileBrowser.Entry> entries = new ArrayList<>();
        for (MangaSmb.Entry entry : mSmbEntries) {
            MangaFileBrowser.Entry e = new MangaFileBrowser.Entry(
                    entry.name, entry.path, entry.directory);
            e.size = entry.size;
            e.modifiedMs = entry.modifiedMs;
            e.video = !entry.directory && MangaSettings.hasExtension(entry.name, smbVideoExt);
            e.badge = e.video ? "▶" : null;
            entries.add(e);
        }
        List<MangaFileBrowser.Crumb> crumbs = new ArrayList<>();
        crumbs.add(new MangaFileBrowser.Crumb("SMB", ""));
        crumbs.add(new MangaFileBrowser.Crumb(share, ""));
        if (!mSmbPath.isEmpty()) {
            StringBuilder acc = new StringBuilder();
            for (String part : mSmbPath.split("/")) {
                if (part.isEmpty()) {
                    continue;
                }
                if (acc.length() > 0) {
                    acc.append('/');
                }
                acc.append(part);
                crumbs.add(new MangaFileBrowser.Crumb(part, acc.toString()));
            }
        }
        final String smbHost = mSettings.text(MangaSettings.SMB_HOST);
        applyReadStates(entries, SmbRemoteManga.keyFor(smbHost, share, mSmbPath),
                path -> SmbRemoteManga.keyFor(smbHost, share, path));
        final MangaFileBrowser smbBrowser = new MangaFileBrowser(getContext());
        smbBrowser.setData(entries,
                smbHost + " / " + share,
                crumbs, smbStatus);
        smbBrowser.setCanGoBack(!mSmbPath.isEmpty());
        smbBrowser.setCallback(new MangaFileBrowser.Callback() {
            @Override
            public void onSortChanged(int sortMode) {
                mSettings.put(MangaSettings.SORT_MODE, sortMode);
            }

            @Override
            public void onOpen(MangaFileBrowser.Entry entry) {
                // If the current folder is itself a chapter (loose images) and
                // its parent holds several such folders, open the PARENT as the
                // manga so the reader gets a chapter playlist and can switch
                // chapters — identical to the local file browser behaviour.
                openSmbAtChapter(smbAuth(), mSmbPath, entry.name);
            }

            @Override
            public void onNavigate(String path) {
                mSmbPath = path;
                connectSmb();
            }

            @Override
            public void onBack() {
                int slash = mSmbPath.lastIndexOf('/');
                mSmbPath = slash > 0 ? mSmbPath.substring(0, slash) : "";
                connectSmb();
            }
        });
        finishBrowser(smbBrowser, MangaPage.SMB, () -> {
            mSmbConfigOpen = true;
            refreshPage(MangaPage.SMB);
        });
    }

    // ------------------------------------------------------------ history

    private static final String HIST_ALL = "";
    private static final String HIST_LOCAL = "LOCAL";
    private static final String HIST_SMB = "SMB";
    private static final String HIST_115 = "115";
    private static final String HIST_EXT = "EXT";

    private String historyTabKey() {
        switch (mHistoryTab) {
            case 1: return HIST_LOCAL;
            case 2: return HIST_SMB;
            case 3: return HIST_115;
            case 4: return HIST_EXT;
            default: return HIST_ALL;
        }
    }

    /**
     * 历史记录: every manga that was opened, grouped by source. The 扩展图源
     * category lives in its own tab that only appears when selected, exactly
     * like the other source sub-pages. Rows are plain list rows so the reading
     * progress bar has room; layout and header buttons match the file browser.
     */
    private void fillHistoryPage(LinearLayout content) {
        LinearLayout tabs = addRow(content);
        String[] labels = {"全部", "本地文件", "SMB", "115", "扩展图源"};
        for (int i = 0; i < labels.length; i++) {
            final int index = i;
            addButton(tabs, (mHistoryTab == i ? "✓ " : "") + labels[i], v -> {
                mHistoryTab = index;
                refreshPage(MangaPage.HISTORY);
            });
        }

        final MangaReadingState state = MangaReadingState.get(getContext());
        // The row below must show where the PC is NOW, not the snapshot taken
        // by the last full sync (NeeView rewrites its settings on every exit,
        // so a cached value looked "固定不变").
        pullPcPositionAsync();
        final String want = historyTabKey();
        // Pin the PC's last-opened position above the list. It comes from the
        // NeeView sync (record id is a PC drive path) and resumes at the exact
        // image, not just the chapter.
        MangaReadingState.Record pcLatest = pcHistoryRecord(state);
        if (pcLatest != null) {
            LinearLayout pin = addRow(content);
            // Two choices, because they answer different questions: "where do
            // I want to read" (详情: chapters / folder / manage) and "just put
            // me back on that image" (继续阅读).
            addButton(pin, "💻 电脑最近阅读：" + pcLatest.title, v ->
                    openPcHistoryRecord(pcLatest));
            addButton(pin, "▶ 继续阅读（第 " + (pcLatest.page + 1) + " 页）", v ->
                    resumePcHistoryRecord(pcLatest));
            addInfo(content, "位置", historyMeta(pcLatest)
                    + " · 点书名进入漫画详情（章节目录 / 打开文件夹 / 管理）");
        }

        List<MangaFileBrowser.Entry> entries = new ArrayList<>();
        for (MangaReadingState.Record record : state.records()) {
            if (pcLatest != null && record.id.equals(pcLatest.id)) {
                continue;  // already pinned above
            }
            if (!want.isEmpty() && !want.equals(record.source)) {
                continue;
            }
            MangaFileBrowser.Entry entry = new MangaFileBrowser.Entry(
                    record.title, record.id, false);
            entry.menuable = true;
            entry.percent = record.percent();
            entry.glyph = historyGlyph(record.source);
            entry.meta = historyMeta(record);
            entry.tag = record;
            entries.add(entry);
        }
        final MangaFileBrowser browser = new MangaFileBrowser(getContext());
        browser.setListMode(true);
        browser.setJumpEnabled(false);
        browser.setData(entries, "历史记录", null,
                entries.isEmpty() ? "还没有打开过漫画。" : null);
        browser.setCanGoBack(false);
        browser.setCallback(new MangaFileBrowser.Callback() {
            @Override
            public void onOpen(MangaFileBrowser.Entry entry) {
                if (entry.tag instanceof MangaReadingState.Record) {
                    openHistoryRecord((MangaReadingState.Record) entry.tag);
                }
            }

            @Override
            public void onNavigate(String path) {
                // 历史 rows never navigate; folders are opened from the menu.
            }

            @Override
            public void onMenu(MangaFileBrowser.Entry entry) {
                if (entry.tag instanceof MangaReadingState.Record) {
                    showHistoryMenu((MangaReadingState.Record) entry.tag, browser);
                }
            }
        });
        browser.setOnDeleteRequested(list -> {
            List<String> ids = new ArrayList<>();
            for (MangaFileBrowser.Entry entry : list) {
                ids.add(entry.path);
            }
            state.removeRecords(ids);
            browser.onEntriesDeleted();
            Toast.makeText(getContext(), "已移除 " + ids.size() + " 条记录",
                    Toast.LENGTH_SHORT).show();
            refreshPage(MangaPage.HISTORY);
        });
        List<MangaFileBrowser.Action> actions = new ArrayList<>();
        actions.add(new MangaFileBrowser.Action("🗑 清除全部", () -> confirmClearHistory(state)));
        actions.add(new MangaFileBrowser.Action("☑ 多选",
                () -> browser.setSelectionMode(true)));
        browser.setHeaderActions(actions);
        browser.setSheetHost(mPageContainer);
        attachBrowser(MangaPage.HISTORY, browser);
    }

    private String historyGlyph(String source) {
        if (HIST_SMB.equals(source)) {
            return "▤";
        }
        if (HIST_115.equals(source)) {
            return "☁";
        }
        if (HIST_EXT.equals(source)) {
            return "◎";
        }
        return "▣";
    }

    private String historySourceName(String source) {
        if (HIST_LOCAL.equals(source)) {
            return "本地文件";
        }
        if (HIST_SMB.equals(source)) {
            return "SMB";
        }
        if (HIST_115.equals(source)) {
            return "115 网盘";
        }
        if (HIST_EXT.equals(source)) {
            return "扩展图源";
        }
        return "漫画";
    }

    /** Throttle for the live PC position read (two SMB text reads). */
    private static final long PC_PULL_MIN_GAP_MS = 10_000L;
    private long mPcPullAt;
    private boolean mPcPullRunning;

    /**
     * Pulls the PC's CURRENT position (NeeView reopens from UserSetting
     * StartUp.LastBookV2) and refreshes the pinned 电脑最近阅读 row. Deliberately
     * NOT the full sync: that writes back to the PC and re-imports 12k history
     * rows, which is far too heavy for simply opening the 历史 page.
     */
    private void pullPcPositionAsync() {
        if (mPcPullRunning || !smbConfigured()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - mPcPullAt < PC_PULL_MIN_GAP_MS) {
            return;
        }
        mPcPullAt = now;
        mPcPullRunning = true;
        final MangaSettings settings = mSettings;
        mIoExecutor.execute(() -> {
            final MangaReadingState state = MangaReadingState.get(getContext());
            MangaNeeViewSync.PcPos pos = null;
            try {
                pos = MangaNeeViewSync.pullLatest(getContext(), settings, state);
            } catch (Throwable t) {
                Log.w(TAG, "pull PC position failed: " + t.getMessage());
            }
            final MangaNeeViewSync.PcPos result = pos;
            mMain.post(() -> {
                mPcPullRunning = false;
                if (result != null && result.valid) {
                    applyPcPosition(result, state);
                }
            });
        });
    }

    /** Writes the pulled position into the history row (and the resume slot). */
    private void applyPcPosition(MangaNeeViewSync.PcPos pos, MangaReadingState state) {
        MangaReadingState.Record existing = state.record(pos.bookId);
        int oldPage = existing == null ? -1 : existing.page;
        int oldTotal = existing == null ? -1 : existing.total;
        String oldChapter = existing == null ? "" : existing.chapterKey;
        String oldTitle = existing == null ? "" : existing.title;

        MangaReadingState.Record record = new MangaReadingState.Record();
        record.id = pos.bookId;
        record.title = pos.bookTitle.isEmpty() ? pos.title : pos.bookTitle;
        record.source = pos.source;
        record.path = pos.bookPath;
        record.chapterKey = pos.chapterKey;
        record.page = pos.page;
        record.total = pos.total;
        record.ts = pos.ts;
        boolean changed = state.overwriteRecord(record);
        boolean moved = oldPage != pos.page || oldTotal != pos.total
                || !oldChapter.equals(pos.chapterKey) || !oldTitle.equals(record.title);
        if (changed || moved) {
            // Make "继续阅读" open exactly that image, not just that chapter.
            MangaSync.updateLegacyResume(getContext(), mSettings, state,
                    java.util.Collections.singletonList(pos.chapterKey));
            if (mCurrentPage == MangaPage.HISTORY) {
                refreshPage(MangaPage.HISTORY);
            }
        }
    }

    /** Newest record written from the PC NeeView sync (PC drive id). */
    @Nullable
    private MangaReadingState.Record pcHistoryRecord(MangaReadingState state) {
        for (MangaReadingState.Record r : state.records()) {
            String id = r.id == null ? "" : r.id;
            if (id.matches("(?i)^[A-Z]:/.*")) {
                return r;
            }
        }
        return null;
    }

    /** Chapter key of a PC record, normalised to the CURRENT SMB settings. */
    @Nullable
    private String pcChapterKey(MangaReadingState.Record record) {
        String chapterKey = record.chapterKey;
        if (chapterKey == null || chapterKey.isEmpty()) {
            chapterKey = record.path;
        }
        if (chapterKey == null || chapterKey.isEmpty()) {
            return null;
        }
        if (!chapterKey.startsWith("smb://")) {
            chapterKey = MangaSync.repairSmbKey(chapterKey, mSettings);
        }
        return chapterKey;
    }

    /**
     * Opens the 书本详情 card of the PC's last book, so 历史 behaves like the
     * shelf: chapter list, jump button, 打开文件夹, 移出书架. Tapping the row
     * used to jump straight into the reader, which is exactly what this page
     * was lacking ("点开还是直接继续阅读了").
     */
    private void openPcHistoryRecord(MangaReadingState.Record record) {
        String chapterKey = pcChapterKey(record);
        if (chapterKey != null && chapterKey.startsWith("smb://")) {
            String prefix = "smb://" + mSettings.text(MangaSettings.SMB_HOST) + "/"
                    + mSettings.text(MangaSettings.SMB_SHARE) + "/";
            if (chapterKey.startsWith(prefix)) {
                openRemoteBookPage(SHELF_SMB + smbBookRoot(chapterKey), true);
                return;
            }
        }
        // 115 / unmapped: no book card available, keep the old behaviour.
        resumePcHistoryRecord(record);
    }

    /** Opens the PC's last position, resuming at the exact image in VR. */
    private void resumePcHistoryRecord(MangaReadingState.Record record) {
        String chapterKey = pcChapterKey(record);
        if (chapterKey != null && chapterKey.startsWith("smb://")) {
            String prefix = "smb://" + mSettings.text(MangaSettings.SMB_HOST) + "/"
                    + mSettings.text(MangaSettings.SMB_SHARE) + "/";
            if (chapterKey.startsWith(prefix)) {
                // Force the exact chapter+image. The old "seed the progress
                // prefs" trick was ignored whenever any chapter of the book had
                // a VR record, because 继续阅读 prefers the furthest record.
                mForceChapterKey = chapterKey;
                mForcePage = Math.max(0, record.page);
                openRemoteManga(smbManga(smbAuth(),
                                chapterKey.substring(prefix.length())),
                        null, false);
                return;
            }
        }
        // Fall back to the normal SMB history opener.
        MangaReadingState.Record local = new MangaReadingState.Record();
        local.id = record.id;
        local.title = record.title;
        local.source = HIST_SMB;
        local.path = MangaSync.repairSmbKey(record.path, mSettings);
        local.chapterKey = chapterKey;
        local.page = record.page;
        local.total = record.total;
        local.ts = record.ts;
        openHistoryRecord(local);
    }

    private String historyMeta(MangaReadingState.Record record) {
        StringBuilder sb = new StringBuilder(historySourceName(record.source));
        if (record.total > 0) {
            sb.append(" · ").append(record.percent()).append('%')
                    .append(" · ").append(Math.min(record.page + 1, record.total))
                    .append('/').append(record.total).append(" 页");
        } else if (record.page > 0) {
            sb.append(" · 第 ").append(record.page + 1).append(" 页");
        }
        if (record.ts > 0) {
            sb.append(" · ").append(MangaFileBrowser.formatDate(record.ts));
        }
        return sb.toString();
    }

    /** Records (or refreshes) the 历史 row of a manga about to be opened. */
    private void noteHistory(String source, String id, String title, String path,
                             String chapterKey) {
        if (id == null || id.isEmpty() || chapterKey == null) {
            return;
        }
        MangaReadingState state = MangaReadingState.get(getContext());
        MangaReadingState.Record record = new MangaReadingState.Record();
        record.id = id;
        record.title = title == null || title.isEmpty() ? id : title;
        record.source = source;
        record.path = path == null ? "" : path;
        record.chapterKey = chapterKey;
        MangaReadingState.Chapter chapter = state.chapter(chapterKey);
        if (chapter != null) {
            record.page = chapter.resumePage();
            record.total = chapter.total;
        }
        state.noteRecord(record);
    }

    private void openHistoryRecord(MangaReadingState.Record record) {
        if (HIST_LOCAL.equals(record.source)) {
            File dir = new File(record.path);
            if (!dir.isDirectory()) {
                Toast.makeText(getContext(), "文件夹不存在：" + record.path,
                        Toast.LENGTH_LONG).show();
                return;
            }
            // Same shape as a shelf tap: book card with chapters and jumps.
            openBookPage(dir, true);
            return;
        }
        if (HIST_SMB.equals(record.source)) {
            String prefix = "smb://" + mSettings.text(MangaSettings.SMB_HOST) + "/"
                    + mSettings.text(MangaSettings.SMB_SHARE) + "/";
            String path = MangaSync.repairSmbKey(record.path, mSettings);
            if (!path.startsWith(prefix)) {
                path = MangaSync.repairSmbKey(path, mSettings);
            }
            if (!path.startsWith(prefix)) {
                Toast.makeText(getContext(), "SMB 主机或共享已改变，请重新连接。",
                        Toast.LENGTH_LONG).show();
                return;
            }
            // Book card first: chapter list, jump-to-latest and 打开文件夹,
            // exactly like a shelf tap. Opening the reader straight away was
            // the reason this page had "too few functions".
            openRemoteBookPage(SHELF_SMB + smbBookRoot(path), true);
            return;
        }
        if (HIST_115.equals(record.source)) {
            String cid = record.path.startsWith("115:")
                    ? record.path.substring(4) : record.path;
            openRemoteBookPage(SHELF_115 + cid + "|" + record.title, true);
            return;
        }
        if (HIST_EXT.equals(record.source)) {
            openExtensionHistory(record, false);
            return;
        }
        Toast.makeText(getContext(), "未知记录来源", Toast.LENGTH_LONG).show();
    }

    /**
     * The book root of a chapter path: the longest bookshelf entry that is a
     * prefix wins, otherwise the parent folder. Without this, a history row
     * pointing at a chapter folder opened a "book" with no chapters at all.
     */
    private String smbBookRoot(String smbPath) {
        if (smbPath == null || smbPath.isEmpty()) {
            return "";
        }
        String key = smbPath.endsWith("/")
                ? smbPath.substring(0, smbPath.length() - 1) : smbPath;
        String best = null;
        for (String shelf : mSettings.bookshelf()) {
            if (shelf == null || !shelf.startsWith(SHELF_SMB)) {
                continue;
            }
            String candidate = MangaSync.repairSmbKey(
                    shelf.substring(SHELF_SMB.length()), mSettings);
            if (candidate == null || candidate.isEmpty()) {
                continue;
            }
            if (key.equals(candidate) || key.startsWith(candidate + "/")) {
                if (best == null || candidate.length() > best.length()) {
                    best = candidate;
                }
            }
        }
        if (best != null) {
            return best;
        }
        int cut = key.lastIndexOf('/');
        return cut > "smb://".length() ? key.substring(0, cut) : key;
    }

    private void openHistoryFolder(MangaReadingState.Record record) {
        if (HIST_LOCAL.equals(record.source)) {
            File dir = new File(record.path);
            if (dir.isDirectory()) {
                mLocalDir = dir;
                mSettings.setLastDir(dir.getAbsolutePath());
                switchPage(MangaPage.LOCAL);
            }
            return;
        }
        if (HIST_SMB.equals(record.source)) {
            String prefix = "smb://" + mSettings.text(MangaSettings.SMB_HOST) + "/"
                    + mSettings.text(MangaSettings.SMB_SHARE) + "/";
            String path = MangaSync.repairSmbKey(record.path, mSettings);
            if (path.startsWith(prefix)) {
                mSmbPath = path.substring(prefix.length());
                mSmbAutoConnected = true;
                switchPage(MangaPage.SMB);
                connectSmb();
            } else {
                Toast.makeText(getContext(), "SMB 主机或共享已改变，请重新连接。",
                        Toast.LENGTH_SHORT).show();
            }
            return;
        }
        if (HIST_115.equals(record.source)) {
            String cid = record.path.startsWith("115:")
                    ? record.path.substring(4) : record.path;
            mNetdiskMode = "115";
            mNetdiskAtRoot = false;
            mP115Cid = cid;
            mP115Title = record.title;
            mP115ParentStack.clear();
            switchPage(MangaPage.WEBDAV);
            listP115Dir(cid);
            return;
        }
        if (HIST_EXT.equals(record.source)) {
            openExtensionHistory(record, true);
        }
    }

    /**
     * Re-opens an extension-source record. [detailsOnly] parks the panel on the
     * manga's detail page inside its own source (what 打开所在文件夹 means for a
     * remote catalogue); otherwise it goes straight back to the saved chapter
     * and page. record.path is "src:&lt;sourceId&gt;:&lt;mangaUrl&gt;".
     */
    private void openExtensionHistory(final MangaReadingState.Record record,
                                      final boolean detailsOnly) {
        String path = record.path == null ? "" : record.path;
        if (!path.startsWith("src:")) {
            Toast.makeText(getContext(), "记录已损坏，请在扩展源里重新打开", Toast.LENGTH_LONG).show();
            return;
        }
        int cut = path.indexOf(':', 4);
        if (cut < 0) {
            Toast.makeText(getContext(), "记录已损坏，请在扩展源里重新打开", Toast.LENGTH_LONG).show();
            return;
        }
        final long sourceId;
        try {
            sourceId = Long.parseLong(path.substring(4, cut));
        } catch (NumberFormatException e) {
            Toast.makeText(getContext(), "记录里的图源 id 无效", Toast.LENGTH_LONG).show();
            return;
        }
        final String mangaUrl = path.substring(cut + 1);
        MangaSourceManager.LoadedSource found = null;
        for (MangaSourceManager.LoadedSource candidate : MangaSourceManager.INSTANCE.getSources()) {
            if (candidate.getSource().getId() == sourceId) {
                found = candidate;
                break;
            }
        }
        if (found == null) {
            if (!MangaSourceManager.INSTANCE.isInitialized()) {
                requestSourceScan();
                Toast.makeText(getContext(), "图源还在加载，请稍后再点一次",
                        Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(getContext(), "这条记录所属的图源没有加载（扩展被卸载？）",
                        Toast.LENGTH_LONG).show();
            }
            return;
        }
        final MangaSourceManager.LoadedSource entry = found;
        mSourceEntry = entry;
        SManga stub = new eu.kanade.tachiyomi.source.model.SMangaImpl();
        stub.setUrl(mangaUrl);
        stub.setTitle(record.title == null ? mangaUrl : record.title);
        mSourceManga = stub;
        mSourceChapters.clear();
        mSourceMangaStatus = "加载详情…";
        if (detailsOnly) {
            switchPage(MangaPage.SOURCE_MANGA);
        }
        MangaSourceRepository.INSTANCE.details(entry.getSource(), stub, (update, error) -> {
            if (update == null) {
                mSourceMangaStatus = "详情加载失败：" + error;
                mMain.post(() -> {
                    if (mCurrentPage == MangaPage.SOURCE_MANGA) {
                        refreshPage(MangaPage.SOURCE_MANGA);
                    }
                });
                return;
            }
            mSourceManga = update.getManga();
            mSourceChapters.clear();
            mSourceChapters.addAll(update.getChapters());
            mSourceMangaStatus = mSourceChapters.size() + " 个章节";
            if (detailsOnly) {
                mMain.post(() -> {
                    if (mCurrentPage == MangaPage.SOURCE_MANGA) {
                        refreshPage(MangaPage.SOURCE_MANGA);
                    }
                });
                return;
            }
            mMain.post(() -> openExtensionHistorySession(record));
        });
    }

    /** Opens the reader at the chapter/page saved for this record. */
    private void openExtensionHistorySession(MangaReadingState.Record record) {
        List<SChapter> list = sortedChapters();
        if (list.isEmpty()) {
            Toast.makeText(getContext(), "这部漫画暂无章节", Toast.LENGTH_SHORT).show();
            return;
        }
        int index = -1;
        String key = record.chapterKey;
        int bar = key == null ? -1 : key.lastIndexOf('|');
        if (bar >= 0) {
            String chapterUrl = key.substring(bar + 1);
            for (int i = 0; i < list.size(); i++) {
                if (chapterUrl.equals(list.get(i).getUrl())) {
                    index = i;
                    break;
                }
            }
        }
        int page = 0;
        float frac = 0f;
        float[] saved = MangaReaderWidget.readChapterProgress(progressPrefs(), srcProgressKey());
        if (saved != null) {
            page = (int) saved[1];
            frac = saved[2];
            if (index < 0) {
                index = (int) saved[0];
            }
        }
        if (index < 0) {
            index = 0;
        }
        index = Math.max(0, Math.min(index, list.size() - 1));
        openSourceSession(list, index, page, frac);
    }

    private void showHistoryMenu(final MangaReadingState.Record record,
                                 final MangaFileBrowser browser) {
        if (mPageContainer == null) {
            return;
        }
        MangaQuickSheet sheet = MangaQuickSheet.open(mPageContainer, record.title, s -> {
            s.section("进度");
            s.caption(historyMeta(record));
            s.divider();
            s.toggleChipsRaw(new String[]{"▶  继续阅读"}, new boolean[]{false}, i -> {
                s.dismiss();
                mMain.post(() -> openHistoryRecord(record));
            });
            String openLabel = HIST_EXT.equals(record.source)
                    ? "📖  打开漫画详情" : "📂  打开所在文件夹";
            s.toggleChipsRaw(new String[]{openLabel}, new boolean[]{false}, i -> {
                s.dismiss();
                mMain.post(() -> openHistoryFolder(record));
            });
            s.toggleChipsRaw(new String[]{"🗑  删除记录（不删文件）"}, new boolean[]{false}, i -> {
                s.dismiss();
                MangaReadingState.get(getContext()).removeRecord(record.id);
                mMain.post(() -> refreshPage(MangaPage.HISTORY));
            });
        }, new MangaQuickSheet.DismissListener() {
            @Override
            public void onConfirm() {
            }
        });
        sheet.withFooter(false);
    }

    private void confirmClearHistory(final MangaReadingState state) {
        if (mPageContainer == null) {
            return;
        }
        MangaQuickSheet sheet = MangaQuickSheet.open(mPageContainer, "清除全部记录", s -> {
            s.section("历史记录");
            s.caption("共 " + state.records().size() + " 条");
            s.divider();
            s.hint("只清空这个列表，不会删除任何文件，也不会清除阅读进度。");
        }, new MangaQuickSheet.DismissListener() {
            @Override
            public void onConfirm() {
                state.clearRecords();
                refreshPage(MangaPage.HISTORY);
            }
        });
        sheet.withFooter(false);
    }

    // ------------------------------------------------ read state & deletion

    /** Maps a browser path to the canonical read-state key. */
    private interface PathKey {
        String key(String path);
    }

    /**
     * Frames every card: folders take the aggregate of the chapters inside
     * them (blue = still reading, green = everything finished), files are green
     * once the reader has passed them. The file order is the reader's own
     * (videos first + the shared sort), so the mark matches what "read" means.
     */
    private void applyReadStates(List<MangaFileBrowser.Entry> entries,
                                 @Nullable String chapterKey, PathKey keyer) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        MangaReadingState state = MangaReadingState.get(getContext());
        for (MangaFileBrowser.Entry entry : entries) {
            if (entry.directory) {
                String key = keyer == null ? entry.path : keyer.key(entry.path);
                entry.state = state.stateOfFolder(key);
                MangaReadingState.Chapter mark = state.chapter(key);
                entry.readTs = mark == null ? 0L : mark.ts;
            }
        }
        if (chapterKey == null) {
            return;
        }
        MangaReadingState.Chapter chapter = state.chapter(chapterKey);
        if (chapter == null) {
            return;
        }
        List<MangaFileCore.Entry> media = new ArrayList<>();
        for (MangaFileBrowser.Entry entry : entries) {
            if (!entry.directory) {
                media.add(new MangaFileCore.Entry(entry.name, entry.path, false,
                        entry.size, entry.modifiedMs));
            }
        }
        media = MangaFileCore.sortForListing(media,
                mSettings.integer(MangaSettings.SORT_MODE),
                mSettings.bool(MangaSettings.SORT_VIDEO_FIRST),
                mSettings.videoExtensions());
        java.util.Set<String> read = new java.util.HashSet<>();
        // A stored page past the end of the real listing is a broken mark (a PC
        // history row whose "page" came from a date inside a file name): drop
        // it instead of painting every image green.
        int reached = MangaReadingState.sanePage(chapter.page, media.size());
        for (int i = 0; i < media.size() && i <= reached; i++) {
            read.add(media.get(i).id);
        }
        // The page the reader stopped on: flag it so the jump button lands on
        // it even when the listing is sorted the other way round.
        String currentId = reached >= 0 && reached < media.size()
                ? media.get(reached).id : null;
        for (MangaFileBrowser.Entry entry : entries) {
            if (!entry.directory && entry.state == 0 && read.contains(entry.path)) {
                entry.state = MangaReadingState.DONE;
            }
            if (!entry.directory && currentId != null && currentId.equals(entry.path)) {
                entry.readTs = 1L;
            }
        }
    }

    /**
     * The reader closed after the user changed chapters: park the browser on
     * the chapter that was actually on screen instead of the entry folder.
     */
    public void onReaderClosed(@Nullable String chapterKey) {
        // Every exit is a sync point: reading a few pages without changing
        // chapters also wrote a mark that has to reach the PC, and that path
        // used to return here before pushing anything.
        maybeAutoPush();
        if (chapterKey == null || chapterKey.isEmpty()) {
            return;
        }
        if (chapterKey.startsWith("smb://")) {
            String prefix = "smb://" + mSettings.text(MangaSettings.SMB_HOST) + "/"
                    + mSettings.text(MangaSettings.SMB_SHARE) + "/";
            if (!chapterKey.startsWith(prefix)) {
                return;
            }
            mSmbPath = chapterKey.substring(prefix.length());
            mSmbAutoConnected = true;
            switchPage(MangaPage.SMB);
            connectSmb();
            return;
        }
        if (chapterKey.startsWith("115:")) {
            String cid = chapterKey.substring(4);
            if (cid.isEmpty() || "0".equals(cid)) {
                return;
            }
            mNetdiskMode = "115";
            mNetdiskAtRoot = false;
            mP115Cid = cid;
            mP115Title = cid;
            switchPage(MangaPage.WEBDAV);
            listP115Dir(cid);
            return;
        }
        File dir = new File(chapterKey);
        if (!dir.isDirectory()) {
            dir = dir.getParentFile();
        }
        if (dir != null && dir.isDirectory()) {
            mLocalDir = dir;
            mSettings.setLastDir(dir.getAbsolutePath());
            switchPage(MangaPage.LOCAL);
        }
    }

    /** Top-right 选择: switches the visible browser into multi-select. */
    private void startSelection() {
        if (mCurrentBrowser != null) {
            mCurrentBrowser.setSelectionMode(true);
        }
    }

    /** Wires the browser's multi-select delete to this page's source. */
    private void attachDelete(final MangaFileBrowser browser, final MangaPage page) {
        browser.setOnDeleteRequested(entries -> confirmDelete(browser, page, entries));
    }

    private void confirmDelete(final MangaFileBrowser browser, final MangaPage page,
                               final List<MangaFileBrowser.Entry> entries) {
        if (entries == null || entries.isEmpty() || mPageContainer == null) {
            return;
        }
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < entries.size() && i < 4; i++) {
            if (i > 0) {
                names.append("、");
            }
            names.append(entries.get(i).name);
        }
        if (entries.size() > 4) {
            names.append(" 等 ").append(entries.size()).append(" 项");
        }
        final boolean remote = page == MangaPage.SMB || page == MangaPage.WEBDAV;
        MangaQuickSheet sheet = MangaQuickSheet.open(mPageContainer, "删除", s -> {
            s.section("将删除");
            s.caption(names.toString());
            s.divider();
            s.hint(remote ? "会同时从 SMB / 网盘上删除，且无法恢复。"
                    : "会从本地存储删除，且无法恢复。");
        }, new MangaQuickSheet.DismissListener() {
            @Override
            public void onConfirm() {
                performDelete(browser, page, entries);
            }
        });
        sheet.withFooter(false);
    }

    private void performDelete(final MangaFileBrowser browser, final MangaPage page,
                               final List<MangaFileBrowser.Entry> entries) {
        final Context context = getContext();
        mIoExecutor.execute(() -> {
            int done = 0;
            String error = null;
            try {
                if (page == MangaPage.LOCAL) {
                    for (MangaFileBrowser.Entry entry : entries) {
                        if (deleteRecursiveLocal(new File(entry.path))) {
                            done++;
                        }
                        MangaReadingState.get(context).forgetPrefix(entry.path);
                    }
                } else if (page == MangaPage.SMB) {
                    List<String> paths = new ArrayList<>();
                    for (MangaFileBrowser.Entry entry : entries) {
                        paths.add(entry.path);
                    }
                    MangaSmb.delete(smbAuth(), paths);
                    done = entries.size();
                    for (MangaFileBrowser.Entry entry : entries) {
                        MangaReadingState.get(context).forgetPrefix(
                                SmbRemoteManga.keyFor(mSettings.text(MangaSettings.SMB_HOST),
                                        mSettings.text(MangaSettings.SMB_SHARE), entry.path));
                    }
                } else if (page == MangaPage.WEBDAV && "115".equals(mNetdiskMode)) {
                    String cookie = mSettings.text(MangaSettings.P115_COOKIE);
                    List<String> ids = new ArrayList<>();
                    for (MangaFileBrowser.Entry entry : entries) {
                        if (entry.tag instanceof Manga115Api.DirEntry) {
                            Manga115Api.DirEntry dir = (Manga115Api.DirEntry) entry.tag;
                            ids.add(!dir.fileId.isEmpty() ? dir.fileId : dir.cid);
                        } else {
                            ids.add(entry.path);
                        }
                    }
                    Manga115Api.deleteFiles(cookie, mP115Cid, ids);
                    done = entries.size();
                    for (String id : ids) {
                        MangaReadingState.get(context).forgetPrefix("115:" + id);
                    }
                }
            } catch (Exception e) {
                error = e.getMessage();
                Log.w(TAG, "delete failed: " + error);
            }
            final int deleted = done;
            final String failure = error;
            mMain.post(() -> {
                if (failure != null) {
                    Toast.makeText(getContext(), "删除失败：" + failure, Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(getContext(), "已删除 " + deleted + " 项", Toast.LENGTH_SHORT).show();
                }
                if (browser != null) {
                    browser.onEntriesDeleted();
                }
                refreshPage(page);
            });
        });
    }

    private static boolean deleteRecursiveLocal(File file) {
        if (file == null || !file.exists()) {
            return true;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursiveLocal(child);
                }
            }
        }
        return file.delete();
    }

    private Button newButton(String text) {
        Button b = new Button(getContext());
        b.setText(text);
        applyBrowserButtonStyle(b);
        b.setTextSize(16f);
        b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        b.setMinHeight(dp(50));
        return b;
    }

    /** Short location name shown in the bottom strip. */
    private String sourceLabel(MangaPage page) {
        switch (page) {
            case LIBRARY: return "书架";
            case HISTORY: return "历史记录";
            case LOCAL: return "本地文件";
            case SMB: return "SMB 共享";
            case WEBDAV: return "网盘";
            case EXTENSIONS: return "漫画源";
            case BOOK: return mBookRemoteKey == null ? "书本详情 · 本地" : "书本详情 · " + mBookTitle;
            case FOLDER: return "文件夹";
            case SETTINGS: return "设置";
            default: return page.label;
        }
    }

    /** An empty header must not reserve blank space above the browser. */
    private void syncHeaderVisibility(LinearLayout content) {
        android.view.ViewParent parent = content.getParent();
        if (!(parent instanceof ScrollView)) {
            return;
        }
        ScrollView header = (ScrollView) parent;
        boolean hasContent = false;
        for (int i = 0; i < content.getChildCount(); i++) {
            if (content.getChildAt(i).getVisibility() == View.VISIBLE) {
                hasContent = true;
                break;
            }
        }
        header.setVisibility(hasContent ? View.VISIBLE : View.GONE);
    }

    /** Applies the shared sort settings, wires the gear button, then attaches. */
    private void finishBrowser(MangaFileBrowser browser, MangaPage page, Runnable settings) {
        browser.setSortConfig(mSettings.integer(MangaSettings.SORT_MODE),
                mSettings.bool(MangaSettings.SORT_VIDEO_FIRST),
                mSettings.bool(MangaSettings.SORT_FOLDER_FIRST));
        browser.setThumbRatio(mSettings.integer(MangaSettings.THUMB_RATIO));
        browser.setThumbSize(mSettings.integer(MangaSettings.THUMB_SIZE));
        browser.setOnSettingsClick(settings);
        // The quick sheet floats over the whole panel, not over the grid only.
        browser.setSheetHost(mPageContainer);
        if (page == MangaPage.LOCAL || page == MangaPage.SMB
                || (page == MangaPage.WEBDAV && "115".equals(mNetdiskMode))) {
            attachDelete(browser, page);
        }
        browser.setHeaderActions(browserHeaderActions(page));
        attachBrowser(page, browser);
    }

    /**
     * 默认位置 / 加入书架 / 开始阅读 / 继续阅读 for the folder currently shown.
     * They sit in a framed group at the top right of the browser header, next to
     * the ⚙ button, and re-evaluate on every folder change because the browser
     * is rebuilt by refreshPage().
     */
    private List<MangaFileBrowser.Action> browserHeaderActions(MangaPage page) {
        List<MangaFileBrowser.Action> out = new ArrayList<>();
        if (page == MangaPage.LOCAL) {
            final File cur = mLocalDir;
            if (cur == null || !cur.isDirectory()) {
                return out;
            }
            final String path = cur.getAbsolutePath();
            out.add(new MangaFileBrowser.Action("★ 默认位置", () -> toggleLocalDefault(cur)));
            out.add(new MangaFileBrowser.Action(
                    mSettings.isInBookshelf(path) ? "★ 已在书架" : "＋ 加入书架",
                    () -> toggleLocalShelf(cur)));
            out.add(new MangaFileBrowser.Action("▶ 开始阅读",
                    () -> openLocalSession(cur, null, false)));
            out.add(new MangaFileBrowser.Action("▶▶ 继续阅读", () -> continueReading(cur)));
            out.add(new MangaFileBrowser.Action("☑ 选择", this::startSelection));
            return out;
        }
        if (page == MangaPage.SMB) {
            if (!smbConfigured() || mSmbConfigOpen) {
                return out;
            }
            out.add(new MangaFileBrowser.Action("★ 默认位置", this::toggleSmbDefault));
            out.add(new MangaFileBrowser.Action("＋ 加入书架", () -> addRemoteToShelf(smbShelfKey())));
            out.add(new MangaFileBrowser.Action("▶ 开始阅读",
                    () -> openRemoteManga(smbManga(smbAuth(), mSmbPath), null, true)));
            out.add(new MangaFileBrowser.Action("▶▶ 继续阅读",
                    () -> openRemoteManga(smbManga(smbAuth(), mSmbPath), null, false)));
            out.add(new MangaFileBrowser.Action("☑ 选择", this::startSelection));
            return out;
        }
        if (page == MangaPage.WEBDAV) {
            if (mNetdiskAtRoot) {
                return out;
            }
            if ("115".equals(mNetdiskMode)) {
                out.add(new MangaFileBrowser.Action("★ 默认位置", this::setP115DefaultDir));
                out.add(new MangaFileBrowser.Action("＋ 加入书架",
                        () -> addRemoteToShelf(SHELF_115 + mP115Cid + "|" + mP115Title)));
                out.add(new MangaFileBrowser.Action("▶ 开始阅读", () -> {
                    String cookie = mSettings.text(MangaSettings.P115_COOKIE);
                    openRemoteManga(p115Manga(cookie, mP115Cid, mP115Title), null, true);
                }));
                out.add(new MangaFileBrowser.Action("▶▶ 继续阅读", () -> {
                    String cookie = mSettings.text(MangaSettings.P115_COOKIE);
                    openRemoteManga(p115Manga(cookie, mP115Cid, mP115Title), null, false);
                }));
                out.add(new MangaFileBrowser.Action("☑ 选择", this::startSelection));
            } else {
                out.add(new MangaFileBrowser.Action("★ 默认位置", () -> {
                    mSettings.setDefaultDir("WEBDAV", mWebDavUrl);
                    Toast.makeText(getContext(), "已设为 WebDAV 默认位置",
                            Toast.LENGTH_SHORT).show();
                }));
                out.add(new MangaFileBrowser.Action("▶ 开始阅读",
                        this::downloadCurrentWebDav));
            }
        }
        return out;
    }

    private String smbShelfKey() {
        return SHELF_SMB + "smb://" + mSettings.text(MangaSettings.SMB_HOST)
                + "/" + mSettings.text(MangaSettings.SMB_SHARE)
                + (mSmbPath.isEmpty() ? "" : "/" + mSmbPath);
    }

    /** Sets the current local folder as default, or jumps to the saved one. */
    private void toggleLocalDefault(File current) {
        if (current == null) {
            return;
        }
        String path = current.getAbsolutePath();
        String def = mSettings.defaultDir("LOCAL");
        if (def.isEmpty() || def.equals(path)) {
            mSettings.setDefaultDir("LOCAL", path);
            Toast.makeText(getContext(), "已设为默认位置", Toast.LENGTH_SHORT).show();
            refreshPage(MangaPage.LOCAL);
            return;
        }
        File dir = new File(def);
        if (!dir.isDirectory()) {
            Toast.makeText(getContext(), "默认位置已不存在，已重新设为当前目录",
                    Toast.LENGTH_SHORT).show();
            mSettings.setDefaultDir("LOCAL", path);
            refreshPage(MangaPage.LOCAL);
            return;
        }
        mLocalDir = dir;
        mSettings.setLastDir(def);
        refreshPage(MangaPage.LOCAL);
    }

    private void toggleLocalShelf(File folder) {
        if (folder == null) {
            return;
        }
        String path = folder.getAbsolutePath();
        if (mSettings.isInBookshelf(path)) {
            mSettings.removeFromBookshelf(path);
            Toast.makeText(getContext(), "已从书架移除", Toast.LENGTH_SHORT).show();
        } else {
            mSettings.addToBookshelf(path);
            Toast.makeText(getContext(), "已加入书架", Toast.LENGTH_SHORT).show();
        }
        refreshPage(MangaPage.LOCAL);
        // Rebuild the shelf now: the old code only rescanned after re-entering
        // the 书架 tab, so a freshly added book stayed invisible until restart.
        refreshShelf();
    }

    /** SMB: remember the current remote path, or jump to the saved one. */
    private void toggleSmbDefault() {
        String def = mSettings.text(MangaSettings.SMB_DEFAULT_PATH);
        if (def == null || def.isEmpty() || def.equals(mSmbPath)) {
            mSettings.put(MangaSettings.SMB_DEFAULT_PATH, mSmbPath);
            Toast.makeText(getContext(), "已设为默认位置", Toast.LENGTH_SHORT).show();
            return;
        }
        mSmbPath = def;
        connectSmb();
    }

    private void setP115DefaultDir() {
        mSettings.put(MangaSettings.P115_DEFAULT_CID, mP115Cid);
        mSettings.put(MangaSettings.P115_DEFAULT_TITLE, mP115Title);
        Toast.makeText(getContext(), "已设为 115 默认目录", Toast.LENGTH_SHORT).show();
    }

    /** Attaches a finished browser to the reserved full-height slot. */
    private void attachBrowser(MangaPage page, View browser) {
        FrameLayout host = mPageBrowsers.get(page);
        if (host == null) {
            return;
        }
        host.removeAllViews();
        host.addView(browser, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        if (browser instanceof MangaFileBrowser) {
            mCurrentBrowser = (MangaFileBrowser) browser;
        }
        updateHeaderSize(page);
    }

    /** Breadcrumb trail from the manga root down to the current directory. */
    private List<MangaFileBrowser.Crumb> localCrumbs(File dir) {
        List<MangaFileBrowser.Crumb> crumbs = new ArrayList<>();
        if (dir == null) {
            return crumbs;
        }
        List<File> chain = new ArrayList<>();
        File cur = dir;
        int guard = 0;
        while (cur != null && guard++ < 40) {
            chain.add(0, cur);
            if (mRoot != null && cur.equals(mRoot)) {
                break;
            }
            cur = cur.getParentFile();
        }
        for (File f : chain) {
            crumbs.add(new MangaFileBrowser.Crumb(f.getName(), f.getAbsolutePath()));
        }
        return crumbs;
    }

    private LinearLayout.LayoutParams wrapParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(3), 0, dp(3));
        return lp;
    }

    private String statusOrHint(String fallback) {
        if (mSmbStatus == null || mSmbStatus.isEmpty()
                || mSmbStatus.startsWith("正在连接")) {
            return fallback;
        }
        return mSmbStatus;
    }

    private void listSmbShares() {
        final MangaSmb.Auth auth = smbAuth();
        if (auth.host.isEmpty()) {
            mSmbStatus = "请先填写主机 IP";
            refreshPage(MangaPage.SMB);
            return;
        }
        mSmbStatus = "正在列出 " + auth.host + " 的共享…";
        refreshPage(MangaPage.SMB);
        mIoExecutor.execute(() -> {
            try {
                final List<String> shares = MangaSmb.listShares(auth);
                mMain.post(() -> {
                    mSmbShares.clear();
                    mSmbShares.addAll(shares);
                    mSmbStatus = "发现 " + shares.size() + " 个共享";
                    Log.i(TAG, "smb shares=" + shares.size());
                    refreshPage(MangaPage.SMB);
                });
            } catch (Exception e) {
                final String message = e.getMessage();
                mMain.post(() -> {
                    mSmbStatus = "列出共享失败：" + message
                            + "（可在设置里手动填共享名）";
                    Log.w(TAG, "smb listShares failed: " + message);
                    refreshPage(MangaPage.SMB);
                });
            }
        });
    }

    private void connectSmb() {
        final MangaSmb.Auth auth = smbAuth();
        final String path = mSmbPath;
        if (auth.host.isEmpty() || auth.share.isEmpty()) {
            // No share chosen: fall back to share enumeration.
            listSmbShares();
            return;
        }
        final int generation = ++mSmbListGeneration;
        // The breadcrumb already points at the folder the user tapped, so the
        // previous folder's rows must go NOW — otherwise the list looks like
        // "已经进去了但还是老文件" until the listing returns.
        mSmbEntries.clear();
        mSmbStatus = "正在读取 " + (path.isEmpty() ? "/" : path);
        refreshPage(MangaPage.SMB);
        mIoExecutor.execute(() -> {
            try {
                final List<MangaSmb.Entry> result = MangaSmb.list(auth, path);
                mMain.post(() -> {
                    if (generation != mSmbListGeneration) {
                        return;   // user already moved to another folder
                    }
                    mSmbEntries.clear();
                    mSmbEntries.addAll(result);
                    mSmbStatus = "已列出 " + result.size() + " 项";
                    Log.i(TAG, "smb list ok=" + result.size() + " path=" + path);
                    refreshPage(MangaPage.SMB);
                });
            } catch (Exception e) {
                final String message = e.getMessage();
                mMain.post(() -> {
                    if (generation != mSmbListGeneration) {
                        return;
                    }
                    mSmbStatus = "连接失败：" + message;
                    mSmbEntries.clear();
                    Log.w(TAG, "smb list failed: " + message);
                    refreshPage(MangaPage.SMB);
                });
            }
        });
    }

    /** Mirrors an SMB folder tree to local cache, then opens it with the
     *  normal local reader (chapters = sub-folders, bookmarks + preload work). */
    /** Opens the current SMB folder as an ONLINE manga (on-demand pages). */
    private void readSmbFolderOnline(String remotePath) {
        final MangaSmb.Auth auth = smbAuth();
        if (auth.share.isEmpty()) {
            mSmbStatus = "请先选择一个共享";
            refreshPage(MangaPage.SMB);
            return;
        }
        openRemoteManga(smbManga(auth, remotePath));
    }

    private void readSmbFolderAsManga(String remotePath) {
        final MangaSmb.Auth auth = smbAuth();
        if (auth.share.isEmpty()) {
            mSmbStatus = "请先选择一个共享";
            refreshPage(MangaPage.SMB);
            return;
        }
        final String mangaRoot = remotePath == null ? "" : remotePath;
        String leaf = mangaRoot.isEmpty() ? auth.share
                : mangaRoot.substring(mangaRoot.lastIndexOf('/') + 1);
        final String mangaName = MangaSmb.safePublicName(leaf);
        // Stable local path -> stable bookmark keys.
        final java.io.File localRoot = new java.io.File(
                new java.io.File(mSettings.text(MangaSettings.DOWNLOAD_DIR), "SMB"), mangaName);
        mSmbStatus = "正在下载《" + mangaName + "》到本地…";
        refreshPage(MangaPage.SMB);
        mIoExecutor.execute(() -> {
            try {
                String[] media = concat(mSettings.imageExtensions(), mSettings.videoExtensions());
                final int chapters = MangaSmb.mirrorManga(auth, mangaRoot, localRoot, media,
                        (done, total) -> {
                            if (done % 5 == 0 || done == total) {
                                mMain.post(() -> {
                                    mSmbStatus = "下载 " + done + "/" + total + " 页";
                                    refreshPage(MangaPage.SMB);
                                });
                            }
                        });
                mMain.post(() -> {
                    mSmbStatus = "《" + mangaName + "》已缓存 " + chapters + " 章";
                    if (chapters > 0) {
                        openMangaRoot(localRoot);
                    } else {
                        Toast.makeText(getContext(), "该文件夹内没有可阅读的图片/视频",
                                Toast.LENGTH_SHORT).show();
                        refreshPage(MangaPage.SMB);
                    }
                });
            } catch (Exception e) {
                final String message = e.getMessage();
                mMain.post(() -> {
                    mSmbStatus = "下载失败：" + message;
                    Log.w(TAG, "smb mirror failed: " + message);
                    refreshPage(MangaPage.SMB);
                });
            }
        });
    }

    private static String[] concat(String[] a, String[] b) {
        String[] out = new String[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    /** Downloads one remote file into its own cache folder and opens it in the
     *  reader as a single-page manga - like double-clicking a file on a PC. */
    private interface SingleFileFetcher { void fetch(File dest) throws Exception; }

    private void openSingleRemoteFile(final String displayName, final SingleFileFetcher fetcher) {
        openSingleRemoteFile(displayName, displayName, fetcher);
    }

    private void openSingleRemoteFile(final String displayName, final String cacheKey,
                                      final SingleFileFetcher fetcher) {
        File base = getContext().getExternalCacheDir();
        if (base == null) base = getContext().getCacheDir();
        // Hash the stable path (not a timestamp): reopening the same file reuses
        // its cached copy instead of piling up a fresh folder every time.
        final File singleDir = new File(new File(base, "remote-single"),
                stableHash(cacheKey));
        Toast.makeText(getContext(), "正在打开 " + displayName, Toast.LENGTH_SHORT).show();
        mIoExecutor.execute(() -> {
            try {
                if (!singleDir.exists() && !singleDir.mkdirs()) {
                    throw new IllegalStateException("无法创建缓存目录");
                }
                String ext = "jpg";
                int dot = displayName.lastIndexOf('.');
                if (dot > 0 && dot < displayName.length() - 1) {
                    ext = displayName.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
                }
                File dest = new File(singleDir, "0000." + ext);
                fetcher.fetch(dest);
                if (!dest.exists() || dest.length() == 0) {
                    throw new IllegalStateException("文件下载为空");
                }
                mMain.post(() -> openMangaRoot(singleDir));
            } catch (Exception e) {
                final String msg = e.getMessage();
                mMain.post(() -> Toast.makeText(getContext(),
                        "打开文件失败：" + msg, Toast.LENGTH_LONG).show());
            }
        });
    }

    /** Opens a local folder as a manga root without the "single chapter -> parent"
     *  fallback in openLocalSession (our mirrored root must stay the root). */
    private void openMangaRoot(File folder) {
        if (folder == null) return;
        Context context = getContext();
        if (!(context instanceof VRBrowserActivity)) return;
        List<File> chapters = chapterPlaylist(folder);
        int page = 0;
        float frac = 0f;
        int index = 0;
        float[] saved = MangaReaderWidget.readChapterProgress(
                progressPrefs(), "local:" + folder.getAbsolutePath());
        if (saved != null) {
            // The chapter key (when present) beats the stored index.
            String savedKey = MangaReaderWidget.readChapterKey(
                    progressPrefs(), "local:" + folder.getAbsolutePath());
            int savedIdx = savedKey == null || savedKey.isEmpty()
                    ? -1 : chapters.indexOf(new File(savedKey));
            index = savedIdx >= 0 ? savedIdx
                    : Math.max(0, Math.min((int) saved[0], chapters.size() - 1));
            page = (int) saved[1];
            frac = saved[2];
        }
        MangaChapterSession session = MangaChapterSession.local(
                folder, chapters, index, page, frac, null);
        ((VRBrowserActivity) context).openMangaReaderSession(session);
        Log.i(TAG, "openMangaRoot " + folder.getAbsolutePath()
                + " chapters=" + chapters.size());
    }

    private void downloadSingleSmb(MangaSmb.Entry entry) {
        final MangaSmb.Auth auth = smbAuth();
        openSingleRemoteFile(entry.name, "smb:" + entry.path, dest ->
                MangaSmb.download(auth, entry.path, dest, null));
    }

    // ----------------------------------------------------------- WebDAV

    // ----------------------------------------------------------- 115 netdisk

    /** 115 account settings (QR login / status). Shown only inside the
     *  "⚙ 设置" fold so the netdisk page itself is a clean file manager. */
    private void fill115LoginSection(LinearLayout content) {
        String cookie = mSettings.text(MangaSettings.P115_COOKIE);
        boolean loggedIn = !cookie.isEmpty();
        if (!mP115Restored) {
            mP115Restored = true;
            String lastCid = mSettings.text(MangaSettings.P115_LAST_CID);
            if (!lastCid.isEmpty()) {
                mP115Cid = lastCid;
                mP115Title = mSettings.text(MangaSettings.P115_LAST_TITLE);
                if (mP115Title.isEmpty()) mP115Title = "115 漫画";
            }
        }
        addInfo(content, "115 网盘（扫码登录）",
                loggedIn
                        ? "已登录。返回目录列表即可浏览；点文件夹进入，点图片进入看图。"
                        : "用 115 手机 App 扫码登录，登录态保存在本机。");
        addInfo(content, "115 状态", mP115Status);

        LinearLayout row = addRow(content);
        if (loggedIn) {
            addButton(row, "校验登录", v -> verify115Cookie());
            addButton(row, "重新扫码", v -> start115Login());
            addButton(row, "退出登录", v -> {
                mSettings.put(MangaSettings.P115_COOKIE, "");
                Manga115Api.clearDirectUrlCache();
                mP115Status = "已退出登录";
                mP115Qr = null;
                mP115PollHandler.removeCallbacks(mP115Poll);
                clearP115QrBitmap();
                mNetdiskAtRoot = true;
                refreshPage(MangaPage.WEBDAV);
            });
        } else {
            addButton(row, "扫码登录", v -> start115Login());
        }

        // Default folder for 115 (a cid + title). Set to the directory the user
        // is currently standing in, so entering the netdisk jumps straight there.
        if (loggedIn) {
            String defCid = mSettings.text(MangaSettings.P115_DEFAULT_CID);
            addInfo(content, "115 默认目录",
                    defCid.isEmpty() ? "未设置（进入时加载根目录）"
                            : mSettings.text(MangaSettings.P115_DEFAULT_TITLE));
            LinearLayout defRow = addRow(content);
            addButton(defRow, "设为当前目录", v -> {
                mSettings.put(MangaSettings.P115_DEFAULT_CID, mP115Cid);
                mSettings.put(MangaSettings.P115_DEFAULT_TITLE, mP115Title);
                Toast.makeText(getContext(), "已设为 115 默认目录", Toast.LENGTH_SHORT).show();
            });
            addButton(defRow, "清除默认", v -> {
                mSettings.put(MangaSettings.P115_DEFAULT_CID, "");
                mSettings.put(MangaSettings.P115_DEFAULT_TITLE, "");
                refreshPage(MangaPage.WEBDAV);
            });
        }

        if (mP115Qr != null) {
            // Generate once and cache: refreshing the page must not re-create
            // a large bitmap on every poll (that path caused a native crash).
            if (mP115QrBitmap == null && mP115Qr.qrContent != null) {
                mP115QrBitmap = qrBitmap(mP115Qr.qrContent, 720);
            }
            if (mP115QrBitmap != null) {
                android.widget.ImageView qrImage = new android.widget.ImageView(getContext());
                qrImage.setImageBitmap(mP115QrBitmap);
                qrImage.setAdjustViewBounds(true);
                int qrDp = dp(440);
                LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(qrDp, qrDp);
                ip.gravity = Gravity.CENTER_HORIZONTAL;
                ip.setMargins(0, dp(12), 0, dp(12));
                qrImage.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
                content.addView(qrImage, ip);
                addInfo(content, "请用 115 App 扫码", "扫码后在手机上确认，本页面会自动登录。");
            } else {
                addInfo(content, "二维码生成失败", "请用手机打开：\n" + mP115Qr.qrContent);
            }
        }
    }

    /** Pure 115 directory browser: folders first, then media files, with a
     *  compact action row. No config/login UI lives here. */
    private void fill115Browser(LinearLayout content) {
        final int p115Sort = mSettings.integer(MangaSettings.SORT_MODE);
        final boolean p115FolderFirst = mSettings.bool(MangaSettings.SORT_FOLDER_FIRST);
        final java.util.Comparator<Manga115Api.DirEntry> p115Base =
                SortUtil.comparator(p115Sort,
                        (Manga115Api.DirEntry e) -> e.name,
                        (Manga115Api.DirEntry e) -> e.modifiedMs,
                        (Manga115Api.DirEntry e) -> Math.max(0, e.size));
        final String[] videoExt = mSettings.videoExtensions();
        mP115Entries.sort((a, b) -> {
            if (p115FolderFirst && a.isDir != b.isDir) return a.isDir ? -1 : 1;
            if (mSettings.bool(MangaSettings.SORT_VIDEO_FIRST) && !a.isDir && !b.isDir) {
                boolean va = MangaSettings.hasExtension(a.name, videoExt);
                boolean vb = MangaSettings.hasExtension(b.name, videoExt);
                if (va != vb) return va ? -1 : 1;
            }
            return p115Base.compare(a, b);
        });
        if (mP115Entries.isEmpty()) {
            addInfo(content, "目录内容",
                    (mP115DirStatus == null || mP115DirStatus.isEmpty())
                            ? "空目录或尚未读取成功。" : mP115DirStatus);
            return;
        }
        // Unified browser, same cards / breadcrumb / sorting as local and SMB.
        List<MangaFileBrowser.Entry> entries = new ArrayList<>();
        for (Manga115Api.DirEntry e : mP115Entries) {
            String childId = !e.fileId.isEmpty() ? e.fileId : e.cid;
            MangaFileBrowser.Entry item = new MangaFileBrowser.Entry(
                    e.name, e.isDir ? childId : e.name, e.isDir);
            item.size = e.size;
            item.modifiedMs = e.modifiedMs;
            item.video = !e.isDir && MangaSettings.hasExtension(e.name, videoExt);
            item.badge = item.video ? "▶" : null;
            item.tag = e;
            entries.add(item);
        }
        List<MangaFileBrowser.Crumb> crumbs = new ArrayList<>();
        crumbs.add(new MangaFileBrowser.Crumb("115 网盘", "0"));
        if (!"0".equals(mP115Cid)) {
            crumbs.add(new MangaFileBrowser.Crumb(
                    mP115Title == null ? mP115Cid : mP115Title, mP115Cid));
        }
        applyReadStates(entries, "115:" + mP115Cid, path -> "115:" + path);
        final MangaFileBrowser p115Browser = new MangaFileBrowser(getContext());
        String p115Status = (mP115DirStatus != null && mP115DirStatus.startsWith("读取"))
                ? mP115DirStatus : null;
        p115Browser.setData(entries,
                mP115Title == null ? "115 网盘" : mP115Title, crumbs, p115Status);
        p115Browser.setCanGoBack(!"0".equals(mP115Cid));
        p115Browser.setCallback(new MangaFileBrowser.Callback() {
            @Override
            public void onSortChanged(int sortMode) {
                mSettings.put(MangaSettings.SORT_MODE, sortMode);
            }

            @Override
            public void onOpen(MangaFileBrowser.Entry entry) {
                String cookie = mSettings.text(MangaSettings.P115_COOKIE);
                String rootCid = mP115Cid;
                String rootTitle = mP115Title;
                // A folder that holds pages itself is a chapter, not the book:
                // open the parent so the reader still has a chapter playlist.
                boolean loose = false;
                for (Manga115Api.DirEntry e : mP115Entries) {
                    if (e.fileId != null && !e.fileId.isEmpty()
                            && MangaSettings.hasExtension(e.name,
                            concat(mSettings.imageExtensions(), mSettings.videoExtensions()))) {
                        loose = true;
                        break;
                    }
                }
                if (loose && !mP115ParentStack.isEmpty()) {
                    String[] up = mP115ParentStack.peek();
                    Integer dirs = mP115DirCounts.get(up[0]);
                    if (dirs != null && dirs >= 2) {
                        rootCid = up[0];
                        rootTitle = up[1];
                    }
                }
                openRemoteManga(p115Manga(cookie, rootCid, rootTitle), entry.name);
            }

            @Override
            public void onNavigate(String path) {
                if ("0".equals(path)) {
                    mNetdiskAtRoot = true;
                    refreshPage(MangaPage.WEBDAV);
                    return;
                }
                String title = path;
                for (Manga115Api.DirEntry e : mP115Entries) {
                    String childId = !e.fileId.isEmpty() ? e.fileId : e.cid;
                    if (path.equals(childId)) {
                        title = e.name;
                        break;
                    }
                }
                mP115ParentStack.push(new String[]{mP115Cid, mP115Title});
                mP115Cid = path;
                mP115Title = title;
                mSettings.put(MangaSettings.P115_LAST_CID, mP115Cid);
                mSettings.put(MangaSettings.P115_LAST_TITLE, mP115Title);
                listP115Dir(mP115Cid);
            }

            @Override
            public void onBack() {
                if (!mP115ParentStack.isEmpty()) {
                    String[] parent = mP115ParentStack.pop();
                    mP115Cid = parent[0];
                    mP115Title = parent[1];
                } else {
                    mP115Cid = "0";
                    mP115Title = "115 网盘";
                }
                mSettings.put(MangaSettings.P115_LAST_CID, mP115Cid);
                mSettings.put(MangaSettings.P115_LAST_TITLE, mP115Title);
                listP115Dir(mP115Cid);
            }
        });
        finishBrowser(p115Browser, MangaPage.WEBDAV, () -> {
            mNetdiskSettingsOpen = true;
            refreshPage(MangaPage.WEBDAV);
        });
    }

    private void listP115Dir(final String cid) {
        final String cookie = mSettings.text(MangaSettings.P115_COOKIE);
        if (cookie == null || cookie.isEmpty()) return;
        mP115DirStatus = "正在读取 115 目录…";
        refreshPage(MangaPage.WEBDAV);
        mIoExecutor.execute(() -> {
            try {
                final List<Manga115Api.DirEntry> result = Manga115Api.listDir(cookie, cid);
                mMain.post(() -> {
                    mP115Entries.clear();
                    mP115Entries.addAll(result);
                    int dirCount = 0;
                    for (Manga115Api.DirEntry e : result) {
                        if (e.fileId == null || e.fileId.isEmpty()) {
                            dirCount++;
                        }
                    }
                    mP115DirCounts.put(cid, dirCount);
                    mP115DirStatus = "已列出 " + result.size() + " 项";
                    refreshPage(MangaPage.WEBDAV);
                });
            } catch (Exception e) {
                final String msg = e.getMessage();
                // A failed listing (e.g. after heavy reading) is usually an
                // expired / rate-limited cookie. Clear stale direct links and
                // tell the user to re-login instead of silently showing an
                // empty folder ("看不了目录").
                boolean auth = msg != null && (msg.contains("errno=990001")
                        || msg.contains("errno=990002") || msg.contains("登录")
                        || msg.contains("401") || msg.contains("403"));
                if (auth) {
                    Manga115Api.clearDirectUrlCache();
                }
                final String status = auth
                        ? "登录态已失效，请到设置里重新扫码登录（" + msg + "）"
                        : "读取失败：" + msg;
                mMain.post(() -> {
                    mP115DirStatus = status;
                    mP115Entries.clear();
                    refreshPage(MangaPage.WEBDAV);
                });
            }
        });
    }

    private void readP115Online(String cid, String title) {
        String cookie = mSettings.text(MangaSettings.P115_COOKIE);
        if (cookie == null || cookie.isEmpty()) {
            Toast.makeText(getContext(), "请先登录 115", Toast.LENGTH_SHORT).show();
            return;
        }
        openRemoteManga(p115Manga(cookie, cid, title));
    }

    private void clearP115QrBitmap() {
        if (mP115QrBitmap != null && !mP115QrBitmap.isRecycled()) {
            mP115QrBitmap.recycle();
        }
        mP115QrBitmap = null;
    }

    private void start115Login() {
        mNetdiskSettingsOpen = true; // QR lives in the settings fold
        mP115Status = "正在获取二维码…";
        clearP115QrBitmap();
        mP115Qr = null;
        refreshPage(MangaPage.WEBDAV);
        mIoExecutor.execute(() -> {
            try {
                final Manga115Api.QrSession session = Manga115Api.startQr();
                mMain.post(() -> {
                    mP115Qr = session;
                    mP115Status = "等待扫码…";
                    refreshPage(MangaPage.WEBDAV);
                    mP115PollHandler.removeCallbacks(mP115Poll);
                    mP115PollHandler.postDelayed(mP115Poll, 1200L);
                });
            } catch (Exception e) {
                final String msg = e.getMessage();
                mMain.post(() -> {
                    mP115Status = "获取二维码失败：" + msg;
                    refreshPage(MangaPage.WEBDAV);
                });
            }
        });
    }

    private void poll115Qr() {
        final Manga115Api.QrSession session = mP115Qr;
        if (session == null) return;
        mIoExecutor.execute(() -> {
            try {
                final int status = Manga115Api.pollQr(session);
                mMain.post(() -> {
                    if (mP115Qr != session) return;
                    if (status == Manga115Api.STATUS_CONFIRMED) {
                        mP115Status = "已扫码，正在登录…";
                        refreshPage(MangaPage.WEBDAV);
                        exchange115Cookie(session);
                    } else if (status == Manga115Api.STATUS_FAILED) {
                        mP115Status = "二维码已失效，请重新扫码";
                        mP115Qr = null;
                        clearP115QrBitmap();
                        mP115PollHandler.removeCallbacks(mP115Poll);
                        refreshPage(MangaPage.WEBDAV);
                    } else {
                        if (status == Manga115Api.STATUS_SCANNED) {
                            mP115Status = "已扫描，请在手机上确认…";
                        }
                        mP115PollHandler.postDelayed(mP115Poll, 1500L);
                    }
                });
            } catch (Exception e) {
                // Transient poll errors: keep retrying.
                mMain.post(() -> mP115PollHandler.postDelayed(mP115Poll, 2000L));
            }
        });
    }

    private void exchange115Cookie(final Manga115Api.QrSession session) {
        final String device = mSettings.text(MangaSettings.P115_DEVICE);
        mIoExecutor.execute(() -> {
            try {
                final String cookie = Manga115Api.exchangeCookie(session, device);
                mMain.post(() -> {
                    Manga115Api.clearDirectUrlCache();
                    mSettings.put(MangaSettings.P115_COOKIE, cookie);
                    mP115Status = "登录成功，已保存登录态";
                    mP115Qr = null;
                    clearP115QrBitmap();
                    mP115PollHandler.removeCallbacks(mP115Poll);
                    mNetdiskSettingsOpen = false;
                    mNetdiskAtRoot = true;
                    Toast.makeText(getContext(), "115 登录成功", Toast.LENGTH_SHORT).show();
                    refreshPage(MangaPage.WEBDAV);
                });
            } catch (Exception e) {
                final String msg = e.getMessage();
                mMain.post(() -> {
                    mP115Status = "登录失败：" + msg;
                    mP115Qr = null;
                    clearP115QrBitmap();
                    mP115PollHandler.removeCallbacks(mP115Poll);
                    refreshPage(MangaPage.WEBDAV);
                });
            }
        });
    }

    private void verify115Cookie() {
        final String cookie = mSettings.text(MangaSettings.P115_COOKIE);
        mP115Status = "正在校验…";
        refreshPage(MangaPage.WEBDAV);
        mIoExecutor.execute(() -> {
            final boolean valid = Manga115Api.validate(cookie);
            mMain.post(() -> {
                mP115Status = valid ? "登录态有效" : "登录已过期，请重新扫码";
                if (!valid) mSettings.put(MangaSettings.P115_COOKIE, "");
                refreshPage(MangaPage.WEBDAV);
            });
        });
    }

    /** Renders QR text to a bitmap with zxing. */
    private android.graphics.Bitmap qrBitmap(String text, int size) {
        try {
            if (text == null || text.isEmpty()) {
                return null;
            }
            // Keep the module count modest: 115's qrcode payload can be a long
            // URL; a fixed 320px canvas with L correction stays small and safe.
            java.util.Map<com.google.zxing.EncodeHintType, Object> hints = new java.util.EnumMap<>(
                    com.google.zxing.EncodeHintType.class);
            hints.put(com.google.zxing.EncodeHintType.CHARACTER_SET, "UTF-8");
            hints.put(com.google.zxing.EncodeHintType.ERROR_CORRECTION,
                    com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.L);
            hints.put(com.google.zxing.EncodeHintType.MARGIN, 1);
            com.google.zxing.common.BitMatrix matrix = new com.google.zxing.qrcode.QRCodeWriter()
                    .encode(text, com.google.zxing.BarcodeFormat.QR_CODE, size, size, hints);
            int w = matrix.getWidth();
            int h = matrix.getHeight();
            int[] pixels = new int[w * h];
            for (int y = 0; y < h; y++) {
                int offset = y * w;
                for (int x = 0; x < w; x++) {
                    pixels[offset + x] = matrix.get(x, y) ? 0xFF000000 : 0xFFFFFFFF;
                }
            }
            android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(
                    w, h, android.graphics.Bitmap.Config.ARGB_8888);
            bmp.setPixels(pixels, 0, w, 0, 0, w, h);
            Log.i(TAG, "QR bitmap ok " + w + "x" + h);
            return bmp;
        } catch (Throwable t) {
            // WriterException / OOM / any native issue must never kill the app.
            Log.w(TAG, "QR bitmap failed: " + t);
            return null;
        }
    }

    private void fillWebDavPage(LinearLayout content) {
        // No header row on the browse pages: ⚙ in the browser header opens the
        // settings fold, so the netdisk page starts directly with its browser.
        if (mNetdiskSettingsOpen) {
            LinearLayout nav = addRow(content);
            addButton(nav, "← 返回网盘", v -> {
                mNetdiskSettingsOpen = false;
                refreshPage(MangaPage.WEBDAV);
            });

            LinearLayout quick = addRow(content);
            addButton(quick, "▷ 在线阅读当前目录", v -> {
                mNetdiskSettingsOpen = false;
                refreshPage(MangaPage.WEBDAV);
                if ("webdav".equals(mNetdiskMode)) {
                    downloadCurrentWebDav();
                } else {
                    readP115Online(mP115Cid, mP115Title);
                }
            });
            addButton(quick, "＋ 115 加入书架", v ->
                    addRemoteToShelf(SHELF_115 + mP115Cid + "|" + mP115Title));
            fill115LoginSection(content);
            fillWebDavSettings(content);
            return;
        }

        // Pure file-manager view: a top-level drive list, then the open drive.
        String cookie115 = mSettings.text(MangaSettings.P115_COOKIE);
        boolean has115 = !cookie115.isEmpty();
        boolean hasWebdav = !mSettings.text(MangaSettings.WEBDAV_URL).trim().isEmpty();

        if (mNetdiskAtRoot) {
            // Drive picker as cards, not a stack of buttons: the browser is the
            // one place where every source looks and behaves the same.
            List<MangaFileBrowser.Entry> drives = new ArrayList<>();
            MangaFileBrowser.Entry cloud = new MangaFileBrowser.Entry(
                    has115 ? "115 网盘" : "115 网盘（未登录）",
                    has115 ? "115" : "115-login", true);
            cloud.meta = has115 ? "云端文件 · 已登录" : "点 ⚙ 设置 扫码登录";
            cloud.glyph = "☁";
            drives.add(cloud);
            if (hasWebdav) {
                MangaFileBrowser.Entry dav = new MangaFileBrowser.Entry(
                        "WebDAV 网盘", "webdav", true);
                dav.meta = mSettings.text(MangaSettings.WEBDAV_URL);
                dav.glyph = "☁";
                drives.add(dav);
            }
            List<MangaFileBrowser.Crumb> crumbs = new ArrayList<>();
            crumbs.add(new MangaFileBrowser.Crumb("网盘", ""));
            final MangaFileBrowser driveBrowser = new MangaFileBrowser(getContext());
            driveBrowser.setData(drives, "网盘", crumbs,
                    has115 || hasWebdav ? null : "尚未配置网盘：在 ⚙ 设置 里扫码登录 115 或填写 WebDAV 地址。");
            driveBrowser.setCanGoBack(false);
            driveBrowser.setCallback(new MangaFileBrowser.Callback() {
            @Override
            public void onSortChanged(int sortMode) {
                mSettings.put(MangaSettings.SORT_MODE, sortMode);
            }

                @Override
                public void onOpen(MangaFileBrowser.Entry entry) {
                    onNavigate(entry.path);
                }

                @Override
                public void onNavigate(String path) {
                    if ("115-login".equals(path)) {
                        mNetdiskSettingsOpen = true;
                        refreshPage(MangaPage.WEBDAV);
                        return;
                    }
                    if ("115".equals(path)) {
                        mNetdiskMode = "115";
                        mNetdiskAtRoot = false;
                        String def = mSettings.text(MangaSettings.P115_DEFAULT_CID);
                        mP115Cid = def.isEmpty() ? "0" : def;
                        mP115Title = mSettings.text(MangaSettings.P115_DEFAULT_TITLE);
                        if (mP115Title.isEmpty()) {
                            mP115Title = "115网盘";
                        }
                        mP115ParentStack.clear();
                        listP115Dir(mP115Cid);
                        return;
                    }
                    if ("webdav".equals(path)) {
                        mNetdiskMode = "webdav";
                        mNetdiskAtRoot = false;
                        mWebDavUrl = mSettings.text(MangaSettings.WEBDAV_URL);
                        connectWebDav();
                    }
                }
            });
            finishBrowser(driveBrowser, MangaPage.WEBDAV, () -> {
                mNetdiskSettingsOpen = true;
                refreshPage(MangaPage.WEBDAV);
            });
            return;
        }

        if ("115".equals(mNetdiskMode)) {
            fill115Browser(content);
        } else {
            fillWebDavBrowser(content);
        }
    }

    /** WebDAV connection settings - only rendered inside the ⚙ 设置 fold. */
    private void fillWebDavSettings(LinearLayout content) {
        addInfo(content, "WebDAV 设置",
                "真实 PROPFIND 列目录 + HTTP GET 下载；格式过滤与并发取自漫画设置。");
        String[] fields = {
                MangaSettings.WEBDAV_URL, "WebDAV 地址",
                MangaSettings.WEBDAV_USER, "用户名",
                MangaSettings.WEBDAV_PASS, "密码"};
        final List<EditText> inputs = bindConfigFields(content, fields);
        LinearLayout actions = addRow(content);
        addButton(actions, "保存配置", v -> {
            saveConfigFields(fields, inputs);
            mWebDavUrl = mSettings.text(MangaSettings.WEBDAV_URL);
            refreshPage(MangaPage.WEBDAV);
        });
        addButton(actions, "打开本地下载目录", v ->
                openReader(new File(mSettings.text(MangaSettings.DOWNLOAD_DIR))));
    }

    /** Pure WebDAV directory browser (no config UI). */
    private void fillWebDavBrowser(LinearLayout content) {
        if (mWebDavEntries.isEmpty()) {
            addInfo(content, "目录内容", statusOrHint("空目录或尚未连接成功。"));
            return;
        }
        List<MangaFileBrowser.Entry> entries = new ArrayList<>();
        for (MangaWebDav.Entry entry : mWebDavEntries) {
            MangaFileBrowser.Entry e = new MangaFileBrowser.Entry(
                    entry.name, entry.href, entry.directory);
            e.size = entry.size;
            e.video = !entry.directory
                    && MangaSettings.hasExtension(entry.name, mSettings.videoExtensions());
            e.badge = e.video ? "▶" : null;
            e.tag = entry;
            entries.add(e);
        }
        List<MangaFileBrowser.Crumb> crumbs = new ArrayList<>();
        crumbs.add(new MangaFileBrowser.Crumb("WebDAV", ""));
        String trimmedUrl = mWebDavUrl.endsWith("/")
                ? mWebDavUrl.substring(0, mWebDavUrl.length() - 1) : mWebDavUrl;
        int lastSlash = trimmedUrl.lastIndexOf('/');
        if (lastSlash > 8) {
            crumbs.add(new MangaFileBrowser.Crumb(trimmedUrl.substring(lastSlash + 1), ""));
        }
        final MangaFileBrowser davBrowser = new MangaFileBrowser(getContext());
        davBrowser.setData(entries, "WebDAV", crumbs, statusOrHint(null));
        davBrowser.setCanGoBack(true);
        davBrowser.setCallback(new MangaFileBrowser.Callback() {
            @Override
            public void onSortChanged(int sortMode) {
                mSettings.put(MangaSettings.SORT_MODE, sortMode);
            }

            @Override
            public void onOpen(MangaFileBrowser.Entry entry) {
                if (entry.tag instanceof MangaWebDav.Entry) {
                    downloadSingleWebDav((MangaWebDav.Entry) entry.tag);
                }
            }

            @Override
            public void onNavigate(String href) {
                // A folder tile carries its href; the root crumb carries "".
                if (href == null || href.isEmpty()) {
                    mNetdiskAtRoot = true;
                    refreshPage(MangaPage.WEBDAV);
                    return;
                }
                try {
                    mWebDavUrl = MangaWebDav.resolve(mWebDavUrl, href);
                    if (!mWebDavUrl.endsWith("/")) {
                        mWebDavUrl += "/";
                    }
                    connectWebDav();
                } catch (Exception e) {
                    mWebDavStatus = "路径解析失败：" + e.getMessage();
                    refreshPage(MangaPage.WEBDAV);
                }
            }

            @Override
            public void onBack() {
                String trimmed = mWebDavUrl.endsWith("/")
                        ? mWebDavUrl.substring(0, mWebDavUrl.length() - 1) : mWebDavUrl;
                int parentSlash = trimmed.lastIndexOf('/');
                if (parentSlash > 8) {
                    mWebDavUrl = trimmed.substring(0, parentSlash + 1);
                    connectWebDav();
                } else {
                    mNetdiskAtRoot = true;
                    refreshPage(MangaPage.WEBDAV);
                }
            }
        });
        finishBrowser(davBrowser, MangaPage.WEBDAV, () -> {
            mNetdiskSettingsOpen = true;
            refreshPage(MangaPage.WEBDAV);
        });
    }

    private void connectWebDav() {
        final String url = mWebDavUrl;
        final String user = mSettings.text(MangaSettings.WEBDAV_USER);
        final String pass = mSettings.text(MangaSettings.WEBDAV_PASS);
        if (url.isEmpty()) {
            mWebDavStatus = "请先在上方填写 WebDAV 地址";
            refreshPage(MangaPage.WEBDAV);
            return;
        }
        mWebDavStatus = "正在连接 " + url;
        refreshPage(MangaPage.WEBDAV);
        mIoExecutor.execute(() -> {
            try {
                List<MangaWebDav.Entry> result = MangaWebDav.list(url, user, pass);
                mMain.post(() -> {
                    mWebDavEntries.clear();
                    mWebDavEntries.addAll(result);
                    mWebDavStatus = "已列出 " + result.size() + " 项";
                    Log.i(TAG, "webdav list ok=" + result.size());
                    refreshPage(MangaPage.WEBDAV);
                });
            } catch (Exception e) {
                final String message = e.getMessage();
                mMain.post(() -> {
                    mWebDavStatus = "连接失败：" + message;
                    mWebDavEntries.clear();
                    Log.w(TAG, "webdav list failed: " + message);
                    refreshPage(MangaPage.WEBDAV);
                });
            }
        });
    }

    private List<MangaWebDav.Entry> mediaEntries() {
        List<MangaWebDav.Entry> media = new ArrayList<>();
        String[] images = mSettings.imageExtensions();
        String[] videos = mSettings.videoExtensions();
        for (MangaWebDav.Entry entry : mWebDavEntries) {
            if (!entry.directory && (MangaSettings.hasExtension(entry.name, images)
                    || MangaSettings.hasExtension(entry.name, videos))) {
                media.add(entry);
            }
        }
        return media;
    }

    private void downloadCurrentWebDav() {
        final List<MangaWebDav.Entry> media = mediaEntries();
        if (media.isEmpty()) {
            Toast.makeText(getContext(), "当前目录没有可下载的图片/视频", Toast.LENGTH_SHORT).show();
            return;
        }
        String name = folderNameFromUrl(mWebDavUrl);
        File destination = new File(mSettings.text(MangaSettings.DOWNLOAD_DIR), name);
        new MangaDownloader(getContext()).download(media, mWebDavUrl,
                mSettings.text(MangaSettings.WEBDAV_USER),
                mSettings.text(MangaSettings.WEBDAV_PASS),
                destination, status -> {
                    mWebDavStatus = status;
                    if (status.startsWith("下载完成")
                            && mSettings.bool(MangaSettings.DOWNLOAD_AUTO_NEXT)) {
                        for (MangaWebDav.Entry entry : mWebDavEntries) {
                            if (entry.directory) {
                                try {
                                    mWebDavUrl = MangaWebDav.resolve(mWebDavUrl, entry.href);
                                    if (!mWebDavUrl.endsWith("/")) {
                                        mWebDavUrl += "/";
                                    }
                                    connectWebDav();
                                } catch (Exception ignored) {
                                }
                                break;
                            }
                        }
                    }
                    Toast.makeText(getContext(), status, Toast.LENGTH_SHORT).show();
                });
    }

    private void downloadSingleWebDav(MangaWebDav.Entry entry) {
        String name = folderNameFromUrl(mWebDavUrl);
        File destination = new File(new File(mSettings.text(MangaSettings.DOWNLOAD_DIR), name),
                entry.name);
        mIoExecutor.execute(() -> {
            try {
                String url = MangaWebDav.resolve(mWebDavUrl, entry.href);
                MangaWebDav.download(url, mSettings.text(MangaSettings.WEBDAV_USER),
                        mSettings.text(MangaSettings.WEBDAV_PASS), destination, null);
                mMain.post(() -> {
                    mWebDavStatus = "已下载 " + entry.name;
                    Toast.makeText(getContext(), "已下载 " + entry.name, Toast.LENGTH_SHORT).show();
                    openReader(destination.getParentFile());
                });
            } catch (Exception e) {
                mMain.post(() -> {
                    mWebDavStatus = "下载失败：" + e.getMessage();
                    refreshPage(MangaPage.WEBDAV);
                });
            }
        });
    }

    private static String folderNameFromUrl(String url) {
        String clean = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        int slash = clean.lastIndexOf('/');
        String name = slash >= 0 ? clean.substring(slash + 1) : "webdav";
        return name.replaceAll("[^a-zA-Z0-9_\\-]", "_");
    }

    // -------------------------------------------------------- extensions

    private void fillExtensionsPage(LinearLayout content) {
        addInfo(content, "自定义漫画源 / 扩展应用",
                "已安装的 Mihon/Tachiyomi 扩展自动信任加载（lib 1.4/1.6）。单源应用直接列出；多源应用点名称展开。源名优先显示扩展内置名称。");
        if (!MangaSourceManager.INSTANCE.isInitialized()) {
            if (mSourceScanning) {
                addInfo(content, "已加载图源", "正在扫描扩展…完成后自动刷新");
            } else if (mSourceScanTries >= 2) {
                addInfo(content, "已加载图源", "扫描未完成，点下方“重新扫描”重试");
                LinearLayout retry = addRow(content);
                addButton(retry, "重新扫描", v -> {
                    mSourceScanTries = 0;
                    requestSourceScan();
                });
            } else {
                addInfo(content, "已加载图源", "准备扫描扩展…");
                requestSourceScan();
            }
            return;
        }
        List<MangaSourceManager.LoadedSource> sources = MangaSourceManager.INSTANCE.getSources();
        Map<String, List<MangaSourceManager.LoadedSource>> groups = new LinkedHashMap<>();
        for (MangaSourceManager.LoadedSource entry : sources) {
            List<MangaSourceManager.LoadedSource> list = groups.get(entry.getPkgName());
            if (list == null) {
                list = new ArrayList<>();
                groups.put(entry.getPkgName(), list);
            }
            list.add(entry);
        }
        addInfo(content, "已加载图源", sources.size() + " 个源 / " + groups.size() + " 个应用");
        for (Map.Entry<String, List<MangaSourceManager.LoadedSource>> g : groups.entrySet()) {
            final String pkg = g.getKey();
            List<MangaSourceManager.LoadedSource> list = g.getValue();
            MangaSourceManager.LoadedSource first = list.get(0);
            if (list.size() == 1) {
                // Single-source package: one flat row, no collapse layer.
                LinearLayout row = addRow(content);
                if (first.getIcon() != null) {
                    ImageView icon = new ImageView(getContext());
                    icon.setImageDrawable(first.getIcon());
                    LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(40), dp(40));
                    ip.setMargins(0, dp(4), dp(8), dp(4));
                    row.addView(icon, ip);
                }
                addButton(row, first.getSource().getName() + " [" + first.getSource().getLang() + "]",
                        v -> openSourceBrowse(first));
                if (first.getSource() instanceof ConfigurableSource) {
                    addButton(row, "设置", v -> openSourceSettings(first));
                }
                continue;
            }
            boolean expanded = mExpandedPkgs.contains(pkg);
            LinearLayout header = addRow(content);
            if (first.getIcon() != null) {
                ImageView icon = new ImageView(getContext());
                icon.setImageDrawable(first.getIcon());
                LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(44), dp(44));
                ip.setMargins(0, dp(4), dp(8), dp(4));
                header.addView(icon, ip);
            }
            addButton(header, first.getAppLabel() + "（" + list.size() + " 源）"
                    + (expanded ? " ▲" : " ▼"), v -> {
                if (mExpandedPkgs.contains(pkg)) {
                    mExpandedPkgs.remove(pkg);
                } else {
                    mExpandedPkgs.add(pkg);
                }
                refreshPage(MangaPage.EXTENSIONS);
            });
            if (!expanded) {
                continue;
            }
            for (MangaSourceManager.LoadedSource entry : list) {
                LinearLayout row = addRow(content);
                addButton(row, entry.getSource().getName() + " [" + entry.getSource().getLang() + "]",
                        v -> openSourceBrowse(entry));
                if (entry.getSource() instanceof ConfigurableSource) {
                    addButton(row, "设置", v -> openSourceSettings(entry));
                }
            }
        }
        List<MangaSourceManager.LoadFailure> failures = MangaSourceManager.INSTANCE.getFailures();
        if (!failures.isEmpty()) {
            addInfo(content, "未识别扩展", failures.size() + " 个 · 点名称查看错误摘要，完整堆栈见 logcat(MangaSource)");
            for (MangaSourceManager.LoadFailure f : failures) {
                LinearLayout row = addRow(content);
                addButton(row, "⚠ " + f.getAppLabel(), v ->
                        Toast.makeText(getContext(), f.getPkgName() + "\n" + f.getError(), Toast.LENGTH_LONG).show());
            }
        }

        File extDir = new File(mSettings.text(MangaSettings.SOURCE_ROOT), "Extensions");
        File[] apks = extDir.exists() ? extDir.listFiles((dir, name) ->
                name.toLowerCase(Locale.ROOT).endsWith(".apk")) : null;
        addInfo(content, "本地 APK", extDir.getAbsolutePath()
                + " · " + (apks == null ? 0 : apks.length) + " 个");
        if (apks != null) {
            for (File apk : apks) {
                LinearLayout row = addRow(content);
                addButton(row, "安装 " + apk.getName(), v -> installApk(apk));
            }
        }
        LinearLayout actions = addRow(content);
        addButton(actions, "重新扫描", v -> {
            mSourceScanTries = 0;
            mIoExecutor.execute(() -> {
                MangaSourceManager.INSTANCE.reload(getContext());
                mMain.post(() -> refreshPage(MangaPage.EXTENSIONS));
            });
        });
    }

    /** Runs one extension scan on the IO thread, then repaints the page. */
    private void requestSourceScan() {
        if (mSourceScanning) {
            return;
        }
        mSourceScanning = true;
        mSourceScanTries++;
        mIoExecutor.execute(() -> {
            try {
                MangaSourceManager.INSTANCE.init(getContext());
            } catch (Throwable t) {
                Log.e(TAG, "source scan failed", t);
            }
            mMain.post(() -> {
                mSourceScanning = false;
                if (mCurrentPage == MangaPage.EXTENSIONS) {
                    refreshPage(MangaPage.EXTENSIONS);
                }
            });
        });
    }

    // ------------------------------------------- extension source browsing

    private void openSourceBrowse(MangaSourceManager.LoadedSource entry) {
        final boolean sameSource = mSourceEntry != null
                && mSourceEntry.getSource().getId() == entry.getSource().getId();
        mSourceEntry = entry;
        mSourceQuery = "";
        mSourcePage = 1;
        mSourceLatest = false;
        mSourceFiltersActive = false;
        if (!sameSource) {
            mSourceMangas.clear();
            mSourceHasNext = false;
            mSourceFilters = null;
        }
        switchPage(MangaPage.SOURCE_BROWSE);
        if (sameSource && !mSourceMangas.isEmpty()) {
            // Coming back to a source we already listed: paint the cached grid
            // immediately and refresh behind it, instead of blocking on the
            // network with an empty page ("首页打开很慢").
            mSourceStatus = "第 1 页 · " + mSourceMangas.size() + " 部";
            refreshPage(MangaPage.SOURCE_BROWSE);
        }
        startSourceBrowse();
    }

    private void startSourceBrowse() {
        if (mSourceEntry == null) {
            return;
        }
        mSourceStatus = "加载中…";
        refreshPage(MangaPage.SOURCE_BROWSE);
        Source source = mSourceEntry.getSource();
        MangaSourceRepository.Callback<MangasPage> cb = (page, error) -> {
            if (page == null) {
                mSourceStatus = "加载失败：" + error;
                mSourceMangas.clear();
                mSourceHasNext = false;
                Log.w(TAG, "browse cb error: " + error);
            } else {
                List<SManga> items = new ArrayList<>(page.getMangas());
                int hidden = 0;
                if (!mSettings.bool(MangaSettings.SHOW_PAID_SECTION)) {
                    String extra = mSettings.text(MangaSettings.SOURCE_PAID_KEYWORDS);
                    for (int i = items.size() - 1; i >= 0; i--) {
                        if (MangaPaidFilter.isPaid(items.get(i).getUrl(), extra)) {
                            items.remove(i);
                            hidden++;
                        }
                    }
                }
                mSourceMangas.clear();
                mSourceMangas.addAll(items);
                mSourceHasNext = page.getHasNextPage();
                mSourceStatus = "第 " + mSourcePage + " 页 · " + mSourceMangas.size() + " 部"
                        + (hidden > 0 ? "（已隐藏付费 " + hidden + "）" : "");
                Log.i(TAG, "browse cb: " + mSourceMangas.size() + " manga, hasNext=" + mSourceHasNext
                        + ", hiddenPaid=" + hidden
                        + (mSourceMangas.isEmpty() ? "" : ", first=" + mSourceMangas.get(0).getTitle()));
            }
            refreshPage(MangaPage.SOURCE_BROWSE);
        };
        if (mSourceLatest) {
            MangaSourceRepository.INSTANCE.latest(source, mSourcePage, cb);
        } else {
            MangaSourceRepository.INSTANCE.browse(source, mSourcePage, mSourceQuery,
                    mSourceFiltersActive ? mSourceFilters : null, cb);
        }
    }

    private void fillSourceBrowsePage(LinearLayout content) {
        if (mSourceEntry == null) {
            addInfo(content, "未选择图源", "请先到“漫画源扩展”页选择一个图源。");
            return;
        }
        Source source = mSourceEntry.getSource();
        if (mTitle != null) {
            mTitle.setText(source.getName());
        }
        if (mPanelSource != null) {
            mPanelSource.setText(source.getName());
        }
        // Compact two-row header: the cover grid must keep the bulk of the
        // window height. A tall header starved the weighted grid to 0px on
        // the small window, which looked like "count shown but no manga".
        LinearLayout nav = addRow(content);
        addButton(nav, "← 返回", v -> switchPage(MangaPage.EXTENSIONS));
        addButton(nav, "筛选", v -> openSourceFilters());
        if (source instanceof ConfigurableSource) {
            addButton(nav, "设置", v -> openSourceSettings(mSourceEntry));
        }
        TextView status = new TextView(getContext());
        status.setText(mSourceStatus + (mSourceFiltersActive ? " · 已筛选" : ""));
        status.setTextSize(15f);
        status.setTextColor(0xFFB0B0B8);
        status.setSingleLine(true);
        status.setEllipsize(android.text.TextUtils.TruncateAt.END);
        status.setPadding(dp(10), 0, 0, 0);
        nav.addView(status, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout searchRow = addRow(content);
        EditText input = new EditText(getContext());
        input.setHint("搜索关键词");
        input.setText(mSourceQuery);
        input.setTextColor(0xFFFFFFFF);
        input.setHintTextColor(0xFF808088);
        input.setTextSize(16f);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        searchRow.addView(input, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        addButton(searchRow, "搜索", v -> {
            mSourceQuery = input.getText().toString().trim();
            mSourcePage = 1;
            mSourceLatest = false;
            startSourceBrowse();
        });
        addButton(searchRow, "热门", v -> {
            mSourceQuery = "";
            mSourceLatest = false;
            mSourcePage = 1;
            startSourceBrowse();
        });
        if (source.getSupportsLatest()) {
            addButton(searchRow, "最新", v -> {
                mSourceQuery = "";
                mSourceLatest = true;
                mSourcePage = 1;
                startSourceBrowse();
            });
        }
        if (mSourcePage > 1) {
            addButton(searchRow, "↑页", v -> {
                mSourcePage--;
                startSourceBrowse();
            });
        }
        if (mSourceHasNext) {
            addButton(searchRow, "↓页", v -> {
                mSourcePage++;
                startSourceBrowse();
            });
        }

        if (mSourceAdapter == null || mSourceAdapterSource != source) {
            mSourceAdapterSource = source;
            mSourceAdapter = new SourceCoverAdapter(getContext(), source, this::openSourceManga);
            mSourceGrid.setAdapter(mSourceAdapter);
        }
        int sourceSpan = Math.max(2, spanCount());
        mSourceGrid.setLayoutManager(new GridLayoutManager(getContext(), sourceSpan));
        mSourceAdapter.setCardWidth(gridCardWidthPx(sourceSpan));
        mSourceAdapter.update(mSourceMangas);
        content.addView(mSourceGrid, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        final int items = mSourceMangas.size();
        mSourceGrid.post(() -> Log.i(TAG, "browse grid: items=" + items
                + " adapter=" + mSourceAdapter.getItemCount()
                + " w=" + mSourceGrid.getWidth() + " h=" + mSourceGrid.getHeight()
                + " children=" + mSourceGrid.getChildCount()
                + " visible=" + mSourceGrid.isShown()));
    }

    private void searchSourceBy(String query) {
        mSourceQuery = query;
        mSourceLatest = false;
        mSourcePage = 1;
        switchPage(MangaPage.SOURCE_BROWSE);
        startSourceBrowse();
    }

    // ---------------------------------------------------- source filters

    private void openSourceFilters() {
        if (mSourceEntry == null) {
            return;
        }
        if (mSourceFilters != null && mSourceFilters.getList() != null) {
            showSourceFilterSheet();
            return;
        }
        MangaSourceRepository.INSTANCE.fetchFilters(mSourceEntry.getSource(), (filters, error) -> {
            if (filters == null) {
                Toast.makeText(getContext(), "读取筛选失败：" + error, Toast.LENGTH_LONG).show();
                return;
            }
            mSourceFilters = filters;
            applyDefaultSort(filters);
            mMain.post(this::showSourceFilterSheet);
        });
    }

    /** Floating 筛选 window over the browse page: same sheet language as the
     *  file-manager quick settings, no extra page in between. */
    private void showSourceFilterSheet() {
        if (mSourceEntry == null || mSourceFilters == null || mPageContainer == null) {
            return;
        }
        final FilterList filters = mSourceFilters;
        MangaQuickSheet sheet = MangaQuickSheet.open(mPageContainer,
                mSourceEntry.getSource().getName() + " · 筛选",
                s -> {
                    if (filters.getList().isEmpty()) {
                        s.hint("该扩展没有提供筛选选项。");
                    } else {
                        renderFilterSheet(s, filters.getList());
                    }
                },
                new MangaQuickSheet.DismissListener() {
                    @Override
                    public void onConfirm() {
                        mSourceFiltersActive = true;
                        mSourcePage = 1;
                        startSourceBrowse();
                    }

                    @Override
                    public void onReset() {
                        resetFilterStates(filters);
                        mSourceFiltersActive = false;
                    }
                });
        sheet.withFooter(true);
    }

    @SuppressWarnings("unchecked")
    private void resetFilterStates(FilterList filters) {
        for (Object o : filters.getList()) {
            resetFilterState((Filter) o);
        }
        applyDefaultSort(filters);
    }

    @SuppressWarnings("unchecked")
    private void resetFilterState(Filter f) {
        if (f instanceof Filter.Group) {
            for (Object o : (java.util.List<?>) ((Filter.Group) f).getState()) {
                resetFilterState((Filter) o);
            }
        } else if (f instanceof Filter.Select) {
            ((Filter.Select) f).setState(0);
        } else if (f instanceof Filter.CheckBox) {
            ((Filter.CheckBox) f).setState(false);
        } else if (f instanceof Filter.TriState) {
            ((Filter.TriState) f).setState(Filter.TriState.STATE_IGNORE);
        } else if (f instanceof Filter.Text) {
            ((Filter.Text) f).setState("");
        } else if (f instanceof Filter.Sort) {
            ((Filter.Sort) f).setState(new Filter.Sort.Selection(0, true));
        }
    }

    /** User default: every catalogue sorts newest-first unless the extension
     *  says otherwise; pick the matching option of any sort-like filter. */
    @SuppressWarnings("unchecked")
    private void applyDefaultSort(FilterList filters) {
        for (Object o : filters.getList()) {
            Filter f = (Filter) o;
            if (f instanceof Filter.Select) {
                Filter.Select sel = (Filter.Select) f;
                String name = sel.getName().toLowerCase(Locale.ROOT);
                if (!name.contains("sort") && !sel.getName().contains("排序")) {
                    continue;
                }
                Object[] vals = sel.getValues();
                for (int i = 0; i < vals.length; i++) {
                    String s = String.valueOf(vals[i]);
                    if (s.contains("新到旧") || s.contains("最新")
                            || s.toLowerCase(Locale.ROOT).contains("newest")) {
                        sel.setState(i);
                        break;
                    }
                }
            } else if (f instanceof Filter.Sort) {
                Filter.Sort sort = (Filter.Sort) f;
                if (sort.getState() != null) {
                    continue;
                }
                String[] vals = sort.getValues();
                for (int i = 0; i < vals.length; i++) {
                    String s = vals[i];
                    if (s.contains("新到旧") || s.contains("最新")
                            || s.toLowerCase(Locale.ROOT).contains("newest")) {
                        sort.setState(new Filter.Sort.Selection(i, false));
                        break;
                    }
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void renderFilterSheet(MangaQuickSheet s, java.util.List<?> filters) {
        java.util.List<Filter> toggles = new ArrayList<>();
        for (Object o : filters) {
            Filter f = (Filter) o;
            if (f instanceof Filter.CheckBox || f instanceof Filter.TriState) {
                toggles.add(f);
                continue;
            }
            flushToggleChips(s, toggles);
            if (f instanceof Filter.Group) {
                s.divider();
                s.section(f.getName());
                renderFilterSheet(s, (java.util.List<?>) ((Filter.Group) f).getState());
            } else if (f instanceof Filter.Header) {
                s.divider();
                s.section(f.getName());
            } else if (f instanceof Filter.Separator) {
                s.divider();
            } else if (f instanceof Filter.Select) {
                Filter.Select sel = (Filter.Select) f;
                Object[] vals = sel.getValues();
                String[] labels = new String[vals.length];
                for (int i = 0; i < vals.length; i++) {
                    labels[i] = String.valueOf(vals[i]);
                }
                int state = (Integer) sel.getState();
                s.section(f.getName());
                s.segments(labels,
                        Math.max(0, Math.min(state, Math.max(0, labels.length - 1))),
                        sel::setState);
            } else if (f instanceof Filter.Sort) {
                renderSortFilter(s, (Filter.Sort) f);
            } else if (f instanceof Filter.Text) {
                Filter.Text text = (Filter.Text) f;
                s.section(f.getName());
                s.textRow(f.getName(), (String) text.getState(), text::setState);
            }
        }
        flushToggleChips(s, toggles);
    }

    /** Consecutive checkbox / tristate filters become one wrapping 字段 row. */
    private void flushToggleChips(MangaQuickSheet s, java.util.List<Filter> toggles) {
        if (toggles.isEmpty()) {
            return;
        }
        String[] texts = new String[toggles.size()];
        boolean[] on = new boolean[toggles.size()];
        for (int i = 0; i < toggles.size(); i++) {
            Filter f = toggles.get(i);
            if (f instanceof Filter.CheckBox) {
                boolean checked = Boolean.TRUE.equals(((Filter.CheckBox) f).getState());
                texts[i] = f.getName();
                on[i] = checked;
            } else {
                int st = (Integer) f.getState();
                texts[i] = (st == Filter.TriState.STATE_INCLUDE ? "✓ "
                        : st == Filter.TriState.STATE_EXCLUDE ? "✗ " : "○ ") + f.getName();
                on[i] = st != Filter.TriState.STATE_IGNORE;
            }
        }
        java.util.List<Filter> snapshot = new ArrayList<>(toggles);
        toggles.clear();
        s.toggleChipsRaw(texts, on, i -> {
            Filter f = snapshot.get(i);
            if (f instanceof Filter.CheckBox) {
                ((Filter.CheckBox) f).setState(
                        !Boolean.TRUE.equals(((Filter.CheckBox) f).getState()));
            } else {
                int st = (Integer) f.getState();
                ((Filter.TriState) f).setState((st + 1) % 3);
            }
        });
    }

    /** Sort filters follow NextPlayer: round key chips + an ascending pair. */
    private void renderSortFilter(MangaQuickSheet s, Filter.Sort sort) {
        String[] vals = sort.getValues();
        if (vals == null || vals.length == 0) {
            return;
        }
        Filter.Sort.Selection sel = sort.getState();
        int idx = sel == null ? 0 : Math.max(0, Math.min(sel.getIndex(), vals.length - 1));
        boolean asc = sel == null || sel.getAscending();
        String[] glyphs = new String[vals.length];
        for (int i = 0; i < vals.length; i++) {
            glyphs[i] = vals[i] == null || vals[i].isEmpty()
                    ? "?" : vals[i].substring(0, 1);
        }
        s.section(sort.getName());
        s.roundChips(glyphs, vals, idx, i -> {
            Filter.Sort.Selection cur = sort.getState();
            boolean a = cur == null || cur.getAscending();
            sort.setState(new Filter.Sort.Selection(i, a));
        });
        s.segments(new String[]{"↑ 升序", "↓ 降序"}, asc ? 0 : 1, i -> {
            Filter.Sort.Selection cur = sort.getState();
            int index = cur == null ? 0 : cur.getIndex();
            sort.setState(new Filter.Sort.Selection(index, i == 0));
        });
    }

    private ChipFlowLayout mChipRow;

    /** Lays chips out left-to-right and wraps ONLY when the next chip would
     *  exceed the available width. The old code hard-coded "3 per row", which
     *  wasted the wider bookshelf/detail panel and produced many short rows. */
    private static final class ChipFlowLayout extends LinearLayout {
        private final int mGap;

        ChipFlowLayout(Context context, int gapPx) {
            super(context);
            mGap = gapPx;
            setOrientation(HORIZONTAL);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = View.MeasureSpec.getSize(widthMeasureSpec)
                    - getPaddingLeft() - getPaddingRight();
            int lineX = 0;
            int lineH = 0;
            int totalH = 0;
            final int count = getChildCount();
            for (int i = 0; i < count; i++) {
                View child = getChildAt(i);
                if (child.getVisibility() == GONE) {
                    continue;
                }
                measureChildWithMargins(child, widthMeasureSpec, 0, heightMeasureSpec, 0);
                android.view.ViewGroup.MarginLayoutParams lp =
                        (android.view.ViewGroup.MarginLayoutParams) child.getLayoutParams();
                int cw = child.getMeasuredWidth() + lp.leftMargin + lp.rightMargin;
                int ch = child.getMeasuredHeight() + lp.topMargin + lp.bottomMargin;
                if (lineX > 0 && lineX + cw > width) {
                    totalH += lineH + mGap;
                    lineX = 0;
                    lineH = 0;
                }
                lineX += cw + mGap;
                lineH = Math.max(lineH, ch);
            }
            totalH += lineH;
            setMeasuredDimension(
                    resolveSize(View.MeasureSpec.getSize(widthMeasureSpec), widthMeasureSpec),
                    resolveSize(totalH + getPaddingTop() + getPaddingBottom(),
                            heightMeasureSpec));
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int width = r - l - getPaddingLeft() - getPaddingRight();
            int x = getPaddingLeft();
            int y = getPaddingTop();
            int lineH = 0;
            final int count = getChildCount();
            for (int i = 0; i < count; i++) {
                View child = getChildAt(i);
                if (child.getVisibility() == GONE) {
                    continue;
                }
                android.view.ViewGroup.MarginLayoutParams lp =
                        (android.view.ViewGroup.MarginLayoutParams) child.getLayoutParams();
                int cw = child.getMeasuredWidth() + lp.leftMargin + lp.rightMargin;
                int ch = child.getMeasuredHeight() + lp.topMargin + lp.bottomMargin;
                if (x > getPaddingLeft() && x + cw > width) {
                    x = getPaddingLeft();
                    y += lineH + mGap;
                    lineH = 0;
                }
                int left = x + lp.leftMargin;
                int top = y + lp.topMargin;
                child.layout(left, top,
                        left + child.getMeasuredWidth(),
                        top + child.getMeasuredHeight());
                x += cw + mGap;
                lineH = Math.max(lineH, ch);
            }
        }
    }

    private Button addChip(LinearLayout content, String text, View.OnClickListener listener) {
        if (mChipRow == null) {
            mChipRow = new ChipFlowLayout(getContext(), dp(4));
            content.addView(mChipRow, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
        }
        Button button = addButton(mChipRow, text, listener);
        button.setMinWidth(dp(90));
        return button;
    }

    private void endChips() {
        mChipRow = null;
    }

    // ------------------------------------------- per-source settings UI

    private void openSourceSettings(MangaSourceManager.LoadedSource entry) {
        mSettingsSource = entry;
        mPrefScreen = null;
        Source source = entry.getSource();
        if (source instanceof ConfigurableSource) {
            try {
                PreferenceManager pm = new PreferenceManager(getContext());
                pm.setSharedPreferencesName("source_" + source.getId());
                pm.setSharedPreferencesMode(Context.MODE_PRIVATE);
                PreferenceScreen screen = pm.createPreferenceScreen(getContext());
                ((ConfigurableSource) source).setupPreferenceScreen(screen);
                mPrefScreen = screen;
            } catch (Throwable t) {
                Log.e(TAG, "setupPreferenceScreen failed: " + entry.getPkgName(), t);
                Toast.makeText(getContext(), "读取扩展设置失败：" + t, Toast.LENGTH_LONG).show();
            }
        }
        switchPage(MangaPage.SOURCE_SETTINGS);
    }

    private void fillSourceSettingsPage(LinearLayout content) {
        if (mSettingsSource == null) {
            addInfo(content, "未选择图源", "");
            return;
        }
        Source source = mSettingsSource.getSource();
        addInfo(content, source.getName() + " · 设置",
                mSettingsSource.getPkgName() + " · v" + mSettingsSource.getVersionName()
                        + " · lang=" + source.getLang() + " · id=" + source.getId());
        LinearLayout nav = addRow(content);
        addButton(nav, "← 返回扩展", v -> switchPage(MangaPage.EXTENSIONS));
        addButton(nav, "浏览该源", v -> openSourceBrowse(mSettingsSource));
        if (mPrefScreen == null) {
            addInfo(content, "无设置选项", "该扩展没有提供可配置选项（ConfigurableSource）。");
            return;
        }
        renderPrefGroup(mPrefScreen, content);
    }

    private void renderPrefGroup(PreferenceGroup group, LinearLayout content) {
        for (int i = 0; i < group.getPreferenceCount(); i++) {
            Preference p = group.getPreference(i);
            String title = p.getTitle() == null ? String.valueOf(p.getKey()) : p.getTitle().toString();
            CharSequence summary = p.getSummary();
            if (p instanceof PreferenceGroup) {
                addInfo(content, title, summary == null ? null : summary.toString());
                renderPrefGroup((PreferenceGroup) p, content);
            } else if (p instanceof TwoStatePreference) {
                TwoStatePreference tp = (TwoStatePreference) p;
                LinearLayout row = addRow(content);
                addPrefTitle(row, title, summary);
                addButton(row, tp.isChecked() ? "开" : "关", v -> {
                    tp.setChecked(!tp.isChecked());
                    refreshPage(MangaPage.SOURCE_SETTINGS);
                });
            } else if (p instanceof ListPreference) {
                ListPreference lp = (ListPreference) p;
                LinearLayout row = addRow(content);
                addPrefTitle(row, title, summary);
                CharSequence entry = lp.getEntry();
                addButton(row, entry == null ? "选择…" : entry.toString(), v -> openOptions(
                        title, lp.getEntries(), lp.getEntryValues(), lp.getValue(),
                        value -> {
                            lp.setValue(value);
                            refreshPage(MangaPage.SOURCE_SETTINGS);
                        },
                        MangaPage.SOURCE_SETTINGS));
            } else if (p instanceof EditTextPreference) {
                EditTextPreference ep = (EditTextPreference) p;
                LinearLayout row = addRow(content);
                addPrefTitle(row, title, summary);
                String text = ep.getText();
                addButton(row, text == null || text.isEmpty() ? "输入…" : text, v -> openText(
                        title, text == null ? "" : text,
                        value -> {
                            ep.setText(value);
                            refreshPage(MangaPage.SOURCE_SETTINGS);
                        },
                        MangaPage.SOURCE_SETTINGS));
            } else {
                addInfo(content, title, summary == null ? null : summary.toString());
            }
        }
    }

    private void addPrefTitle(LinearLayout row, String title, CharSequence summary) {
        TextView tv = new TextView(getContext());
        tv.setText(summary == null || summary.length() == 0 ? title : title + "\n" + summary);
        tv.setTextSize(17f);
        tv.setTextColor(0xFFFFFFFF);
        row.addView(tv, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
    }

    private void openOptions(String title, CharSequence[] labels, CharSequence[] values,
                             String current, Consumer<String> pick, MangaPage returnPage) {
        mOptionTitle = title;
        mOptionLabels = new String[labels == null ? 0 : labels.length];
        mOptionValues = new String[values == null ? 0 : values.length];
        for (int i = 0; i < mOptionLabels.length; i++) {
            mOptionLabels[i] = String.valueOf(labels[i]);
        }
        for (int i = 0; i < mOptionValues.length; i++) {
            mOptionValues[i] = String.valueOf(values[i]);
        }
        mOptionCurrent = current == null ? "" : current;
        mOptionPick = pick;
        mOptionReturn = returnPage;
        switchPage(MangaPage.SOURCE_OPTIONS);
    }

    private void fillSourceOptionsPage(LinearLayout content) {
        addInfo(content, mOptionTitle, "当前：" + mOptionCurrent);
        LinearLayout nav = addRow(content);
        addButton(nav, "← 返回", v -> switchPage(mOptionReturn));
        for (int i = 0; i < mOptionLabels.length && i < mOptionValues.length; i++) {
            final String value = mOptionValues[i];
            LinearLayout row = addRow(content);
            addButton(row, mOptionLabels[i] + (value.equals(mOptionCurrent) ? " ✓" : ""), v -> {
                if (mOptionPick != null) {
                    mOptionPick.accept(value);
                }
                switchPage(mOptionReturn);
            });
        }
    }

    private void openText(String title, String value, Consumer<String> save, MangaPage returnPage) {
        mTextTitle = title;
        mTextValue = value;
        mTextSave = save;
        mTextReturn = returnPage;
        switchPage(MangaPage.SOURCE_TEXT);
    }

    private void fillSourceTextPage(LinearLayout content) {
        addInfo(content, mTextTitle, null);
        LinearLayout nav = addRow(content);
        addButton(nav, "← 返回", v -> switchPage(mTextReturn));
        EditText input = new EditText(getContext());
        input.setText(mTextValue);
        input.setTextColor(0xFFFFFFFF);
        input.setTextSize(17f);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        content.addView(input, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        LinearLayout save = addRow(content);
        addButton(save, "保存", v -> {
            if (mTextSave != null) {
                mTextSave.accept(input.getText().toString());
            }
            switchPage(mTextReturn);
        });
    }

    private void openSourceManga(SManga manga) {
        if (mSourceEntry == null) {
            return;
        }
        mSourceManga = manga;
        mSourceChapters.clear();
        mSourceMangaStatus = "加载详情…";
        switchPage(MangaPage.SOURCE_MANGA);
        MangaSourceRepository.INSTANCE.details(mSourceEntry.getSource(), manga, (update, error) -> {
            if (update == null) {
                mSourceMangaStatus = "详情加载失败：" + error;
            } else {
                mSourceManga = update.getManga();
                mSourceChapters.clear();
                mSourceChapters.addAll(update.getChapters());
                mSourceMangaStatus = mSourceChapters.size() + " 个章节";
            }
            refreshPage(MangaPage.SOURCE_MANGA);
        });
    }

    private void fillSourceMangaPage(LinearLayout content) {
        if (mSourceManga == null || mSourceEntry == null) {
            addInfo(content, "未选择漫画", "");
            return;
        }
        SManga manga = mSourceManga;
        LinearLayout nav = addRow(content);
        addButton(nav, "← 返回浏览", v -> switchPage(MangaPage.SOURCE_BROWSE));
        addButton(nav, "刷新详情", v -> openSourceManga(manga));

        LinearLayout head = addRow(content);
        ImageView cover = new ImageView(getContext());
        cover.setBackgroundColor(0xFF26262E);
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(dp(120), dp(160));
        cp.setMargins(0, dp(4), dp(12), dp(4));
        head.addView(cover, cp);
        MangaSourceRepository.INSTANCE.loadCover(mSourceEntry.getSource(), manga.getThumbnail_url(),
                (bitmap, error) -> {
                    if (bitmap != null) {
                        cover.setImageBitmap(bitmap);
                    }
                });
        LinearLayout meta = new LinearLayout(getContext());
        meta.setOrientation(LinearLayout.VERTICAL);
        head.addView(meta, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView title = new TextView(getContext());
        title.setText(manga.getTitle());
        title.setTextSize(22f);
        title.setTextColor(0xFFFFFFFF);
        meta.addView(title);
        TextView status = new TextView(getContext());
        status.setText(mangaStatusText(manga.getStatus()) + " · " + mSourceMangaStatus);
        status.setTextSize(16f);
        status.setTextColor(0xFFB0B0B8);
        meta.addView(status);

        String author = manga.getAuthor();
        if (author != null && !author.trim().isEmpty()) {
            addInfo(content, "作者（点名字搜索该作者全部作品）", null);
            for (String name : author.split(",")) {
                String trimmed = name.trim();
                if (!trimmed.isEmpty()) {
                    addChip(content, trimmed, v -> searchSourceBy(trimmed));
                }
            }
            endChips();
        }
        String genre = manga.getGenre();
        if (genre != null && !genre.trim().isEmpty()) {
            addInfo(content, "标签（点标签搜索同类作品）", null);
            for (String tag : genre.split(",")) {
                String trimmed = tag.trim();
                if (!trimmed.isEmpty()) {
                    addChip(content, trimmed, v -> searchSourceBy(trimmed));
                }
            }
            endChips();
        }
        addInfo(content, "简介", manga.getDescription());

        LinearLayout actions = addRow(content);
        addButton(actions, "▶ 开始阅读", v -> startSourceReading());
        addButton(actions, "▶▶ 继续阅读", v -> continueSourceReading());
        final String shelfKey = sourceShelfKey();
        boolean onShelf = shelfKey != null && mSettings.isInBookshelf(shelfKey);
        addButton(actions, onShelf ? "★ 已在书架" : "＋ 加入书架", v -> {
            if (shelfKey == null) {
                return;
            }
            if (mSettings.isInBookshelf(shelfKey)) {
                mSettings.removeFromBookshelf(shelfKey);
                Toast.makeText(getContext(), "已移出书架", Toast.LENGTH_SHORT).show();
            } else {
                mSettings.addToBookshelf(shelfKey);
                Toast.makeText(getContext(), "已加入书架", Toast.LENGTH_SHORT).show();
            }
            refreshPage(MangaPage.SOURCE_MANGA);
            refreshShelf();
        });

        addInfo(content, "章节列表", mSourceMangaStatus);
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault());
        for (SChapter chapter : sortedChapters()) {
            LinearLayout row = addRow(content);
            File dir = MangaSourceRepository.INSTANCE.chapterDir(
                    getContext(), mSourceEntry.getSource(), manga, chapter);
            File[] cached = dir.listFiles();
            boolean hasCache = cached != null && cached.length > 0;
            String date = chapter.getDate_upload() > 0
                    ? fmt.format(new Date(chapter.getDate_upload())) : "";
            addButton(row, (hasCache ? "✓ " : "") + chapter.getName()
                    + (date.isEmpty() ? "" : "  ·  " + date), v -> readSourceChapter(chapter, false));
        }
    }

    private String mangaStatusText(int status) {
        switch (status) {
            case 1: return "连载中";
            case 2: return "已完结";
            case 3: return "授权中";
            case 4: return "出版完结";
            case 5: return "已取消";
            case 6: return "休刊中";
            default: return "状态未知";
        }
    }

    /** Reading order: chapter number when the extension provides it, else
     *  upload date, else the source's own order. */
    private List<SChapter> sortedChapters() {
        List<SChapter> list = new ArrayList<>(mSourceChapters);
        list.sort((a, b) -> {
            float na = a.getChapter_number();
            float nb = b.getChapter_number();
            boolean ha = na >= 0;
            boolean hb = nb >= 0;
            if (ha && hb && na != nb) {
                return Float.compare(na, nb);
            }
            if (ha != hb) {
                return ha ? -1 : 1;
            }
            long da = a.getDate_upload();
            long db = b.getDate_upload();
            if (da > 0 && db > 0 && da != db) {
                return Long.compare(da, db);
            }
            return 0;
        });
        return list;
    }

    private String srcProgressKey() {
        return "src:" + mSourceEntry.getSource().getId() + ":" + mSourceManga.getUrl();
    }

    /** Bookshelf key of the manga currently shown, or null when unavailable. */
    @Nullable
    private String sourceShelfKey() {
        if (mSourceEntry == null || mSourceManga == null
                || mSourceManga.getUrl() == null || mSourceManga.getUrl().isEmpty()) {
            return null;
        }
        String title = mSourceManga.getTitle() == null ? "" : mSourceManga.getTitle();
        return SHELF_SRC + mSourceEntry.getSource().getId() + "|" + mSourceManga.getUrl()
                + "|" + title.replace('|', ' ').trim();
    }

    private void startSourceReading() {
        List<SChapter> list = sortedChapters();
        if (list.isEmpty()) {
            Toast.makeText(getContext(), "暂无章节", Toast.LENGTH_SHORT).show();
            return;
        }
        openSourceSession(list, 0, 0, 0f);
    }

    private void continueSourceReading() {
        List<SChapter> list = sortedChapters();
        if (list.isEmpty()) {
            Toast.makeText(getContext(), "暂无章节", Toast.LENGTH_SHORT).show();
            return;
        }
        float[] saved = MangaReaderWidget.readChapterProgress(progressPrefs(), srcProgressKey());
        if (saved == null) {
            Toast.makeText(getContext(), "这部漫画还没有阅读记录", Toast.LENGTH_SHORT).show();
            return;
        }
        int index = Math.max(0, Math.min((int) saved[0], list.size() - 1));
        openSourceSession(list, index, (int) saved[1], saved[2]);
    }

    private void readSourceChapter(SChapter chapter, boolean fromStart) {
        if (mSourceEntry == null || mSourceManga == null) {
            return;
        }
        List<SChapter> list = sortedChapters();
        int index = list.indexOf(chapter);
        if (index < 0) {
            index = 0;
        }
        int page = 0;
        float frac = 0f;
        if (!fromStart) {
            float[] saved = MangaReaderWidget.readChapterProgress(progressPrefs(), srcProgressKey());
            if (saved != null && (int) saved[0] == index) {
                page = (int) saved[1];
                frac = saved[2];
            }
        }
        openSourceSession(list, index, page, frac);
    }

    private void openSourceSession(List<SChapter> chapters, int index, int page, float frac) {
        Context context = getContext();
        if (!(context instanceof VRBrowserActivity)) {
            return;
        }
        MangaChapterSession session = MangaChapterSession.source(context,
                mSourceEntry.getSource(), mSourceManga, chapters, index, page, frac);
        if (index >= 0 && index < session.chapterKeys.size()) {
            noteHistory(HIST_EXT, "src:" + mSourceEntry.getSource().getId() + ":"
                            + mSourceManga.getUrl(),
                    mSourceManga.getTitle(), srcProgressKey(),
                    session.chapterKeys.get(index));
        }
        ((VRBrowserActivity) context).openMangaReaderSession(session);
    }

    private void installApk(File apk) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            Uri uri = FileProvider.getUriForFile(getContext(),
                    getContext().getPackageName() + ".provider", apk);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(getContext(), "无法启动安装：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    // ----------------------------------------------------------- settings

    private void fillSettingsPage(LinearLayout content) {
        // One settings surface only: the stock Wolvic settings dialog hosts the
        // manga tab. This shelf page keeps the very same panel so both entry
        // points render identical controls (no second, divergent editor).
        MangaSettingsPanel panel = new MangaSettingsPanel(getContext());
        panel.setSubPageOpener(this::openMangaSubPage);
        content.addView(panel, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        mSettingsPanel = panel;

        addInfo(content, "存储权限", hasStoragePermission() ? "已授予" : "未授予（书架无法读取）");
        LinearLayout actions = addRow(content);
        addButton(actions, "重新扫描书架", v -> scanLibrary());
        Button permission = addButton(actions, "申请存储权限", v -> {
            mPermissionRequested = false;
            requestStoragePermission();
        });
        permission.setEnabled(!hasStoragePermission());
        addButton(actions, "切换到浏览器", v -> {
            Context context = getContext();
            if (context instanceof VRBrowserActivity) {
                ((VRBrowserActivity) context).onMangaTrayAction("BROWSER");
            }
        });
    }

    /** Routes the manga settings panel's sub-page buttons. */
    private void openMangaSubPage(String key) {
        Context context = getContext();
        if (!(context instanceof VRBrowserActivity)) {
            return;
        }
        VRBrowserActivity activity = (VRBrowserActivity) context;
        switch (key) {
            case "READER":
            case "SOURCES":
            case "DOWNLOADS":
            case "BACKUP":
            case "ADVANCED":
                activity.showMangaSettingsSubPage(key);
                break;
            default:
                activity.onMangaTrayAction(key);
                break;
        }
    }

    // ------------------------------------------------------------- helpers

    private List<EditText> bindConfigFields(LinearLayout content, String[] fields) {
        final List<EditText> inputs = new ArrayList<>();
        for (int i = 0; i < fields.length; i += 2) {
            String key = fields[i];
            String label = fields[i + 1];
            TextView caption = new TextView(getContext());
            caption.setText(label);
            caption.setTextSize(17f);
            caption.setTextColor(0xFFB0B0B8);
            caption.setPadding(0, dp(8), 0, 0);
            content.addView(caption);

            EditText input = new EditText(getContext());
            input.setHint(label);
            input.setTextSize(18f);
            input.setTextColor(0xFFFFFFFF);
            input.setText(mSettings.text(key));
            if (key.toLowerCase(Locale.ROOT).contains("pass")) {
                input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            }
            content.addView(input, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
            inputs.add(input);
        }
        return inputs;
    }

    private void saveConfigFields(String[] fields, List<EditText> inputs) {
        for (int i = 0; i < fields.length; i += 2) {
            int index = i / 2;
            if (index < inputs.size()) {
                mSettings.put(fields[i], inputs.get(index).getText().toString());
            }
        }
        Log.i(TAG, "saved config fields=" + (fields.length / 2));
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void addInfo(LinearLayout content, String title, String body) {
        TextView caption = new TextView(getContext());
        caption.setText(title);
        caption.setTextSize(21f);
        caption.setTextColor(0xFFFFFFFF);
        caption.setPadding(0, dp(8), 0, dp(2));
        content.addView(caption);

        if (body != null && !body.isEmpty()) {
            TextView text = new TextView(getContext());
            text.setText(body);
            text.setTextSize(17f);
            text.setTextColor(0xFFB0B0B8);
            text.setPadding(0, 0, 0, dp(8));
            content.addView(text);
        }
    }

    private LinearLayout addRow(LinearLayout content) {
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        content.addView(row, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        return row;
    }

    /** NextPlayer dark surface: rounded, low-contrast, teal-on-hover. */
    private void applyBrowserButtonStyle(Button button) {
        android.graphics.drawable.GradientDrawable bg =
                new android.graphics.drawable.GradientDrawable();
        bg.setColor(0xFF1A2120);
        bg.setCornerRadius(dp(10));
        bg.setStroke(Math.max(1, dp(1)), 0xFF2F3A38);
        button.setBackground(bg);
        button.setAllCaps(false);
        button.setTextColor(0xFFDDE4E3);
        button.setPadding(dp(16), dp(8), dp(16), dp(8));
        button.setStateListAnimator(null);
    }

    private Button addButton(LinearLayout row, String text, View.OnClickListener listener) {
        Button button = new Button(getContext());
        button.setText(text);
        applyBrowserButtonStyle(button);
        button.setTextSize(16f);
        button.setMinWidth(dp(120));
        button.setMinHeight(dp(52));
        button.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), dp(8), dp(4));
        row.addView(button, lp);
        return button;
    }

    private boolean isMedia(String name) {
        return MangaSettings.hasExtension(name, mSettings.imageExtensions())
                || MangaSettings.hasExtension(name, mSettings.videoExtensions());
    }

    private File findFirstMedia(File dir, String[] images) {
        File[] files = dir.listFiles();
        if (files == null) {
            return null;
        }
        List<File> found = new ArrayList<>();
        for (File file : files) {
            if (file.isFile() && MangaSettings.hasExtension(file.getName(), images)) {
                found.add(file);
            }
        }
        if (found.isEmpty()) {
            return null;
        }
        found.sort((a, b) -> MangaCoverAdapter.naturalCompare(a.getName(), b.getName()));
        return found.get(0);
    }

    private boolean containsMedia(File dir, String[] videos) {
        File[] files = dir.listFiles();
        if (files == null) {
            return false;
        }
        for (File file : files) {
            if (file.isFile() && MangaSettings.hasExtension(file.getName(), videos)) {
                return true;
            }
        }
        return false;
    }

    /** Floating grab bar: see VRBrowserActivity.applyUiMode(). */
    public static class MangaDragBarWidget extends UIWidget {

        private UIWidget mTarget;
        private boolean mAdded;

        public MangaDragBarWidget(Context aContext) {
            super(aContext);
            buildView();
        }

        private void buildView() {
            setBackgroundColor(0x00000000);

            LinearLayout bar = new LinearLayout(getContext());
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setGravity(Gravity.CENTER);
            bar.setBackgroundColor(0xCC2A2A33);

            View grip = new View(getContext());
            grip.setBackgroundColor(0xFFFFFFFF);
            LinearLayout.LayoutParams gripParams = new LinearLayout.LayoutParams(dp(96), dp(6));
            gripParams.setMargins(0, 0, dp(12), 0);
            bar.addView(grip, gripParams);

            TextView label = new TextView(getContext());
            label.setText("拖动移动窗口");
            label.setTextColor(0xFFD0D0DC);
            label.setTextSize(14f);
            bar.addView(label);

            addView(bar, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT));

            bar.setOnTouchListener((view, event) -> {
                if (mTarget == null || mWidgetManager == null) {
                    return true;
                }
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        mWidgetManager.startWidgetMove(mTarget,
                                WidgetManagerDelegate.WIDGET_MOVE_BEHAVIOUR_MANGA);
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        mWidgetManager.finishWidgetMove();
                        return true;
                    default:
                        // The native mover runs in the render loop; no Java deltas.
                        return true;
                }
            });
        }

        @Override
        protected void initializeWidgetPlacement(WidgetPlacement aPlacement) {
            aPlacement.width = dp(320);
            aPlacement.height = dp(30);
            aPlacement.worldWidth = 0.8f;
            aPlacement.anchorX = 0.5f;
            aPlacement.anchorY = 0.5f;
            aPlacement.parentAnchorX = 0.5f;
            aPlacement.parentAnchorY = 0.5f;
            aPlacement.parentHandle = -1;
            aPlacement.translationX = 0f;
            aPlacement.translationY = 0f;
            aPlacement.translationZ = 0f;
            aPlacement.cylinder = false;
            aPlacement.visible = false;
        }

        /** Re-parent under the given manga surface and place the bar just below
         *  that surface's bottom edge, in the gap above the tray. */
        public void attachTo(UIWidget target) {
            if (target == null) {
                detach();
                return;
            }
            mTarget = target;
            WidgetPlacement t = target.getPlacement();
            WidgetPlacement p = getPlacement();
            float targetWorldHeight = t.worldWidth
                    * ((float) t.height / (float) Math.max(1, t.width)) * 360.0f;
            float barWorldHeight = p.worldWidth
                    * ((float) p.height / (float) Math.max(1, p.width)) * 360.0f;

            p.parentHandle = target.getHandle();
            p.parentAnchorX = 0.5f;
            p.parentAnchorY = 0.5f;
            p.translationX = 0f;
            p.translationY = -(targetWorldHeight * 0.5f) - (barWorldHeight * 0.5f) - 6f;
            p.translationZ = 0f;
            p.visible = true;

            if (!mAdded) {
                mAdded = true;
                mWidgetManager.addWidget(this);
            } else {
                mWidgetManager.updateWidget(this);
            }
        }

        /** Keeps the floating bar at a fixed world position and size when
         *  a canvas zoom grows the parent manga surface upwards. */
        public void onMangaParentResized(float deltaParentY, float deltaParentZ) {
            if (mTarget == null) {
                return;
            }
            WidgetPlacement p = getPlacement();
            p.translationY -= deltaParentY;
            p.translationZ -= deltaParentZ;
            p.parentAnchorX = 0.5f;
            p.parentAnchorY = 0.5f;
            // Pin the original quad: the control bar / grab bar must never
            // scale together with the manga canvas.
            p.worldWidth = 0.8f;
            p.width = dp(320);
            p.height = dp(30);
            if (mAdded && mWidgetManager != null) {
                mWidgetManager.updateWidget(this);
            }
        }

        public void detach() {
            mTarget = null;
            WidgetPlacement p = getPlacement();
            p.visible = false;
            p.parentHandle = -1;
            if (mAdded && mWidgetManager != null) {
                mWidgetManager.updateWidget(this);
            }
        }

        private int dp(int value) {
            return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
        }
    }

}
