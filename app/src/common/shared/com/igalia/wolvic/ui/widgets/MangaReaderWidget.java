/* -*- Mode: Java; c-basic-offset: 4; tab-width: 4; indent-tabs-mode: nil; -*-
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package com.igalia.wolvic.ui.widgets;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.LruCache;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AlphaAnimation;
import android.view.animation.Animation;
import android.view.animation.TranslateAnimation;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;

import com.igalia.wolvic.R;
import com.igalia.wolvic.VRBrowserActivity;
import com.igalia.wolvic.browser.SettingsStore;
import com.igalia.wolvic.manga.MangaChapterSession;
import com.igalia.wolvic.manga.Manga3DConverter;
import com.igalia.wolvic.manga.Manga3DCutout;
import com.igalia.wolvic.manga.Manga3DDepth;
import com.igalia.wolvic.manga.Manga3DSpatial;
import com.igalia.wolvic.manga.MangaReadingState;
import com.igalia.wolvic.manga.MangaSettings;
import com.igalia.wolvic.manga.MangaImageDecoder;
import com.igalia.wolvic.manga.MangaPanelScale;
import com.igalia.wolvic.manga.RemoteManga;
import com.igalia.wolvic.manga.RemoteChapterLoader;
import com.igalia.wolvic.manga.SourceVideo;
import com.igalia.wolvic.manga.browser.MangaQuickSheet;
import com.igalia.wolvic.manga.PrefetchVideoDataSource;
import com.igalia.wolvic.ui.adapters.MangaCoverAdapter;

import java.io.File;
import java.io.FileFilter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Independent floating reader window. It deliberately has no control bar: all
 * persistent controls are the original Wolvic tray buttons. Every manga setting
 * from the native SettingsWidget is consumed here (direction, scale, brightness,
 * crop, zoom, tap zones, volume keys, auto page advance, preload, transitions,
 * progress and video policy).
 */
public class MangaReaderWidget extends UIWidget implements TextureView.SurfaceTextureListener {

    private static final String TAG = "MangaReader";
    /** Android's hardware accelerated RecordingCanvas hard-refuses to draw a
     *  single Bitmap above ~100 MB: throwIfCannotDraw() kills the process with
     *  "Canvas: trying to draw too large(NNN bytes) bitmap". Measured on this
     *  device: a 7008x4672 page is 130,965,504 bytes and crashes instantly.
     *  Keep a wide margin. This is a DRAW limit, not a decode limit - pages
     *  above it are decoded at 1:1 into tiles, so no detail is lost. */
    private static final long SINGLE_BITMAP_LIMIT = 72L * 1024 * 1024;
    /** Each region tile must also stay far below the draw limit. */
    private static final long TILE_BYTES_LIMIT = 40L * 1024 * 1024;
    /** Above this size, holding every 1:1 tile at once would exhaust memory;
     *  fall back to a sampled single bitmap so the page still opens. */
    private static final long MAX_TILED_BYTES = 400L * 1024 * 1024;
    private static final int MAX_TILES = 8;
    /** Layer oversampling used while stereo is on. The composition layer is cut
     *  in half per eye, so a footprint-matched texture would leave each eye with
     *  half the pixels 2D gets; doubling it restores a 1:1 blit. */
    private static final float STEREO_TEXTURE_MULT = 2.0f;

    private MangaSettings mSettings;
    private FrameLayout mRootView;
    private FrameLayout mStage;
    private LinearLayout mGotoDialog;
    private ImageView mPageImage;
    private TextureView mVideoTexture;
    private TextView mPageCounter;
    private TextView mHint;
    private View mBrightnessOverlay;
    /** Centered loading overlay: progress bar + speed, shown for every manga
     *  page / video while its bytes are still downloading. */
    private LinearLayout mLoadingOverlay;
    private TextView mLoadingLabel;
    private android.widget.ProgressBar mLoadingBar;
    private TextView mLoadingSpeed;
    private volatile long mLoadBytesDone;
    private volatile long mLoadBytesTotal;
    private volatile long mLoadBytesStartMs;
    /** Delayed show of the page-decode loading overlay, so a fast cache-hit
     *  decode never flashes it. Cancelled as soon as the bitmap lands. */
    private volatile boolean mDecodePending = false;
    private final Runnable mShowDecodeLoading = () -> {
        if (mDecodePending) {
            showLoading("正在加载图片…", -1, -1, -1, -1);
        }
    };
    private EditText mGotoInput;

    private final List<File> mPages = new ArrayList<>();
    /** Real page count reported by the downloader (its cached page-list size),
     *  independent of how many pages have landed on disk yet. -1 = unknown
     *  (local folders / plain directories), in which case mPages.size() is the
     *  truth. Used for the page counter denominator and chapter boundaries so
     *  a partially-downloaded chapter never looks like it ended early. */
    private int mPageTotal = -1;
    /** Last page asked for explicit on-demand download, to throttle retries. */
    private int mSingleFetchPage = -1;
    private long mSingleFetchAt;
    /** Prefetch requests currently in flight (page indexes). */
    private final java.util.Set<Integer> mPrefetchInFlight = new java.util.HashSet<>();
    /** Capacity-based prefetch can ask for dozens of pages at once (a 2 GB
     *  budget at 3 MB/page = ~600). Every request spawns its own download
     *  thread, so they are queued and run a few at a time instead of all at
     *  once. Deep links stay fast because the bulk downloader is separate. */
    private static final int FETCH_INFLIGHT_MAX = 3;
    private final java.util.LinkedHashSet<Integer> mFetchQueue = new java.util.LinkedHashSet<>();
    private int mFetchActive;
    private boolean mPumpingFetch;
    /** Throttles page-list refreshes triggered by "next" at the last page. */
    private long mLastListRefreshRequest;
    /** A next-page request that arrived while the target page was still
     *  downloading. Re-issued automatically once that page lands. */
    private int mPendingTargetPage = -1;
    /** Set when the chapter was entered "at its end" (previous-chapter turn).
     *  Resolved to the real last page once the page count is known. */
    private boolean mOpenAtChapterEnd;
    /** Retries spent on pulling the "chapter end" page on demand. */
    private int mEndPageRetries;
    /** Page number the caller asked to open this chapter at ("继续阅读第 N 张"),
     *  pulled on demand when that page is not on disk yet - otherwise setFolder
     *  clamps to the few pages that exist and the reader opens at page 3. */
    private int mRequestedPage = -1;
    /** When the current page decode started (mDecodePending timeout guard):
     *  a cancelled PageLoad used to leave the flag set forever, which then
     *  suppressed the download overlay -> black screen with no info at all. */
    private long mDecodeSince;
    private File mFolder;
    private int mIndex;
    private List<File> mChapterDirs;
    private List<String> mChapterKeys;
    private List<String> mChapterIds;
    /** Chapter the session was opened at, to detect 换章 on exit. */
    private int mEntryChapterIndex = -1;
    private int mChapterIndex;
    private String mChapterProgressKey;
    private MangaChapterSession.ChapterProvider mChapterProvider;
    /** Non-null for SMB/115 online sessions; enables streaming video markers. */
    private RemoteManga mRemoteManga;
    private boolean mLoadingChapter;
    private boolean mChapterLoading;
    /** Bumped on every new chapter session. Async chapter downloads from an
     *  OLD session must never load their folder into the NEW manga - that was
     *  the "after switching manga it still shows the previous one" bug. */
    private volatile int mChapterSession;
    /** Chapter downloads can fail without invoking their callback; never let
     *  the "loading" flag block chapter crossing forever. */
    private volatile long mChapterLoadingSince;
    private float mPendingStripFrac;
    private int[] mAnchorCache;
    private int mAnchorCacheSize = -1;
    private boolean mAnchorCacheDouble;
    private final Runnable mChapterSaveTick = this::saveChapterProgress;
    private volatile int mLoadGeneration;
    private Bitmap mCurrent;

    // ------------------------------------------------------ 2D→3D stereo
    /** 3D mode switch (设置 → 漫画 → 2D 转 3D). */
    private boolean m3dEnabled;
    /** 0 = fast depth (392 px), 1 = fine depth (518 px). */
    private int m3dMode;
    /** Peak parallax as a fraction of the page width. */
    private float m3dStrength;
    /** Depth that sits exactly on the screen plane. */
    private float m3dConvergence = Manga3DConverter.CONVERGENCE;

    /** The reference player's "system normal sharpening" preset. */
    private static final float STEREO_SHARPNESS = 0.2f;

    /** Head pose the spatial pair on screen was built for; null when idle. */
    private float[] m3dPose;
    /** Calibration eye distance (panel widths) the spatial surface was built
     *  with, and the page it belongs to. Fixed per page: that is what makes
     *  leaning in change the picture instead of the picture following the head. */
    private volatile float m3dRefZ;
    private volatile int m3dRefPage = -1;
    private boolean m3dTracking;
    private final Runnable m3dPoseTick = this::tickSpatialPose;
    /** Pages ahead converted in the background, independent from 2D preload. */
    private int m3dPreload;
    /** Per page {left, right} eye images, keyed by page index. */
    private android.util.LruCache<Integer, Bitmap[]> m3dCache;
    /** Depth maps, keyed by {@code index * 4 + mode}.
     *
     *  <p>A depth estimate costs a full ONNX run (1-2 s) while the warp that
     *  turns it into eye images costs tens of milliseconds. Remembering the
     *  depth lets a parallax change be re-warped immediately instead of
     *  re-running the model - which is why the strength buttons used to look
     *  like they did nothing: the new value only showed up after a re-inference
     *  the user had already stopped waiting for. */
    private final android.util.LruCache<Integer, Manga3DDepth.Depth> m3dDepthCache =
            new android.util.LruCache<>(3);
    private java.util.concurrent.ExecutorService m3dExecutor;
    private final java.util.Set<Integer> m3dPending = new java.util.HashSet<>();
    /** Bumped whenever the current page changes so stale conversions are dropped. */
    private volatile int m3dToken;
    /** True while the widget's composition layer is split per eye. */
    private boolean mStereoLayerOn;
    /** True while a dialog forced the page back to 2D; stereo resumes on close. */
    private boolean mStereoPaused;
    /** Eye images currently on screen (null = plain 2D). */
    private Bitmap[] m3dEyes;
    /** True while dispatchDraw paints two half-width passes. */
    private boolean mStereoDraw;
    /** Which eye the current dispatchDraw pass is painting. */
    private int mStereoEye;
    private final Paint m3dPaint = new Paint(Paint.FILTER_BITMAP_FLAG
            | Paint.DITHER_FLAG);
    /** Logged once so a missing model does not spam the reader log. */
    private boolean m3dWarned;
    private boolean mStereoGeomLogged;
    private int m3dDumps;
    /** Number of cut-out masks written to disk, for diagnosing a bad cut. */
    private int m3dMaskDumps;
    /** Direct parent of the page ImageView: the stereo pass paints right above
     *  it, because readerRoot's opaque background is a child that would
     *  otherwise cover anything drawn on the widget canvas itself. */
    private View mPageStage;
    /** Draws the current eye image; a real child so it lands in the right
     *  z-order instead of being hidden behind readerRoot's background. */
    private View mStereoView;
    private boolean mWidgetDumped;
    /** Throttles the continuous-mode stereo refresh to once per ~8 frames. */
    private long mLastStrip3dAt;

    private volatile boolean mDestroyed;
    private boolean mVideoCompleted;

    private MediaPlayer mMediaPlayer;
    /** Media3/ExoPlayer engine for SMB/115 online video. Local files keep using
     *  MediaPlayer; remote media is handed to ExoPlayer, which owns network
     *  buffering, seeking and decoding (no extra native .so). */
    private androidx.media3.exoplayer.ExoPlayer mExoPlayer;
    private androidx.media3.common.Player.Listener mExoListener;
    private Surface mVideoSurface;
    private SurfaceTexture mVideoSurfaceTexture;
    /** Streaming source for a remote video; closed when playback stops. */
    private android.media.MediaDataSource mVideoDataSource;
    /** Downloads a remote video to a local file for smooth playback (plan A). */
    private com.igalia.wolvic.manga.VideoFileCache mVideoFileCache;

    private boolean mVideoPrepared;
    /** Set when MediaPlayer reports an unrecoverable error, so the后台 cache
     *  downloader's onProgress cannot re-show the buffering overlay afterwards. */
    private volatile boolean mVideoPlayFailed;
    /** VR surfaces often miss the first decoded frame; a one-shot tiny seek
     *  after start forces a keyframe (= visible picture). Automatic version of
     *  the user's stick-nudge workaround. */
    private boolean mVideoKickstartDone;
    /** Resume-from-saved-position is applied once per ExoPlayer session. */
    private boolean mExoResumeApplied;
    /** VR widget compositing pulls the view tree into the VR surface ONLY on
     *  invalidate(). TextureView video frames arrive via a separate BufferQueue
     *  and do NOT invalidate the view, so without an explicit bridge the VR
     *  surface freezes on a black frame while the decoder runs fine. We throttle
     *  onSurfaceTextureUpdated() -> postInvalidate() to ~30 fps. */
    private long mLastVideoFramePushMs = 0L;
    private static final long VIDEO_FRAME_PUSH_INTERVAL_MS = 33L;
    private long mLastChapterListRefreshMs = 0L;
    private File mVideoPage;
    private File mPendingVideoPage;
    private boolean mVideoPaused;
    private final android.graphics.RectF mVideoRect = new android.graphics.RectF();
    private final Rect mVideoStageOffset = new Rect();
    private boolean mVideoPointerInWidget;
    private float mVideoPointerX = -1f;
    private float mVideoPointerY = -1f;
    private String mLastVideoTransformLog;

    // Hover controls overlay the visible video bottom, in stage coordinates.
    private LinearLayout mVideoBar;
    private Button mVideoPlayButton;
    private Button mVideoFitButton;
    private TextView mVideoZoomText;
    private TextView mVideoTime;
    private SeekBar mVideoSeek;
    private int mVideoFitMode = 0;
    private float mVideoZoom = 1.0f;
    private int mVideoWidth = 0;
    private int mVideoHeight = 0;
    private boolean mVideoSeekDragging = false;
    // A seek (from stick or buttons) is asynchronous. While it is in flight,
    // getCurrentPosition() still returns the OLD position; without a lock the
    // 400ms tick pulls the UI progress bar straight back and the fast-forward
    // appears to fail. Hold the target position until seek completion.
    private volatile boolean mVideoSeeking = false;
    private volatile int mVideoSeekTargetMs = 0;
    private volatile int mVideoSeekGeneration = 0;
    /** For cached remote videos: first seek to a point ~2 s BEFORE the target
     *  so the decoder has decoded a keyframe, then seek to the exact target.
     *  The old "+2 s kick after target" often landed in a region that had not
     *  been downloaded yet and produced a black frame / wrong progress. */
    private volatile boolean mVideoSeekWaitingFinal = false;
    private static final int SEEK_TOLERANCE_MS = 300;
    private static final long SEEK_MAX_WAIT_MS = 30000L;
    private static final int VIDEO_SEEK_PREROLL_MS = 2000;
    private volatile long mVideoSeekStartedAt = 0L;
    /** Releases the lock ONLY once the decoder has actually reached the target
     *  (or after a hard timeout). A plain 1500ms timer used to drop the lock
     *  while a slow/remote seek was still in flight, so the 400ms tick read the
     *  stale getCurrentPosition() and snapped the bar back = "fast-forward
     *  failed". */
    private final Runnable mClearVideoSeekLock = new Runnable() {
        @Override
        public void run() {
            if (!mVideoSeeking) return;
            boolean reached = hasVideoEngine()
                    && Math.abs(videoPositionMs() - mVideoSeekTargetMs) <= SEEK_TOLERANCE_MS;
            long waited = android.os.SystemClock.uptimeMillis() - mVideoSeekStartedAt;
            if (reached || waited > SEEK_MAX_WAIT_MS) {
                mVideoSeeking = false;
            } else {
                mMainHandler.postDelayed(this, 150L);
            }
        }
    };
    // The video bar hides on a delay so the pointer can travel into it (and
    // actually reach the seek bar) instead of vanishing on a brief glance.
    private static final long VIDEO_BAR_HIDE_DELAY_MS = 1000L;
    private final Runnable mHideVideoBarRunnable = () -> showVideoBar(false);
    // Progress geometry stays fixed when hover controls appear.
    private FrameLayout mVideoProgressTrack;
    private View mVideoProgressFill;
    private final Runnable mVideoTick = this::updateVideoProgress;

    private final Matrix mMatrix = new Matrix();
    private float mZoom = 1.0f;
    /** Width of the bitmap actually handed to the ImageView divided by the
     *  page's intrinsic width. 1 = the decoded page; <1 = a prefiltered copy
     *  drawn at nearly 1:1 device pixels. */
    private float mShownK = 1.0f;
    private float mPrescaleWanted = 1.0f;
    private final Runnable mPrescaleTask = this::prescalePageNow;
    /** Pan offset of a zoomed image, in view pixels. Lets the user inspect
     *  the edges instead of only the centre of an enlarged page. */
    private float mPanX = 0.0f;
    private float mPanY = 0.0f;
    /** Last VR pointer position inside the picture panel. */
    private float mPointerX = -1f;
    private float mPointerY = -1f;
    private float mScrollY = 0.0f;
    private GestureDetector mGestureDetector;
    private LruCache<String, Bitmap> mCache;
    private final Map<String, PageLoad> mPendingPages = new HashMap<>();
    private final Set<String> mWindowKeys = new HashSet<>();
    private String mRequestedPageKey;

    // Continuous mode: five live pages [index-2 .. index+2] held as strong
    // references (an LruCache would evict them mid-scroll and break the seam).
    private MangaStripView mStripView;
    private View mReaderDragBar;
    private final Bitmap[] mStripSegments = new Bitmap[5];
    private float mStripOffset = 0.0f;
    private float mStripScale = 1.0f;
    private float mStripLastZoom = 1.0f;
    private int mStripGeneration;
    private long mLastStripRetry;
    private float mLastStripViewWidth = -1f;
    private int mLastStripSourceWidth = 0;

    private final ThreadPoolExecutor mExecutor = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), runnable -> {
                Thread thread = new Thread(runnable, "manga-decode");
                thread.setDaemon(true);
                return thread;
            });
    private final ThreadPoolExecutor mPreloadExecutor = new ThreadPoolExecutor(
            3, 3, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), runnable -> {
                Thread thread = new Thread(() -> {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                    runnable.run();
                }, "manga-page-window");
                thread.setDaemon(true);
                return thread;
            });
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    /** Posted 900 ms after a page change to start decoding the neighbours. */
    private Runnable mNeighbourPreload;
    private final Runnable mAutoTick = this::onAutoTick;
    private final Runnable mHideHint = () -> {
        if (mHint != null) {
            mHint.setVisibility(GONE);
        }
    };

    // Joystick / controller support -------------------------------------------
    private boolean mDoublePage = false;
    private boolean mResizeModifier = false;   // a controller side button is held
    private float mAxisX = 0f;
    private float mAxisY = 0f;
    private float mScrollAccumX = 0f;
    private float mScrollAccumY = 0f;
    private final Runnable mScrollDecay = () -> {
        mScrollAccumX = 0f;
        mScrollAccumY = 0f;
    };
    private boolean mJoyActive = false;
    private boolean mJoyPageCooldown = false;
    private float mUserScale = 1.0f;           // single/double page + video
    private float mContinuousScale = 1.0f;     // independent continuous-mode zoom
    /** Paging from the thumbstick is suspended while a zoom gesture is in
     *  progress (and briefly afterwards), so a resize never flips pages. */
    private long mZoomGestureUntil = 0L;
    /** True when the current page is drawn as a stack of decoded tiles. */
    private boolean mTiledPage = false;
    /** Native dimensions of the current page, even when it is tiled. */
    private int mDisplayWidth = 0;
    private int mDisplayHeight = 0;
    /** Coalesces the per-frame canvas resize requests from a held thumbstick.
     *  Rebuilding the widget's SurfaceTexture on every frame is what made
     *  zooming crawl and flicker. */
    private boolean mScaleUpdatePending = false;
    private final Runnable mScaleUpdate = () -> {
        try {
            applyUserScale();
        } finally {
            // Never leave the flag stuck: a removed callback used to make all
            // later zoom requests no-ops until the reader was re-opened.
            mScaleUpdatePending = false;
        }
    };
    private long mLastZoomHint = 0L;
    private final Runnable mJoyTick = this::joyTick;

    public MangaReaderWidget(Context aContext) {
        super(aContext);
        initialize();
    }

    private void initialize() {
        mSettings = MangaSettings.get(getContext());
        // The settings page only stores the value (see MangaSettings.put).
        // Without this hook a mode switch there did nothing to a page already
        // on screen, so "3D static" and "spatial" looked identical until the
        // reader was reopened.
        MangaSettings.setChangeListener(key -> {
            if (MangaSettings.READER_3D_ENABLED.equals(key)
                    || MangaSettings.READER_3D_MODE.equals(key)
                    || MangaSettings.READER_3D_STRENGTH.equals(key)) {
                on3dPrefsChanged();
            }
        });
        // Parallel decode threads for the preload window are user-tunable.
        // More threads = flipped-to pages are already decoded (less black
        // screen) at the cost of more memory; 1 = serial / lowest memory.
        int preloadThreads = Math.max(1, Math.min(4,
                mSettings.integer(MangaSettings.READER_PRELOAD_THREADS)));
        mPreloadExecutor.setCorePoolSize(preloadThreads);
        mPreloadExecutor.setMaximumPoolSize(preloadThreads);
        // Canvas size is persistent across pages and restarts; image zoom is not.
        mUserScale = clamp(mSettings.getFloat(MangaSettings.READER_CANVAS_SCALE, 1.0f),
                0.4f, 3.0f);
        mContinuousScale = clamp(
                mSettings.getFloat(MangaSettings.READER_CONTINUOUS_SCALE, 1.0f),
                0.4f, 3.0f);
        mDoublePage = mSettings.bool(MangaSettings.READER_DOUBLE_PAGE);
        setIsHardwareAccelerationEnabled(mSettings.bool(MangaSettings.ADV_HW_ACCEL));
        LayoutInflater.from(getContext()).inflate(R.layout.manga_reader, this, true);

        mRootView = findViewById(R.id.readerRoot);
        mStage = findViewById(R.id.pageStage);
        mGotoDialog = findViewById(R.id.gotoDialog);
        mPageImage = findViewById(R.id.pageImage);
        mPageStage = findViewById(R.id.pageStage);
        if (mPageStage instanceof ViewGroup) {
            // Sits directly above the page ImageView, so it covers the backdrop
            // but stays under the overlays (counter, panels, drag bar).
            mStereoView = new StereoLayerView(getContext());
            mStereoView.setVisibility(View.GONE);
            ((ViewGroup) mPageStage).addView(mStereoView, 1,
                    new FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT));
        }
        mVideoTexture = findViewById(R.id.videoTexture);
        mPageCounter = findViewById(R.id.pageCounter);
        mHint = findViewById(R.id.readerHint);
        mBrightnessOverlay = findViewById(R.id.brightnessOverlay);
        mLoadingOverlay = findViewById(R.id.loadingOverlay);
        mLoadingLabel = findViewById(R.id.loadingLabel);
        mLoadingBar = findViewById(R.id.loadingBar);
        mLoadingSpeed = findViewById(R.id.loadingSpeed);
        mGotoInput = findViewById(R.id.gotoInput);
        mStripView = findViewById(R.id.stripView);
        mReaderDragBar = findViewById(R.id.readerDragBar);

        mPageImage.setScaleType(ImageView.ScaleType.MATRIX);
        mPageImage.addOnLayoutChangeListener(
                (v, l, t, r, b, ol, ot, or_, ob) -> {
                    applyImageTransform();
                    if (isVideoPage()) {
                        applyVideoTransform();
                    }
                });
        if (mStripView != null) {
            mStripView.addOnLayoutChangeListener(
                    (v, l, t, r, b, ol, ot, or_, ob) -> updateStripTransform());
        }
        setupReaderDrag();
        mVideoTexture.setOpaque(false);
        mVideoTexture.setSurfaceTextureListener(this);
        mVideoTexture.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or_, ob) -> {
            if (isVideoPage()) {
                applyVideoTransform();
            }
        });
        // Each video opens fully fitted; only explicit controls write preferences.
        mVideoFitMode = 0;
        mVideoZoom = 1.0f;
        setupVideoBar();
        setupVideoProgressTrack();

        // In-memory bitmap LRU is a slice of the single image-cache budget, so
        // users only manage one "image cache" setting. Cap at 384 MB RAM to
        // stay safe on 4 GB headsets even if the disk cap is set to 4 GB.
        int cacheKb = Math.min(384, Math.max(64,
                mSettings.integer(MangaSettings.IMAGE_CACHE_MB) / 2)) * 1024;
        File diskCacheBase = getContext().getExternalCacheDir();
        if (diskCacheBase == null) {
            diskCacheBase = getContext().getCacheDir();
        }
        MangaImageDecoder.setDiskCacheDir(new File(diskCacheBase, "avif-cache"));
        mCache = new LruCache<String, Bitmap>(cacheKb) {
            @Override
            protected int sizeOf(String key, Bitmap value) {
                return Math.max(1, value.getByteCount() / 1024);
            }
        };

        // 2D→3D: its own single-threaded worker and its own small cache, so a
        // slow depth inference can never delay a page decode (the user asked
        // for the 3D prefetch to stay independent from the 2D one).
        reload3dSettings();
        // 96 MB is roughly five converted pages at the 1024 px cap: enough for
        // continuous mode's five slots plus a few single-page revisits.
        m3dCache = new LruCache<Integer, Bitmap[]>(96 * 1024) {
            @Override
            protected int sizeOf(Integer key, Bitmap[] value) {
                int kb = 0;
                if (value != null) {
                    for (Bitmap b : value) {
                        if (b != null && !b.isRecycled()) {
                            kb += b.getByteCount() / 1024;
                        }
                    }
                }
                return Math.max(1, kb);
            }

            @Override
            protected void entryRemoved(boolean evicted, Integer key,
                                        Bitmap[] oldValue, Bitmap[] newValue) {
                if (evicted && oldValue != null && oldValue != m3dEyes) {
                    for (Bitmap b : oldValue) {
                        if (b != null && !b.isRecycled()) {
                            b.recycle();
                        }
                    }
                }
            }
        };
        m3dExecutor = new ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), r -> {
                    Thread t = new Thread(r, "Manga3D");
                    t.setPriority(Thread.NORM_PRIORITY - 1);
                    return t;
                });
        if (m3dEnabled) {
            m3dExecutor.execute(() -> Manga3DDepth.prepare(getContext()));
        }

        mGestureDetector = new GestureDetector(getContext(), new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                // Remember where the VR pointer is on the picture. Used as the
                // anchor for pointer-centred zoom and as the drag start.
                mPointerX = e.getX();
                mPointerY = e.getY();
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                handleTap(e.getX());
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                if (mSettings.bool(MangaSettings.READER_DOUBLE_TAP_ZOOM)) {
                    boolean wasZoomed = mZoom > 1.01f;
                    zoomByAt(wasZoomed ? 1.0f / mZoom : 2.0f, e.getX(), e.getY());
                    showHint(!wasZoomed ? "已放大 2×" : "已还原缩放");
                }
                return true;
            }

            @Override
            public boolean onScroll(MotionEvent e1, MotionEvent e2, float distanceX, float distanceY) {
                // Pointer + trigger drag on a ZOOMED image pans the picture,
                // just like dragging a photo on a phone. Clamped in
                // applyImageTransform() so no empty area can be exposed.
                if (mZoom > 1.01f && !mTiledPage) {
                    // Continuous mode now supports pan too (fill-width strip
                    // carries mPanX/mPanY) so pointer+trigger can drag a zoomed
                    // page. Single/double-page path is unchanged.
                    mPanX -= distanceX;
                    mPanY -= distanceY;
                    applyImageTransform();
                    return true;
                }
                if (isContinuous() && mZoom <= 1.01f) {
                    scrollContinuous(-distanceY);
                    return true;
                }
                if (mSettings.integer(MangaSettings.READER_DIRECTION) == 2 && mZoom <= 1.01f) {
                    mScrollY -= distanceY;
                    applyImageTransform();
                    return true;
                }
                return false;
            }
        });
        mStage.setOnTouchListener((view, event) -> mGestureDetector.onTouchEvent(event));
        mStage.setOnGenericMotionListener((view, event) -> onJoyMotion(event));

        setFocusableInTouchMode(true);
        setOnKeyListener((view, keyCode, event) -> {
            // Holding a controller side button (grip / shoulder / thumbstick press)
            // switches the joystick into window-resize mode.
            if (isResizeKey(keyCode)) {
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    mResizeModifier = true;
                    startJoyTick();
                } else if (event.getAction() == KeyEvent.ACTION_UP) {
                    mResizeModifier = false;
                    stopJoyTick();
                }
                return true;
            }
            if (event.getAction() != KeyEvent.ACTION_DOWN) {
                return false;
            }
            // DPAD fallback for paging (works even if the joystick axis isn't forwarded).
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                pageDelta(-1);
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                pageDelta(1);
                return true;
            }
            if (mSettings.bool(MangaSettings.READER_VOLUME_KEYS)) {
                if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                    pageDelta(-1);
                    return true;
                }
                if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                    pageDelta(1);
                    return true;
                }
            }
            return false;
        });

        Button confirm = findViewById(R.id.gotoConfirm);
        Button cancel = findViewById(R.id.gotoCancel);
        confirm.setOnClickListener(v -> confirmGoto());
        cancel.setOnClickListener(v -> hideGotoDialog());

        applyDisplaySettings();
        // Restore the persisted canvas/window size once the widget is live.
        if (mUserScale != 1.0f || mContinuousScale != 1.0f) {
            post(this::applyUserScale);
        }
    }

    /** Legacy in-widget grab bar. The floating MangaDragBarWidget now owns the
     *  handle, so this stays as a no-op when the layout no longer defines it. */
    private void setupReaderDrag() {
        if (mReaderDragBar == null) {
            return;
        }
        mReaderDragBar.setOnTouchListener((view, event) -> {
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    if (mWidgetManager != null) {
                        mWidgetManager.startWidgetMove(this,
                                WidgetManagerDelegate.WIDGET_MOVE_BEHAVIOUR_MANGA);
                    }
                    return true;
                case MotionEvent.ACTION_MOVE:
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

    @Override
    protected void initializeWidgetPlacement(WidgetPlacement aPlacement) {
        Context context = getContext();
        int windowWidth = SettingsStore.getInstance(context).getWindowWidth();
        int windowHeight = SettingsStore.getInstance(context).getWindowHeight();
        int netWidth = (int) (windowWidth * 0.78f);
        aPlacement.width = netWidth + mBorderWidth * 2;
        // This runs from the UIWidget constructor, before initialize() has set
        // mSettings, so read the preferences through a temporary instance.
        MangaSettings initSettings = MangaSettings.get(context);
        if (initSettings.integer(MangaSettings.READER_DIRECTION) == 2) {
            float aspect = MangaSettings.aspectRatio(clampAspect(
                    initSettings.integer(MangaSettings.READER_CONTINUOUS_ASPECT)));
            aPlacement.height = Math.round(netWidth / aspect) + mBorderWidth * 2;
        } else {
            aPlacement.height = (int) (windowHeight * 0.82f) + mBorderWidth * 2;
        }
        // 0.73 rather than the 0.60 this started at: measured from screenshots
        // taken from the same headset at the same distance, the reference
        // player's panel covers 767 px of the eye buffer where this covered
        // 629. The panel is the whole budget for detail - a page rendered into
        // fewer pixels is softer whatever the texture holds.
        aPlacement.worldWidth = WidgetPlacement.floatDimension(context, R.dimen.window_world_width)
                * (float) windowWidth / (float) SettingsStore.WINDOW_WIDTH_DEFAULT * 0.73f;
        // Anchor the reader by its BOTTOM so it always sits a fixed gap above the
        // control bar (tray_world_y), instead of being vertically centered (which
        // pushed the bottom of the tall image below the tray and got it covered).
        float readerWorldHeight = aPlacement.worldWidth
                * ((float) aPlacement.height / (float) aPlacement.width) * 360.0f;
        float trayY = WidgetPlacement.unitFromMeters(context, R.dimen.tray_world_y);
        aPlacement.translationY = (trayY + 60.0f) + readerWorldHeight * 0.5f;
        // A truly separate floating surface, closer to the viewer than the shelf.
        aPlacement.translationZ = WidgetPlacement.getWindowWorldZMeters(context) + 220.0f;
        aPlacement.anchorX = 0.5f;
        aPlacement.anchorY = 0.5f;
        aPlacement.parentHandle = -1;
        aPlacement.cylinder = false;
        aPlacement.visible = false;
        // The panel stays a composition layer: an in-scene quad has to rebuild
        // its mip chain on every produced frame, which costs a full copy plus
        // glGenerateMipmap per frame and shows up as stutter and blur.
        aPlacement.layer = true;
        aPlacement.mipmap = false;
        // A layer samples an external OES texture that cannot carry mipmaps, so
        // the panel is only steady when the texture matches the pixels it
        // covers on screen. MangaPanelScale derives that footprint from the
        // panel's own world width and distance.
        aPlacement.textureScale = MangaPanelScale.textureScale(context, aPlacement);
        Log.i(TAG, "placement w=" + aPlacement.width + " y=" + aPlacement.translationY
                + " z=" + aPlacement.translationZ
                + " tex=" + aPlacement.textureWidth() + "x" + aPlacement.textureHeight()
                + " footprint=" + Math.round(MangaPanelScale.screenFootprintPx(aPlacement))
                + " texScale=" + aPlacement.textureScale
                + " layer=" + aPlacement.layer);
    }

    // ----------------------------------------------------------- content

    public void setFolder(File folder) {
        setFolder(folder, -1);
    }

    /** Opens a folder at the page matching a concrete file. Matching by path
     *  (not by list position) survives the reader's own video-first sorting
     *  and recursive chapter collection. */
    public void setFolder(File folder, String startFilePath) {
        setFolder(folder, -1);
        if (startFilePath == null) {
            return;
        }
        for (int i = 0; i < mPages.size(); i++) {
            if (mPages.get(i).getAbsolutePath().equals(startFilePath)) {
                showPage(i);
                return;
            }
        }
    }

    /** Opens a folder directly at a chosen page (used by the thumbnail view
     *  and "continue reading"). startIndex < 0 restores saved progress. */
    public void setFolder(File folder, int startIndex) {
        // Decide from the FOLDER, not the transient mLoadingChapter flag: a
        // chapter switch passes one of the session's own dirs, a genuinely new
        // manga passes something else. Previously mChapterDirs was cleared on
        // every setFolder() call with mLoadingChapter=false, which silently
        // dropped the playlist and made "next page" at the last page do
        // nothing (showPage() rejects an out-of-range index).
        boolean belongsToSession = false;
        if (mChapterDirs != null && folder != null) {
            for (File dir : mChapterDirs) {
                if (dir != null && dir.equals(folder)) {
                    belongsToSession = true;
                    break;
                }
            }
        }
        if (!mLoadingChapter && !belongsToSession) {
            // A fresh manga: invalidate in-flight async chapter downloads of
            // the previous manga and clear its picture immediately.
            mChapterSession++;
            mChapterLoading = false;
            mChapterDirs = null;
            mChapterKeys = null;
            mChapterIds = null;
            mEntryChapterIndex = -1;
            mChapterProvider = null;
            mChapterProgressKey = null;
            mPendingStripFrac = 0f;
            mCurrent = null;
            mPageImage.setImageDrawable(null);
            if (mStripView != null) {
                mStripView.clearTiles();
                mStripView.setStrip(new Bitmap[5], 1.0f, 1.0f, 0.0f);
            }
        }
        stopVideo(true);
        cancelAuto();
        mLoadGeneration++;
        mFolder = folder;
        // Stale entries from another manga are the source of "old page shown
        // after switching". The cache is keyed by path now, but clearing also
        // releases several hundred MB before opening a new folder.
        if (mCache != null) {
            mCache.evictAll();
        }
        for (PageLoad load : mPendingPages.values()) {
            load.cancelled = true;
        }
        mPendingPages.clear();
        mPreloadExecutor.getQueue().clear();
        mWindowKeys.clear();
        mRequestedPageKey = null;
        // A cancelled decode used to keep mDecodePending=true forever, which
        // then suppressed every download overlay ("黑屏 + 什么都不显示").
        mDecodePending = false;
        mPages.clear();
        mPageTotal = -1;
        mPendingTargetPage = -1;
        // A chapter switch re-uses setFolder(); keep the "open at chapter end"
        // intent that loadChapter() just set for the incoming chapter.
        if (!mLoadingChapter) {
            mOpenAtChapterEnd = false;
        }
        mPrefetchInFlight.clear();
        clearFetchQueue();
        mIndex = 0;
        mZoom = 1.0f;
        mPanX = 0f;
        mPanY = 0f;
        mScrollY = 0.0f;
        mStripOffset = 0.0f;
        mStripGeneration++;
        clearStripSegments();

        List<File> videos = new ArrayList<>();
        List<File> images = new ArrayList<>();
        String[] imageExt = mSettings.imageExtensions();
        String[] videoExt = mSettings.videoExtensions();
        // 递归扫描 must not swallow a sub-folder that is its own chapter: the
        // playlist already lists it, so its pages would appear twice.
        int scanDepth = mSettings.bool(MangaSettings.SOURCE_RECURSIVE) ? 2 : 0;
        if (scanDepth > 0 && mChapterDirs != null && folder != null) {
            String prefix = folder.getAbsolutePath() + File.separator;
            for (File dir : mChapterDirs) {
                if (dir != null && !dir.equals(folder)
                        && dir.getAbsolutePath().startsWith(prefix)
                        && dir.getParentFile() != null
                        && dir.getParentFile().equals(folder)) {
                    scanDepth = 0;
                    break;
                }
            }
        }
        collectFiles(folder, scanDepth, imageExt, videoExt, images, videos);
        boolean natural = mSettings.bool(MangaSettings.SOURCE_NATURAL_SORT);
        java.util.Comparator<File> comparator = natural
                ? (a, b) -> MangaCoverAdapter.naturalCompare(a.getName(), b.getName())
                : (a, b) -> a.getName().compareToIgnoreCase(b.getName());
        videos.sort(comparator);
        images.sort(comparator);
        if (mSettings.bool(MangaSettings.SOURCE_VIDEO_FIRST)) {
            mPages.addAll(videos);
            mPages.addAll(images);
        } else {
            List<File> all = new ArrayList<>();
            all.addAll(videos);
            all.addAll(images);
            all.sort(comparator);
            mPages.addAll(all);
        }

        // Warm the size cache in the background: pageGroupAnchors() needs the
        // orientation of every page, and decoding 65 headers lazily on the UI
        // thread was what froze the reader for seconds on open.
        final int warmCount = Math.min(mPages.size(), 400);
        for (int i = 0; i < warmCount; i++) {
            File f = mPages.get(i);
            if (!MangaSettings.hasExtension(f.getName(), videoExt)) {
                MangaImageDecoder.requestDimensions(f, null);
            }
        }
        int saved = startIndex >= 0 ? startIndex
                : (folder == null || !mSettings.bool(MangaSettings.PROGRESS_ENABLED)
                        ? 0 : progressPrefs().getInt(pageProgressKey(), 0));
        final int count = mPages.size();
        // A LOCAL index that cannot belong to this chapter (imported from a PC
        // history row whose "page" came from a number inside a file name) must
        // not be clamped to the end: clamping is exactly what reopened the
        // chapter on its last image. Corrupt values start at the beginning.
        // Remote chapters keep the value: it is a SERVER page number and only
        // a few cache pages are on disk when the chapter opens.
        if (mChapterProvider == null) {
            int sane = MangaReadingState.sanePage(saved, count);
            if (sane < 0) {
                Log.w(TAG, "setFolder dropped corrupt progress " + saved
                        + " for " + count + " pages");
                sane = 0;
            }
            saved = sane;
        }
        Log.i(TAG, "setFolder pages=" + count + " saved=" + saved);
        if (count == 0) {
            // Nothing readable in this folder yet (an online chapter that has
            // not landed, or an empty folder). mIndex MUST be reset: keeping
            // the previous chapter's index is what saved its last page under
            // the new chapter's key on exit, marking the whole chapter read.
            mIndex = 0;
            mPendingStripFrac = 0f;
            mPageCounter.setText(counterText());
            notifyTrayProgress();
            return;
        }
        showPage(Math.max(0, Math.min(saved, count - 1)));
    }

    // ---------------------------------------------------- chapter playlist

    /** Opens a manga as an ordered chapter list. Boundary page turns and
     *  continuous scrolling cross into neighbouring chapters; online chapters
     *  are downloaded on demand and pre-cached ahead of the reading window. */
    public void setChapters(MangaChapterSession session) {
        mChapterSession++;
        mChapterLoading = false;
        // Clear the previous manga's picture immediately. Without this the
        // old frame stays on screen until the new page finishes decoding.
        mCurrent = null;
        mPageImage.setImageDrawable(null);
        if (mStripView != null) {
            mStripView.clearTiles();
            mStripView.setStrip(new Bitmap[5], 1.0f, 1.0f, 0.0f);
        }
        // Full reset like setFolder(): drop the old manga's page list and every
        // in-flight decode/download. Otherwise a manual page turn while the new
        // online chapter is still downloading falls back to the stale mPages
        // and shows the PREVIOUS manga until the user exits and re-enters.
        mPages.clear();
        mPageTotal = -1;
        mPendingTargetPage = -1;
        mOpenAtChapterEnd = false;
        mPrefetchInFlight.clear();
        clearFetchQueue();
        mIndex = 0;
        mLoadGeneration++;
        mStripGeneration++;
        mRequestedPageKey = null;
        mPendingStripFrac = 0f;
        for (PageLoad load : mPendingPages.values()) {
            load.cancelled = true;
        }
        mPendingPages.clear();
        if (mCache != null) {
            mCache.evictAll();
        }
        mPreloadExecutor.getQueue().clear();
        mExecutor.getQueue().removeIf(task -> task instanceof PageLoad);
        clearStripSegments();
        mChapterDirs = session.dirs;
        mChapterKeys = session.chapterKeys;
        mChapterIds = session.chapterIds;
        mChapterProvider = session.provider;
        mRemoteManga = session.remoteManga;
        mChapterProgressKey = session.progressKey;
        mChapterIndex = session.index;
        mEntryChapterIndex = session.index;
        Log.i(TAG, "setChapters chapters=" + session.dirs.size() + " index=" + session.index
                + " page=" + session.page + " frac=" + session.frac);
        notifyTrayProgress();
        loadChapter(session.index, session.page, session.frac, session.startFilePath);
    }

    private void loadChapter(int index, int page, float frac, String startFilePath) {
        if (mChapterDirs == null || index < 0 || index >= mChapterDirs.size()) {
            return;
        }
        mChapterIndex = index;
        // "Jump to the previous chapter" means its LAST page. For a remote
        // chapter only a few head pages may be on disk yet, so the page list is
        // short and clamping to mPages.size()-1 landed the reader on page 3-4
        // instead of the end. Remember the intent and resolve it once the
        // downloader reports the real page count.
        mOpenAtChapterEnd = mChapterProvider != null && page >= Integer.MAX_VALUE - 1;
        mEndPageRetries = 0;
        // Each chapter has its own page count: keep the previous chapter's
        // total out of the scrubber until this one reports its own.
        mPageTotal = -1;
        File dir = mChapterDirs.get(index);
        File[] files = dir.isDirectory() ? dir.listFiles() : null;
        boolean hasPages = countImageFiles(dir) > 0;
        final int session = mChapterSession;
        if (hasPages) {
            // Open immediately with whatever is already cached (fast first
            // page). If it is only a partial/prefetched head, top it up in the
            // background and grow the page list as pages land. NO loading
            // overlay here: there is already readable content on screen.
            openChapterDir(dir, page, frac, startFilePath);
            if (mChapterProvider != null) {
                // "Open at image N" for an online chapter: N may not be on disk.
                mRequestedPage = page >= 0 && page < Integer.MAX_VALUE - 1 ? page : -1;
                resolveRequestedPageIfNeeded();
            }
            if (mOpenAtChapterEnd) {
                // Head pages were on disk, but the user asked for the chapter
                // END. Say so instead of silently showing page 3 of 184.
                showLoading("正在定位本章末页…", -1, -1, -1, -1);
            }
            if (mChapterProvider != null) {
                mChapterProvider.ensureChapter(index, page, new MangaChapterSession.DirCallback() {
                    @Override
                    public void onDir(File d, String error) {
                        if (d == null) {
                            // The chapter could not be opened at all: drop the
                            // "go to its end" intent, otherwise the overlay
                            // stays on screen forever waiting for a page that
                            // will never be requested.
                            showHint("章节加载失败：" + (error == null ? "" : error));
                            mOpenAtChapterEnd = false;
                            mPendingTargetPage = -1;
                            mEndPageRetries = 0;
                            hideLoading();
                            return;
                        }
                        // The folder is already open; onProgress grows mPages.
                        // Keep the overlay while the requested page (chapter
                        // end) is still missing - hiding it looked like a hang.
                        if (!mOpenAtChapterEnd && mPendingTargetPage < 0) {
                            hideLoading();
                        }
                    }
                    @Override
                    public void onProgress(int done, int total, String curName,
                                           long curDone, long curTotal) {
                        mMainHandler.post(() -> {
                            if (session == mChapterSession && !mDestroyed) {
                                mPageTotal = total;
                                // The tray scrubber keeps its own denominator:
                                // publishing the true count here is what makes
                                // "3 / 3" turn into "12 / 184" without the user
                                // having to turn a page first.
                                mPageCounter.setText(counterText());
                                notifyTrayProgress();
                                requestChapterEndIfNeeded(total);
                                resolveRequestedPageIfNeeded();
                                if (done < total || mOpenAtChapterEnd
                                        || mPendingTargetPage >= 0) {
                                    // Still downloading OR still waiting for the
                                    // page the user asked for: keep the overlay
                                    // (and its live numbers) on screen.
                                    updateChapterDownloadProgress(dir, done, total,
                                            curName, curDone, curTotal);
                                } else {
                                    // The download is over, but the page itself
                                    // may still be DECODING. Hiding here is what
                                    // produced "黑屏 + 什么都没有": the overlay
                                    // was removed while a 1:1 AVIF decode was
                                    // still running, so a slow page looked like
                                    // a dead reader.
                                    hideLoadingUnlessDecoding();
                                }
                                refreshChapterPageList();
                            }
                        });
                    }
                });
            }
            return;
        }
        if (mChapterProvider != null) {
            mChapterLoading = true;
            mChapterLoadingSince = android.os.SystemClock.uptimeMillis();
            startChapterLoading("正在加载第 " + (index + 1) + " 章…");
            showHint("加载第 " + (index + 1) + " 章…");
            mChapterProvider.ensureChapter(index, page, new MangaChapterSession.DirCallback() {
                private boolean opened;
                @Override
                public void onDir(File d, String error) {
                    mMainHandler.post(() -> {
                        if (session != mChapterSession || mDestroyed) {
                            return; // stale callback from a manga the user left
                        }
                        mChapterLoading = false;
                        if (d == null) {
                            hideLoading();
                            if (!opened) showHint("章节加载失败：" + error);
                            return;
                        }
                        mChapterDirs.set(index, d);
                        // onProgress may have already opened the folder on the
                        // first landed page. Re-opening here would snap the
                        // reader back to the start page mid-reading.
                        if (!opened) {
                            opened = true;
                            openChapterDir(d, page, frac, startFilePath);
                            if (mChapterProvider != null) {
                                mRequestedPage = page >= 0 && page < Integer.MAX_VALUE - 1
                                        ? page : -1;
                                resolveRequestedPageIfNeeded();
                            }
                        }
                    });
                }
                @Override
                public void onProgress(int done, int total, String curName,
                                       long curDone, long curTotal) {
                    mMainHandler.post(() -> {
                        if (session != mChapterSession || mDestroyed
                                || mChapterDirs == null || index >= mChapterDirs.size()) {
                            return;
                        }
                        mPageTotal = total;
                        mPageCounter.setText(counterText());
                        notifyTrayProgress();
                        requestChapterEndIfNeeded(total);
                        resolveRequestedPageIfNeeded();
                        updateChapterDownloadProgress(mChapterDirs.get(index), done, total,
                                curName, curDone, curTotal);
                        if (!opened) {
                            // First page landed: show it now instead of making
                            // the user stare at a hint for the whole chapter.
                            File d = mChapterDirs.get(index);
                            if (d != null && countImageFiles(d) > 0) {
                                opened = true;
                                mChapterLoading = false;
                                hideLoading();
                                mChapterDirs.set(index, d);
                                openChapterDir(d, page, frac, startFilePath);
                                if (mChapterProvider != null) {
                                    mRequestedPage = page >= 0 && page < Integer.MAX_VALUE - 1
                                            ? page : -1;
                                    resolveRequestedPageIfNeeded();
                                }
                            }
                        } else {
                            // Already open: grow the page list as the tail lands.
                            if (done >= total) hideLoadingUnlessDecoding();
                            refreshChapterPageList();
                        }
                    });
                }
            });
        } else {
            openChapterDir(dir, page, frac, startFilePath);
        }
    }

    /**
     * A source chapter can look like it ends a few pages early when its first
     * page list was truncated (pre-login HTML / partial JSON). Instead of a
     * dead "已是最后一页", ask the source once more and continue if the list
     * grew. Throttled so auto-advance cannot hammer the site.
     */
    private boolean retryChapterList(int delta) {
        if (mChapterProvider == null || delta <= 0) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (now - mLastListRefreshRequest < 20000L) {
            return false;
        }
        mLastListRefreshRequest = now;
        final int session = mChapterSession;
        final int chapterIndex = mChapterIndex;
        showHint("正在刷新章节页面…");
        mChapterProvider.refreshPageList(chapterIndex, (dir, error) -> mMainHandler.post(() -> {
            if (mDestroyed || session != mChapterSession || chapterIndex != mChapterIndex) {
                return;
            }
            mLastChapterListRefreshMs = 0L;
            int before = mPages.size();
            refreshChapterPageList(true);
            if (mPages.size() > before) {
                showPage(before);
            } else {
                showHint(error == null || error.isEmpty()
                        ? "已是最后一页" : ("刷新失败：" + error));
            }
        }));
        return true;
    }

    /**
     * Enters the chapter at its true last page. A remote chapter that only
     * has its head pages downloaded reports a short page list, so the usual
     * clamp (mPages.size()-1) stopped at page 3-4 of a 184 page chapter.
     * Now the downloader's total decides, and that page is fetched on demand.
     */
    private void requestChapterEndIfNeeded(int total) {
        if (!mOpenAtChapterEnd || total <= 0) {
            return;
        }
        final int last = total - 1;
        // The page list of an online chapter only contains what has landed and
        // in download order, so look the LAST PAGE NUMBER up by its file name.
        // Using mPages.size()-1 here is what stopped the reader on page 3-4 of
        // a 184 page chapter.
        int position = positionOfRemotePage(last);
        if (position >= 0) {
            mOpenAtChapterEnd = false;
            mPendingTargetPage = -1;
            mEndPageRetries = 0;
            if (mIndex != position) {
                showPage(position);
            }
            return;
        }
        // Not on disk yet: remember the page NUMBER (not a list position) and
        // pull exactly that page; refreshChapterPageList() jumps the moment it
        // appears, wherever it sits in the list.
        if (mPendingTargetPage != last) {
            mPendingTargetPage = last;
            showHint("正在定位第 " + total + " 张…");
        }
        requestSinglePage(last);
    }

    /**
     * Honours the page the caller asked for when opening a chapter. For an
     * online chapter only some pages are on disk, so setFolder() clamped to the
     * last AVAILABLE page and the reader opened at page 3 instead of the page
     * the user asked for. Here the page is requested by its server number and
     * the reader jumps as soon as it lands.
     */
    private void resolveRequestedPageIfNeeded() {
        if (mChapterProvider == null || mRequestedPage < 0) {
            return;
        }
        int position = positionOfRemotePage(mRequestedPage);
        if (position >= 0) {
            mRequestedPage = -1;
            if (mIndex != position) {
                showPage(position);
            }
            return;
        }
        if (mPendingTargetPage != mRequestedPage) {
            mPendingTargetPage = mRequestedPage;
            showHint("正在定位第 " + (mRequestedPage + 1) + " 张…");
            showLoading("正在定位第 " + (mRequestedPage + 1) + " 张…", -1, -1, -1, -1);
        }
        requestSinglePage(mRequestedPage);
    }

    /** One targeted retry for a page the bulk download gave up on. */
    private void requestSinglePage(final int index) {
        requestSinglePage(index, false);
    }

    /** [fromQueue] = this request holds one of the FETCH_INFLIGHT_MAX slots and
     *  must release it (and pump the next one) on EVERY exit path. */
    private void requestSinglePage(final int index, final boolean fromQueue) {
        final Runnable release = () -> {
            if (fromQueue) {
                if (mFetchActive > 0) {
                    mFetchActive--;
                }
                pumpFetchQueue();
            }
        };
        if (mChapterProvider == null) {
            release.run();
            return;
        }
        long now = System.currentTimeMillis();
        if (mSingleFetchPage == index && now - mSingleFetchAt < 5000L) {
            release.run();
            return;
        }
        // The deep read-ahead window asks for the same pages on every
        // preloadNext() tick. Without this guard the requests piled up into
        // dozens of competing SMB downloads (each with its own thread + list).
        if (!mPrefetchInFlight.add(index)) {
            release.run();
            return;
        }
        mSingleFetchPage = index;
        mSingleFetchAt = now;
        final int session = mChapterSession;
        final int chapterIndex = mChapterIndex;
        mChapterProvider.fetchPage(chapterIndex, index, (dir, error) -> mMainHandler.post(() -> {
            mPrefetchInFlight.remove(index);
            release.run();
            if (mDestroyed || session != mChapterSession || chapterIndex != mChapterIndex) {
                return;
            }
            if (dir == null) {
                showHint("第 " + (index + 1) + " 张加载失败"
                        + (error == null || error.isEmpty() ? "" : "：" + error));
                // A missing TARGET page is what made "switch to the previous
                // chapter" hang on a black screen forever: the bulk pass had
                // already moved past it, and nothing asked again.
                if (mPendingTargetPage == index && mEndPageRetries < 3) {
                    mEndPageRetries++;
                    mSingleFetchPage = -1;          // bypass the 5 s throttle
                    mMainHandler.postDelayed(() -> {
                        if (!mDestroyed && mPendingTargetPage == index) {
                            showHint("第 " + (index + 1) + " 张重试中…");
                            requestSinglePage(index);
                        }
                    }, 1200L * mEndPageRetries);
                }
                return;
            }
            mLastChapterListRefreshMs = 0L;
            refreshChapterPageList(true);
            if (mPendingTargetPage >= 0) {
                int position = positionOfRemotePage(mPendingTargetPage);
                if (position >= 0) {
                    mOpenAtChapterEnd = false;
                    mPendingTargetPage = -1;
                    mEndPageRetries = 0;
                    showPage(position);
                }
            }
        }));
    }

    /** Counts only readable image/video files, ignoring .tmp and 0-byte files
     *  left by an interrupted download (a folder of those is NOT "ready"). */
    private int countImageFiles(File dir) {
        if (dir == null || !dir.isDirectory()) {
            return 0;
        }
        File[] files = dir.listFiles();
        if (files == null) {
            return 0;
        }
        String[] imageExt = mSettings.imageExtensions();
        String[] videoExt = mSettings.videoExtensions();
        int n = 0;
        for (File f : files) {
            if (f != null && f.isFile() && f.length() > 0 && !f.getName().endsWith(".tmp")
                    && (MangaSettings.hasExtension(f.getName(), imageExt)
                        || MangaSettings.hasExtension(f.getName(), videoExt))) {
                n++;
            }
        }
        return n;
    }

    /** Re-scans the currently open online chapter folder and appends pages that
     *  finished downloading after the folder was first opened. Keeps the
     *  current page index, so progressive download never yanks the view. */
    private void refreshChapterPageList() {
        refreshChapterPageList(false);
    }

    /** [force] skips the throttle: used right after a single page was fetched
     *  on demand, where waiting 1.5 s would look like nothing happened. */
    private void refreshChapterPageList(boolean force) {
        if (mDestroyed || mFolder == null || mChapterDirs == null || mChapterIndex < 0
                || mChapterIndex >= mChapterDirs.size()) {
            return;
        }
        // While a video is on screen the user is NOT watching the growing image
        // list. Rebuilding it here re-scans the whole chapter folder (collectFiles
        // + sort) ON THE MAIN THREAD for every page that lands -- with a 4K video
        // downloading alongside, that starved the main thread, triggered
        // Activity pause/stop timeouts and froze all input ("cannot return").
        //
        // BUT it must still grow at all: SMB/115 write the video marker first,
        // so opening the chapter used to leave mPages at exactly ONE page and
        // paging was impossible until the chapter was reopened ("115 图片完全
        // 无法切换"). Keep the list growing, just slowly and gated on a cheap
        // directory count so nothing heavy runs while decoding.
        final boolean videoMode = isVideoPage() || mVideoPage != null;
        long now = System.currentTimeMillis();
        if (videoMode) {
            if (!force && now - mLastChapterListRefreshMs < 3000L) {
                return;
            }
            File[] quick = mFolder.listFiles();
            if (quick == null || quick.length <= mPages.size()) {
                return;   // nothing new landed yet
            }
        } else if (!force && now - mLastChapterListRefreshMs < 1500L) {
            return;
        }
        mLastChapterListRefreshMs = now;
        File current = mPages.isEmpty() ? null : mPages.get(Math.min(mIndex, mPages.size() - 1));
        List<File> videos = new ArrayList<>();
        List<File> images = new ArrayList<>();
        String[] imageExt = mSettings.imageExtensions();
        String[] videoExt = mSettings.videoExtensions();
        collectFiles(mFolder, mSettings.bool(MangaSettings.SOURCE_RECURSIVE) ? 2 : 0,
                imageExt, videoExt, images, videos);
        boolean natural = mSettings.bool(MangaSettings.SOURCE_NATURAL_SORT);
        java.util.Comparator<File> comparator = natural
                ? (a, b) -> MangaCoverAdapter.naturalCompare(a.getName(), b.getName())
                : (a, b) -> a.getName().compareToIgnoreCase(b.getName());
        videos.sort(comparator);
        images.sort(comparator);
        List<File> all = new ArrayList<>();
        if (mSettings.bool(MangaSettings.SOURCE_VIDEO_FIRST)) {
            all.addAll(videos);
            all.addAll(images);
        } else {
            all.addAll(videos);
            all.addAll(images);
            all.sort(comparator);
        }
        if (all.size() <= mPages.size()) {
            return; // nothing new landed
        }
        int keepIndex = -1;
        if (current != null) {
            for (int i = 0; i < all.size(); i++) {
                if (all.get(i).equals(current)) {
                    keepIndex = i;
                    break;
                }
            }
        }
        if (current != null && keepIndex < 0) {
            // The page we are on is no longer in the listing (e.g. the video
            // marker was evicted). Abort instead of snapping to page 1: that
            // is what made a video "disappear and show only pictures" after
            // leaving and reopening it.
            Log.w(TAG, "chapter rebuild skipped: current page vanished");
            return;
        }
        if (keepIndex < 0) {
            keepIndex = 0;
        }
        mPages.clear();
        mPages.addAll(all);
        // Pages that just landed no longer need a prefetch slot. Matched by
        // REMOTE page number: a position comparison dropped the slot of a page
        // that had not actually arrived (its file sat later in the list).
        mPrefetchInFlight.removeIf(i -> positionOfRemotePage(i) >= 0);
        mIndex = keepIndex;
        // If the user asked for a page that was still downloading, take them
        // there now that it has landed - do NOT snap back to keepIndex.
        boolean jumped = false;
        if (mPendingTargetPage >= 0) {
            int position = positionOfRemotePage(mPendingTargetPage);
            if (position >= 0) {
                mIndex = position;
                mPendingTargetPage = -1;
                mOpenAtChapterEnd = false;
                mEndPageRetries = 0;
                jumped = true;
            }
        }
        mPageCounter.setText(counterText());
        notifyTrayProgress();
        if (jumped) {
            showPage(mIndex);
        } else {
            preloadNext();
        }
        Log.i(TAG, "chapter pages grew to " + mPages.size() + " keepIndex=" + keepIndex
                + " jumped=" + jumped);
    }

    private void openChapterDir(File dir, int page, float frac, String startFilePath) {
        mPendingStripFrac = frac;
        mLoadingChapter = true;
        try {
            if (startFilePath != null) {
                setFolder(dir, startFilePath);
            } else {
                setFolder(dir, page);
            }
        } finally {
            mLoadingChapter = false;
        }
    }

    private boolean hasChapter(int index) {
        return mChapterDirs != null && index >= 0 && index < mChapterDirs.size();
    }

    /** Crosses a chapter boundary. delta=+1 lands on the next chapter's first
     *  page, delta=-1 on the previous chapter's last page (continuous mode:
     *  its bottom, so up-scrolling keeps reading the previous chapter tail). */
    private void chapterLoadingGuard() {
        if (mChapterLoading && android.os.SystemClock.uptimeMillis()
                - mChapterLoadingSince > 20000L) {
            mChapterLoading = false;
            Log.w(TAG, "chapter loading timed out, resetting flag");
        }
    }

    public void chapterDelta(int delta) {
        chapterLoadingGuard();
        // Toolbar 上一章/下一章 is a deliberate jump: land where that chapter
        // was left (the position NeeView would reopen on the PC), not on its
        // first/last page. Sequential reading keeps the old behaviour below.
        advanceChapter(delta, true);
    }

    private void advanceChapter(int delta) {
        advanceChapter(delta, false);
    }

    /** [restore] = go back to the page that chapter was last read at. */
    private void advanceChapter(int delta, boolean restore) {
        chapterLoadingGuard();
        if (mChapterDirs == null || mChapterLoading) {
            showHint(delta > 0 ? "已到最后一页" : "已到第一页");
            return;
        }
        if (mChapterDirs.size() <= 1) {
            // Single-chapter manga: "end of chapter" may simply be a page list
            // that came back short. Try to extend it before giving up.
            if (!retryChapterList(delta)) {
                showHint(delta > 0 ? "已到最后一页" : "已到第一页");
            }
            return;
        }
        int index = mChapterIndex + delta;
        if (!hasChapter(index)) {
            if (!retryChapterList(delta)) {
                showHint(index < 0 ? "已是第一章" : "已是最后一章");
            }
            return;
        }
        saveChapterProgress();
        int mark = restore ? chapterMarkPage(index) : -1;
        int page = delta > 0 ? 0 : Integer.MAX_VALUE;
        float frac = delta > 0 ? 0f : -1f;
        if (mark >= 0) {
            // Exact position: a remote chapter downloads from this page first.
            page = mark;
            frac = 0f;
        }
        Log.i(TAG, "advanceChapter " + mChapterIndex + " -> " + index
                + " restore=" + restore + " page=" + page);
        loadChapter(index, page, frac, null);
        showHint("第 " + (index + 1) + " / " + mChapterDirs.size() + " 章");
    }

    /** Page a chapter was left at (VR mark, or a NeeView position imported as
     *  one), -1 when it was never read. Remote marks are server page numbers. */
    private int chapterMarkPage(int index) {
        if (mChapterKeys == null || index < 0 || index >= mChapterKeys.size()) {
            return -1;
        }
        String key = mChapterKeys.get(index);
        if (key == null || key.isEmpty()) {
            return -1;
        }
        MangaReadingState.Chapter mark = MangaReadingState.get(getContext()).chapter(key);
        if (mark == null) {
            return -1;
        }
        // resumePage(): the exact image, not the furthest one. A PC that
        // re-read an earlier page must be followed here.
        int page = mark.resumePage();
        return page > 0 ? page : -1;
    }

    /** Authoritative page count: the downloader's real total when known,
     *  otherwise the number of files we can see on disk. */
    private int pageTotal() {
        return mPageTotal > mPages.size() ? mPageTotal : mPages.size();
    }

    /**
     * Remote page number encoded in a cache file name ("0183.avif" → 183).
     *
     * For an online chapter the cache folder only holds the pages that have
     * landed, and they land in download order (the page the user jumped to
     * first, then outwards), so a position inside mPages is NOT the page
     * number. Everything that talks to the server (fetchPage, the last-page
     * jump, the read-ahead window) must use this number instead.
     */
    private int remoteIndexOfFile(File file) {
        if (file == null) {
            return -1;
        }
        String name = file.getName();
        int end = 0;
        while (end < name.length() && Character.isDigit(name.charAt(end))) {
            end++;
        }
        if (end == 0 || end > 6) {
            return -1;   // local folder with "page 1.jpg"-style names
        }
        try {
            return Integer.parseInt(name.substring(0, end));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Position in [mPages] of a REMOTE page number, -1 when it has not landed
     *  yet. For local chapters (or a provider-less session) the two coincide. */
    private int positionOfRemotePage(int remote) {
        if (remote < 0) {
            return -1;
        }
        if (mChapterProvider == null) {
            return remote < mPages.size() ? remote : -1;
        }
        for (int i = 0; i < mPages.size(); i++) {
            if (remoteIndexOfFile(mPages.get(i)) == remote) {
                return i;
            }
        }
        return -1;
    }

    /** Remote page number of the page currently on screen. */
    private int currentRemoteIndex() {
        if (mChapterProvider == null) {
            return mIndex;
        }
        int remote = mIndex >= 0 && mIndex < mPages.size()
                ? remoteIndexOfFile(mPages.get(mIndex)) : -1;
        return remote >= 0 ? remote : mIndex;
    }

    private String counterText() {
        String base = (mIndex + 1) + " / " + pageTotal();
        if (mChapterDirs != null && mChapterDirs.size() > 1) {
            return "章" + (mChapterIndex + 1) + "/" + mChapterDirs.size() + " · " + base;
        }
        return base;
    }

    private void saveChapterProgress() {
        if (mChapterProgressKey == null || mFolder == null
                || !mSettings.bool(MangaSettings.PROGRESS_ENABLED)) {
            return;
        }
        // Nothing is on screen for this chapter (it never opened, or its cache
        // is still empty): mIndex belongs to the PREVIOUS chapter, and writing
        // it under this chapter's key is exactly what marked a freshly opened
        // chapter as fully read and reopened it at its last image.
        if (mPages.isEmpty()) {
            Log.i(TAG, "saveChapterProgress skipped (no pages) key=" + currentChapterKey());
            return;
        }
        float frac = 0f;
        if (isContinuous() && mStripView != null) {
            float height = mStripView.scaledHeight(2);
            frac = height > 0f ? mStripOffset / height : 0f;
        }
        // Store the SERVER page number for online chapters: mIndex is a
        // position inside the list of pages that happened to be downloaded,
        // and every consumer (書架 "继续阅读", chapter marks) reads it as a page
        // number. Saving the position is what re-opened a chapter at page 1
        // after it had been left at its end.
        final int pageNo = mChapterProvider != null ? currentRemoteIndex() : mIndex;
        // The chapter's canonical key rides along after a TAB: it lets the
        // bookshelf resolve the exact chapter instead of guessing a playlist
        // index (a wrong index + a page of a longer chapter = "继续阅读" landing
        // on the last image of the wrong chapter).
        String key = currentChapterKey();
        String value = mChapterIndex + "|" + pageNo + "|" + frac
                + (key == null || key.isEmpty() ? "" : "\t" + key);
        progressPrefs().edit()
                .putString("chap:" + mChapterProgressKey, value)
                .apply();
        MangaReadingState.get(getContext()).noteChapter(
                currentChapterKey(), pageNo, pageTotal());
    }

    /** Canonical key of the chapter on screen (see MangaReadingState). */
    @Nullable
    public String currentChapterKey() {
        if (mChapterKeys != null && mChapterIndex >= 0
                && mChapterIndex < mChapterKeys.size()) {
            String key = mChapterKeys.get(mChapterIndex);
            if (key != null && !key.isEmpty()) {
                return key;
            }
        }
        return mFolder == null ? null : mFolder.getAbsolutePath();
    }

    /** Folder the reader is showing right now (chapter folder when the manga
     *  is a chapter playlist). The bookshelf navigates here on exit. */
    @Nullable
    public File currentChapterDir() {
        if (mChapterDirs != null && mChapterIndex >= 0 && mChapterIndex < mChapterDirs.size()) {
            return mChapterDirs.get(mChapterIndex);
        }
        return mFolder;
    }

    /** True when the user crossed into another chapter since opening. */
    public boolean chapterChangedSinceEntry() {
        return mEntryChapterIndex >= 0 && mChapterIndex != mEntryChapterIndex;
    }

    /** Toolbar 删除本章: confirms, then removes this chapter's media and its
     *  read progress. Neighbouring chapters are untouched. */
    public void requestDeleteChapter() {
        if (mChapterDirs == null || mChapterIndex < 0 || mChapterIndex >= mChapterDirs.size()) {
            showHint("当前没有可删除的章节");
            return;
        }
        final int index = mChapterIndex;
        final File dir = mChapterDirs.get(index);
        // A folder that holds both pages and sub-folders is a chapter of its
        // own playlist AND the root of the book, so deleting it would take
        // every sub-chapter with it. Whole books go from the shelf, not here.
        if (dir != null && mChapterProgressKey != null
                && mChapterProgressKey.equals("local:" + dir.getAbsolutePath())) {
            showHint("这是书本根目录，删除会连所有子章节一起删掉");
            return;
        }
        final String name = dir == null ? "本章" : dir.getName();
        final String remote = mRemoteManga == null ? "" : "并同步删除 SMB / 网盘上的文件，";
        final int total = mChapterDirs.size();
        MangaQuickSheet.open(this, "删除本章", sheet -> {
            sheet.section("章节");
            sheet.caption("第 " + (index + 1) + " / " + total + " 章 · " + name);
            sheet.divider();
            sheet.hint("将删除该章节的图片与视频，" + remote
                    + "并清除这一章的阅读进度。其他章节不受影响。");
        }, new MangaQuickSheet.DismissListener() {
            @Override
            public void onConfirm() {
                deleteChapterAt(index);
            }
        }).withFooter(false);
    }

    private void deleteChapterAt(final int index) {
        if (mChapterDirs == null || index < 0 || index >= mChapterDirs.size()) {
            return;
        }
        final File dir = mChapterDirs.get(index);
        final String key = mChapterKeys != null && index < mChapterKeys.size()
                ? mChapterKeys.get(index)
                : (dir == null ? null : dir.getAbsolutePath());
        final String id = mChapterIds != null && index < mChapterIds.size()
                ? mChapterIds.get(index) : null;
        final boolean remote = mRemoteManga != null && id != null && !id.isEmpty();
        final File target = currentChapterDir();
        final String parentKey = deletedChapterParentKey();
        showHint("正在删除第 " + (index + 1) + " 章…");
        new Thread(() -> {
            String error = null;
            try {
                if (dir != null && dir.isDirectory()) {
                    deleteRecursive(dir);
                }
                if (remote && mRemoteManga != null) {
                    String chapterName = dir == null ? "chapter" : dir.getName();
                    mRemoteManga.deleteChapter(
                            new RemoteManga.ChapterInfo(id, chapterName));
                }
            } catch (Exception e) {
                error = e.getMessage();
                Log.w(TAG, "deleteChapter failed: " + error);
            }
            // Bury the marks only when the chapter is really gone: a delete is
            // a tombstone now, and a tombstone cannot be taken back.
            if (error == null) {
                if (key != null) {
                    MangaReadingState.get(getContext()).forget(key);
                }
                if (target != null) {
                    MangaReadingState.get(getContext()).forgetPrefix(target.getAbsolutePath());
                }
            }
            final String failed = error;
            mMainHandler.post(() -> {
                if (mDestroyed) {
                    return;
                }
                if (failed != null) {
                    showHint("删除失败：" + failed);
                    return;
                }
                showHint("已删除本章");
                Context context = getContext();
                if (context instanceof VRBrowserActivity) {
                    ((VRBrowserActivity) context).closeMangaReaderToChapter(parentKey);
                }
            });
        }, "manga-delete-chapter").start();
    }

    /** Where the bookshelf should go after this chapter is deleted: its parent. */
    @Nullable
    private String deletedChapterParentKey() {
        String key = currentChapterKey();
        if (key == null) {
            return null;
        }
        if (key.startsWith("smb://")) {
            int cut = key.lastIndexOf('/');
            int schemeEnd = key.indexOf("://");
            if (cut > (schemeEnd < 0 ? 0 : schemeEnd + 3)) {
                return key.substring(0, cut);
            }
            return key;
        }
        if (key.startsWith("115:")) {
            // Unknown parent folder id: keep the current 115 folder on screen.
            return null;
        }
        File dir = currentChapterDir();
        File parent = dir == null ? null : dir.getParentFile();
        return parent == null ? null : parent.getAbsolutePath();
    }

    private static boolean deleteRecursive(File file) {
        if (file == null || !file.exists()) {
            return true;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursive(child);
                }
            }
        }
        return file.delete();
    }

    /** Parses "chapter|page|frac" saved by saveChapterProgress(); null if absent. */
    public static float[] readChapterProgress(SharedPreferences prefs, String progressKey) {
        String raw = prefs.getString("chap:" + progressKey, null);
        if (raw == null) {
            return null;
        }
        // Newer values carry "\t<chapterKey>"; older ones are the bare triple.
        int tab = raw.indexOf('\t');
        String head = tab >= 0 ? raw.substring(0, tab) : raw;
        String[] parts = head.split("\\|");
        if (parts.length < 3) {
            return null;
        }
        try {
            return new float[]{Float.parseFloat(parts[0]), Float.parseFloat(parts[1]),
                    Float.parseFloat(parts[2])};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Chapter key stored next to the legacy progress value, or null when the
     *  value was written by an older build (or nothing was saved). */
    @Nullable
    public static String readChapterKey(SharedPreferences prefs, String progressKey) {
        String raw = prefs.getString("chap:" + progressKey, null);
        if (raw == null) {
            return null;
        }
        int tab = raw.indexOf('\t');
        if (tab < 0 || tab + 1 >= raw.length()) {
            return null;
        }
        return raw.substring(tab + 1);
    }

    private static void collectFiles(File dir, int depth, String[] imageExt, String[] videoExt,
                                     List<File> images, List<File> videos) {
        if (dir == null || !dir.isDirectory()) {
            return;
        }
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            if (file == null || !file.isFile()) {
                continue;
            }
            if (MangaSettings.hasExtension(file.getName(), videoExt)) {
                videos.add(file);
            } else if (MangaSettings.hasExtension(file.getName(), imageExt)) {
                images.add(file);
            }
        }
        if (depth > 0) {
            for (File file : files) {
                if (file != null && file.isDirectory()) {
                    collectFiles(file, depth - 1, imageExt, videoExt, images, videos);
                }
            }
        }
    }

    private void showPage(int index) {
        // Chapter-boundary fallback. Any path that asks for an out-of-range
        // page (thumbstick, auto-advance, seek bar, tap zone) must cross into
        // the neighbouring chapter instead of silently doing nothing.
        chapterLoadingGuard();
        int total = pageTotal();
        if (!mDestroyed && !mPages.isEmpty() && mChapterDirs != null
                && mChapterDirs.size() > 1 && !mChapterLoading) {
            if (index >= total && hasChapter(mChapterIndex + 1)) {
                Log.i(TAG, "showPage boundary -> next chapter (" + index + ")");
                advanceChapter(1);
                return;
            }
            if (index < 0 && hasChapter(mChapterIndex - 1)) {
                Log.i(TAG, "showPage boundary -> previous chapter (" + index + ")");
                advanceChapter(-1);
                return;
            }
        }
        if (mDestroyed || mPages.isEmpty() || index < 0 || index >= mPages.size()) {
            if (mPages.isEmpty()) {
                hideLoading();
                mPageCounter.setText("0 / 0");
                showHint("该目录没有可阅读的图片或视频");
            } else if (index >= mPages.size() && index < total) {
                // Page belongs to this chapter but has not landed yet. Ask for
                // it explicitly: the bulk pass already gave up on it, so
                // waiting for progress would leave the reader stuck here for
                // ever ("最后几页永远打不开").
                mPendingTargetPage = index;
                showHint("加载第 " + (index + 1) + " 张…");
                requestSinglePage(index);
            } else if (index >= mPages.size()) {
                // Nothing left to show. A source chapter whose page list came
                // back truncated ends exactly like this, so give the list one
                // more chance before claiming the chapter is over.
                if (!retryChapterList(1)) {
                    showHint("已是最后一页");
                }
            }
            return;
        }
        // If a saved progress / scrubber lands on the second page of a
        // portrait spread, display the whole spread from its anchor instead.
        if (mDoublePage && !isContinuous() && !isVideoIndex(index)) {
            index = pageGroupAnchorFor(index, pageGroupAnchors());
        }
        mPendingTargetPage = -1;
        // A real page turn cancels any "open at page N" request that was still
        // waiting for its download; otherwise the next progress tick would
        // yank the user back to it.
        mRequestedPage = -1;
        stopVideo(true);
        cancelAuto();
        final int generation = ++mLoadGeneration;
        final int stripGeneration = ++mStripGeneration;
        mIndex = index;
        // Any conversion still running belongs to the page we just left.
        m3dToken++;
        clearStereoVisual();
        mRequestedPageKey = null;
        mDecodePending = false;
        mVideoCompleted = false;
        mZoom = 1.0f;
        mPanX = 0f;
        mPanY = 0f;
        mScrollY = 0.0f;
        mStripOffset = 0.0f;
        mStripLastZoom = 1.0f;
        clearStripSegments();
        if (mSettings.bool(MangaSettings.PROGRESS_ENABLED)) {
            progressPrefs().edit().putInt(pageProgressKey(), mIndex).apply();
        }
        saveChapterProgress();

        final File page = mPages.get(mIndex);
        final boolean continuous = isContinuous();
        mTiledPage = false;
        mDisplayWidth = 0;
        mDisplayHeight = 0;
        if (mStripView != null) {
            // Clear BOTH drawing modes. Leaving tiles/strip behind made the
            // previous page (often the last continuous-mode page) flash for
            // one frame whenever the mode or image changed.
            mStripView.clearTiles();
            mStripView.setStrip(new Bitmap[5], 1.0f, 1.0f, 0.0f);
        }
        mTiledPage = false;
        applyDisplaySettings();
        mPageCounter.setText(counterText());
        hideGotoDialog();
        notifyTrayProgress();
        preloadNext();

        if (MangaSettings.hasExtension(page.getName(), mSettings.videoExtensions())) {
            // Minimal, proven path (same as the build where video worked):
            // make the TextureView visible and let MediaPlayer attach to the
            // SurfaceTexture delivered by onSurfaceTextureAvailable().
            // No synthetic texture, no path tricks, no extra layout work.
            mPageImage.setVisibility(GONE);
            mVideoTexture.setVisibility(VISIBLE);
            // Keep key/joystick events flowing to the reader: a TextureView or
            // the video bar's SeekBar/Buttons can steal focus, which made the
            // whole video page ignore stick, buttons and Back in VR.
            mVideoTexture.setFocusable(false);
            post(this::requestFocus);
            setStripVisible(false);
            mVideoFitMode = 0;
            mVideoZoom = 1.0f;
            mVideoWidth = 0;
            mVideoHeight = 0;
            mVideoRect.setEmpty();
            mLastVideoTransformLog = null;
            mVideoPointerInWidget = false;
            showVideoBar(false);
            updateVideoControls();
            if (mVideoSeek != null) {
                mVideoSeek.setProgress(0);
                mVideoTime.setText("00:00 / 00:00");
            }
            if (mVideoProgressTrack != null) {
                mVideoProgressTrack.setVisibility(GONE);
                updateVideoProgressTrackFill();
            }
            if (mSettings.bool(MangaSettings.READER_VIDEO_AUTOPLAY)) {
                playVideo(page);
            } else {
                showHint("点击画面播放视频");
            }
            // Watchdog: an autoplay attempt that ran before the TextureView had
            // a valid Surface used to die silently (no player, no hint, black
            // frame). Retry until an engine exists.
            mVideoWatchdogTries = 0;
            scheduleVideoWatchdog();
            return;
        }

        showVideoBar(false);
        stopVideoTick();
        if (mVideoProgressTrack != null) {
            mVideoProgressTrack.setVisibility(GONE);
        }
        mVideoTexture.setVisibility(GONE);
        // An oversized page is shown as full-resolution tiles rather than one
        // downsampled bitmap, so zooming in never loses text detail.
        // Double-page spreads must go through decodeDisplay() (which merges
        // two pages). Tiling bypasses that entirely, which is why large pages
        // never showed as a spread. combineSideBySide caps at 4096 px so the
        // merged bitmap stays well under the Canvas draw limit.
        final boolean tiled = !continuous && !mDoublePage && needsTiling(page);
        mPageImage.setVisibility(continuous || tiled ? GONE : VISIBLE);
        setStripVisible(continuous || tiled);
        final String cacheKey = continuous ? stripKey(mIndex) : displayKey(mIndex);
        if (tiled) {
            // Deliberately not cached in the Bitmap LruCache: a set of tiles can
            // be several hundred MB and must not evict all the small pages.
            Bitmap preview = mCache.get(cacheKey);
            mCurrent = preview;
            mPageImage.setImageBitmap(preview);
            if (preview != null) {
                mDisplayWidth = preview.getWidth();
                mDisplayHeight = preview.getHeight();
                mPageImage.setVisibility(VISIBLE);
                setStripVisible(false);
                applyImageTransform();
            }
            mExecutor.execute(() -> {
                if (generation != mLoadGeneration || mDestroyed) {
                    return;
                }
                final Bitmap[] tiles = decodePageTiles(page);
                // Some formats (e.g. certain WebP/GIF variants) have no region
                // decoder. Fall back to a single sampled bitmap rather than
                // leaving the reader blank.
                final Bitmap fallback = (tiles == null || tiles.length == 0)
                        ? decodePage(page) : null;
                mMainHandler.post(() -> {
                    if (mDestroyed || generation != mLoadGeneration) {
                        return;
                    }
                    if (tiles == null || tiles.length == 0) {
                        if (fallback != null) {
                            mTiledPage = false;
                            mStripView.clearTiles();
                            setStripVisible(false);
                            mPageImage.setVisibility(VISIBLE);
                            mCurrent = fallback;
                            mDisplayWidth = fallback.getWidth();
                            mDisplayHeight = fallback.getHeight();
                            showOnPageImage(fallback);
                            mPageImage.post(this::applyImageTransform);
                        } else {
                            showHint("无法解码：" + page.getName());
                        }
                        finishPageLoad(generation);
                        return;
                    }
                    int totalW = 0;
                    int totalH = 0;
                    for (Bitmap tile : tiles) {
                        totalW = Math.max(totalW, tile.getWidth());
                        totalH += tile.getHeight();
                    }
                    mDisplayWidth = totalW;
                    mDisplayHeight = totalH;
                    mTiledPage = true;
                    mPageImage.setVisibility(GONE);
                    setStripVisible(true);
                    mStripView.setTiles(tiles, null);
                    applyImageTransform();
                    // The strip view may not have been measured yet when it
                    // first becomes visible; recompute once layout completes.
                    mStripView.post(this::applyImageTransform);
                    finishPageLoad(generation);
                });
            });
            return;
        }
        Bitmap cached = continuous ? null : mCache.get(detailKey(mIndex));
        if (cached == null || cached.isRecycled()) {
            cached = mCache.get(cacheKey);
        }
        Log.i(TAG, "page cache " + (cached == null ? "miss" : "hit")
                + " index=" + mIndex + " pending=" + mPendingPages.size());
        if (cached != null && !cached.isRecycled()) {
            displayLoadedPage(cached);
            return;
        }
        // Cache miss: nothing is decoded for this page and the old frame has
        // just been cleared, so the screen is genuinely blank. Large images
        // (AVIF/tiled/high-res) can take seconds to decode - show the loading
        // overlay here and hide it in displayLoadedPage() once the bitmap is
        // ready. This is the "turn a few pages then black screen" case.
        mCurrent = null;
        if (!continuous) {
            mPageImage.setImageDrawable(null);
        }
        // Only show the overlay if decoding actually takes a while (large
        // image / AVIF). Fast decodes cancel it in displayLoadedPage().
        mDecodePending = true;
        mDecodeSince = android.os.SystemClock.uptimeMillis();
        mMainHandler.removeCallbacks(mShowDecodeLoading);
        mMainHandler.postDelayed(mShowDecodeLoading, 250L);
        mRequestedPageKey = cacheKey;
    }

    private void displayLoadedPage(Bitmap bitmap) {
        mRequestedPageKey = null;
        mDecodePending = false;
        mMainHandler.removeCallbacks(mShowDecodeLoading);
        hideLoading();
        mCurrent = bitmap;
        if (bitmap != null) {
            mDisplayWidth = bitmap.getWidth();
            mDisplayHeight = bitmap.getHeight();
            if (isContinuous()) {
                rebuildStrip(bitmap, mStripGeneration);
            } else {
                showOnPageImage(bitmap);
                applyImageTransform();
                // FIRST-OPEN FIX: when a manga is opened for the very first time
                // the widget has just been created and shown; the async decode
                // can land before the ImageView has been measured, so
                // applyImageTransform() bails out on vw/vh==0 and the MATRIX
                // ImageView draws nothing (only the hint text is visible).
                // Re-apply on the next frame once layout has produced a real
                // size. Subsequent chapter/page turns are unaffected because
                // the view is already measured by then.
                mPageImage.post(this::applyImageTransform);
                restorePageDetail(bitmap);
            }
        } else {
            showHint("无法解码：" + mPages.get(mIndex).getName());
        }
        if (bitmap != null) {
            schedule3dForCurrent(bitmap);
        }
        finishPageLoad(mLoadGeneration);
    }

    private void restorePageDetail(Bitmap preview) {
        if (pageCacheBudget() >= SINGLE_BITMAP_LIMIT) {
            return;
        }
        // Already showing the cached detail pass - nothing to upgrade.
        if (preview == mCache.get(detailKey(mIndex))) {
            return;
        }
        File first = mPages.get(mIndex);
        // AVIF: the preview already matches the window resolution; a second
        // full native decode (3+ s) only to swap bitmaps caused flicker and
        // its 54 MB result exceeded the per-page cache budget, so it was
        // evicted instantly and re-decoded on every revisit.
        if (MangaImageDecoder.isAvif(first)) {
            return;
        }
        File second = mDoublePage && mIndex + 1 < mPages.size() && !isVideoIndex(mIndex + 1)
                ? mPages.get(mIndex + 1) : null;
        int[] dimensions = MangaImageDecoder.cachedDimensions(first);
        if (second == null && (dimensions == null
                || (dimensions[0] <= preview.getWidth() && dimensions[1] <= preview.getHeight()))) {
            return;
        }
        final int generation = mLoadGeneration;
        final boolean crop = mSettings.bool(MangaSettings.READER_CROP_BORDERS);
        final String key = detailKey(mIndex);
        Bitmap cachedDetail = mCache.get(key);
        if (cachedDetail != null && !cachedDetail.isRecycled()) {
            // Revisits swap instantly instead of re-decoding for seconds; the
            // repeated preview->detail decode was the AVIF flicker source.
            final Bitmap detail = cachedDetail;
            mMainHandler.post(() -> applyPageDetail(detail, preview, generation));
            return;
        }
        mExecutor.execute(() -> {
            Bitmap detail = decodeDisplay(first, second, SINGLE_BITMAP_LIMIT, crop,
                    () -> mDestroyed || generation != mLoadGeneration);
            if (detail != null) {
                mCache.put(key, detail);
            }
            final Bitmap result = detail;
            mMainHandler.post(() -> applyPageDetail(result, preview, generation));
        });
    }

    private String detailKey(int index) {
        return displayKey(index) + ":detail";
    }

    private void applyPageDetail(Bitmap detail, Bitmap preview, int generation) {
        if (mDestroyed || generation != mLoadGeneration || mCurrent != preview
                || detail == null || detail.isRecycled()) {
            return;
        }
        // Keep the cached preview on screen until full detail is ready; never clear between them.
        mCurrent = detail;
        mDisplayWidth = detail.getWidth();
        mDisplayHeight = detail.getHeight();
        showOnPageImage(detail);
        applyImageTransform();
        mPageImage.post(this::applyImageTransform);
        // The detail pass is sharper than the preview the eyes were built
        // from; rebuild them so 3D keeps the extra resolution.
        if (m3dEnabled && m3dCache != null && detail != preview
                && detail.getWidth() > preview.getWidth()) {
            m3dCache.remove(mIndex);
            m3dToken++;
            schedule3dForCurrent(detail);
        }
        Log.i(TAG, "page detail index=" + mIndex + " size="
                + detail.getWidth() + "x" + detail.getHeight());
    }

    private void finishPageLoad(int generation) {
        applyTransition();
        scheduleAuto();
        Log.i(TAG, "showPage " + (mIndex + 1) + "/" + mPages.size()
                + " gen=" + generation);
        diagnostic("detail zoom=" + mZoom + " scale=" + mSettings.integer(MangaSettings.READER_SCALE)
                + " direction=" + mSettings.integer(MangaSettings.READER_DIRECTION)
                + " brightness=" + mSettings.integer(MangaSettings.READER_BRIGHTNESS)
                + " preload=" + mSettings.integer(MangaSettings.READER_PRELOAD)
                + " decodeMax=" + mSettings.integer(MangaSettings.ADV_MAX_DECODE_PX)
                + " cacheKb=" + (mCache == null ? 0 : mCache.maxSize()));
    }

    /** Verbose reader diagnostics, gated by 设置 → 漫画 · 高级 → 输出诊断日志. */
    // ------------------------------------------------------------------
    // 2D→3D stereo
    // ------------------------------------------------------------------

    // ------------------------------------------------------ 3D panel (tray)

    /**
     * Called by the floating panel ({@link Manga3DPanelWidget}) after it wrote
     * a preference. Re-reads the values and, when they really changed, throws
     * the converted pairs away and converts the page again.
     */
    public void on3dPrefsChanged() {
        syncSpatialTracking();
        final boolean was = m3dEnabled;
        final int oldMode = m3dMode;
        final float oldStrength = m3dStrength;
        reload3dSettings();
        if (!m3dEnabled) {
            dropStereoCache();
            clearStereoVisual();
            if (isContinuous()) {
                refreshStrip3d();
            }
            return;
        }
        if (m3dExecutor != null) {
            try {
                m3dExecutor.execute(() -> Manga3DDepth.prepare(getContext()));
            } catch (Throwable ignored) {
                // Pool already shut down: the next page turn retries.
            }
        }
        if (was && oldMode == m3dMode
                && Math.abs(oldStrength - m3dStrength) < 1e-4f) {
            // Re-selecting the current quality is a no-op, not a re-convert.
            return;
        }
        if (was && oldMode == m3dMode && !isContinuous()
                && mCurrent != null && !mCurrent.isRecycled() && rewarpCurrent()) {
            // Only the parallax changed. The depth map is cached, so the new
            // pair is tens of milliseconds away - keep the stereo layer up
            // instead of dropping to 2D for a full re-inference.
            return;
        }
        // Every cached pair was built with the old mode or strength.
        dropStereoCache();
        if (isContinuous()) {
            mLastStrip3dAt = 0L;
            refreshStrip3d();
        } else if (mCurrent != null && !mCurrent.isRecycled()) {
            schedule3dForCurrent(mCurrent);
        }
    }

    /**
     * Re-warps the page on screen with the current parallax, keeping the
     * stereo layer (and its eye images) up until the new pair is ready.
     *
     * <p>Only valid when nothing but the strength changed: the depth map has to
     * be in {@link #m3dDepthCache}, otherwise this would be as slow as a full
     * conversion and the fallback path (drop and redo) is the better choice.
     *
     * @return false when the caller has to fall back to a full re-convert
     */
    private boolean rewarpCurrent() {
        if (!stereoCapable() || m3dEyes == null || m3dExecutor == null) {
            return false;
        }
        final int index = mIndex;
        final int[] size = eyeSizeFor(mCurrent.getWidth(), mCurrent.getHeight(), eyeScaleFor());
        final int mode = m3dMode;
        final float strength = m3dStrength;
        final float convergence = m3dConvergence;
        final int token = m3dToken;
        try {
            m3dExecutor.execute(() -> {
                Bitmap[] eyes = convert(mCurrent, size[0], size[1], mode,
                        strength, convergence, index);
                if (eyes == null) {
                    return;
                }
                mMainHandler.post(() -> {
                    if (mDestroyed || token != m3dToken || index != mIndex) {
                        recycleEyes(eyes);
                        return;
                    }
                    // Drop the old entry before repointing the painter:
                    // entryRemoved() refuses to recycle what is still on
                    // screen, and the pair is released by the collector once
                    // nothing references it. Recycling it here would risk
                    // pulling a bitmap out from under a recorded display list.
                    if (m3dCache != null) {
                        m3dCache.remove(index);
                    }
                    apply3dForCurrent(index, eyes);
                    if (m3dCache != null) {
                        m3dCache.put(index, eyes);
                        // Pairs converted for the next pages still carry the old
                        // parallax, and the next page turn would silently undo
                        // the adjustment. The current pair is the one on screen,
                        // and entryRemoved() refuses to recycle that.
                        for (Integer stale
                                : new java.util.ArrayList<>(m3dCache.snapshot().keySet())) {
                            if (stale != index) {
                                m3dCache.remove(stale);
                            }
                        }
                    }
                });
            });
        } catch (Throwable t) {
            Log.w(TAG, "3D re-warp rejected", t);
            return false;
        }
        return true;
    }

    /** Drops the converted pairs, detaching them from the painters first: the
     *  cache recycles on eviction, and a canvas may still hold a reference. */
    private void dropStereoCache() {
        m3dEyes = null;
        mStereoDraw = false;
        mStereoEye = 0;
        if (mStereoView != null && mStereoView.getVisibility() != View.GONE) {
            mStereoView.setVisibility(View.GONE);
        }
        if (mPageImage != null && mPageImage.getVisibility() != View.VISIBLE) {
            mPageImage.setVisibility(View.VISIBLE);
        }
        setStereoLayer(false);
        if (mStripView != null) {
            mStripView.setStereoOn(false);
            mStripView.setStereoEyes(new Bitmap[5][]);
        }
        if (m3dCache != null) {
            m3dCache.evictAll();
        }
        synchronized (m3dPending) {
            m3dPending.clear();
        }
        m3dToken++;
    }

    /** Re-reads the 3D preferences; safe to call from any page turn. */
    private void reload3dSettings() {
        if (mSettings == null) {
            return;
        }
        m3dEnabled = mSettings.bool(MangaSettings.READER_3D_ENABLED);
        m3dMode = mSettings.integer(MangaSettings.READER_3D_MODE);
        m3dStrength = Manga3DConverter.strengthFromPercent(
                mSettings.integer(MangaSettings.READER_3D_STRENGTH));
        m3dPreload = Math.max(0, Math.min(3,
                mSettings.integer(MangaSettings.READER_3D_PRELOAD)));
    }

    /** Head pose in this panel's own frame, or null when it cannot be read. */
    private float[] spatialPose() {
        android.content.Context context = getContext();
        if (!(context instanceof VRBrowserActivity)) {
            return null;
        }
        return ((VRBrowserActivity) context).getHeadPoseInWidget(getHandle());
    }

    /**
     * Starts or stops the head-pose poll that keeps a spatial pair current.
     *
     * <p>Spatial stereo is a surface seen through the panel, so the picture
     * depends on where the eyes are. Without this the mode would be a second
     * baked pair and would read exactly like the static one.
     */
    private void syncSpatialTracking() {
        final boolean want = m3dEnabled && m3dMode == MangaSettings.MODE_SPATIAL
                && !isContinuous() && !mDestroyed;
        if (want == m3dTracking) {
            return;
        }
        m3dTracking = want;
        mMainHandler.removeCallbacks(m3dPoseTick);
        m3dPose = null;
        if (want) {
            mMainHandler.postDelayed(m3dPoseTick, 200);
        }
    }

    private void tickSpatialPose() {
        if (!m3dTracking || mDestroyed) {
            return;
        }
        if (!m3dEnabled || m3dMode != MangaSettings.MODE_SPATIAL || isContinuous()
                || mCurrent == null || mCurrent.isRecycled() || m3dExecutor == null) {
            mMainHandler.postDelayed(m3dPoseTick, 250);
            return;
        }
        final float[] pose = spatialPose();
        if (pose != null) {
            if (m3dPose == null) {
                m3dPose = pose;
            } else if (poseMoved(pose)) {
                m3dPose = pose;
                refreshSpatial(pose);
            }
        }
        mMainHandler.postDelayed(m3dPoseTick, 140);
    }

    /**
     * Calibration eye distance for a page, in panel widths.
     *
     * <p>The surface is reprojected so that from the calibration eye the page
     * looks exactly like the flat artwork, so this has to be the distance the
     * reader is actually at - a fixed guess squeezes or stretches the whole
     * picture. It is taken once per page and then held: moving closer has to
     * change the view, not re-fit it.
     */
    private float spatialRefZ(int index, float[] pose) {
        if (m3dRefPage != index || m3dRefZ <= 0f) {
            final float panelW = pose[12];
            final float z = panelW > 0.01f ? Math.abs(pose[2]) / panelW : 1f;
            m3dRefZ = Math.max(0.5f, Math.min(4f, z));
            m3dRefPage = index;
            Log.i(TAG, "spatial ref " + m3dRefZ + " for page " + index);
        }
        return m3dRefZ;
    }

    private boolean poseMoved(float[] pose) {
        float dp = 0f;
        for (int i = 0; i < 3; i++) {
            final float d = pose[i] - m3dPose[i];
            dp += d * d;
        }
        float df = 0f;
        for (int i = 9; i < 12; i++) {
            final float d = pose[i] - m3dPose[i];
            df += d * d;
        }
        // 1.2 cm of head travel, or about 0.7 degrees of turn.
        return Math.sqrt(dp) > 0.012f || Math.sqrt(df) > 0.012f;
    }

    /**
     * Re-projects the page on screen for a new head pose.
     *
     * <p>Half resolution while the head is moving: the pair is rebuilt on the
     * CPU and has to land inside the poll interval, and a moving picture hides
     * the resolution far better than a stale one shows it.
     */
    private void refreshSpatial(float[] pose) {
        final int index = mIndex;
        final Bitmap page = mCurrent;
        final int[] size = eyeSizeFor(page.getWidth(), page.getHeight(),
                eyeScaleFor() * 0.5f);
        final float strength = m3dStrength;
        final float convergence = m3dConvergence;
        final int token = m3dToken;
        try {
            m3dExecutor.execute(() -> {
                Bitmap[] eyes = null;
                try {
                    Manga3DDepth.Depth depth;
                    synchronized (m3dDepthCache) {
                        depth = m3dDepthCache.get(index * 4 + Manga3DDepth.MODE_FAST);
                    }
                    if (depth != null) {
                        eyes = Manga3DSpatial.buildEyes(page, depth, size[0], size[1],
                                pose, strength, convergence, spatialRefZ(index, pose));
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "spatial refresh failed", t);
                }
                final Bitmap[] pair = eyes;
                if (pair == null) {
                    return;
                }
                mMainHandler.post(() -> {
                    if (mDestroyed || token != m3dToken || index != mIndex) {
                        recycleEyes(pair);
                        return;
                    }
                    apply3dForCurrent(index, pair);
                });
            });
        } catch (Throwable ignored) {
            // Pool shut down: the next page turn restarts everything.
        }
    }

    /** 3D only applies to plain pages: video and the tiled canvas keep their
     *  own rendering paths. Continuous mode is handled separately by
     *  {@link MangaStripView} because it paints five page segments itself. */
    private boolean stereoCapable() {
        return m3dEnabled && m3dExecutor != null && !mDestroyed
                && !isVideoPage() && !mTiledPage && !isContinuous();
    }

    private void setStereoLayer(boolean enabled) {
        if (mStereoLayerOn == enabled) {
            return;
        }
        mStereoLayerOn = enabled;
        // The compositor crops the layer in half per eye, so each eye can only
        // resolve half of the layer's width. With the default footprint-matched
        // texture that is half of what 2D shows - which is exactly the soft text
        // reported in 3D. Oversampling the layer while stereo is on gives each
        // eye back the pixels it is missing.
        applyStereoTextureScale(enabled);
        if (mWidgetManager != null) {
            mWidgetManager.setWidgetStereo(this, enabled);
        }
        applyStereoChrome(enabled);
    }

    /**
     * Resizes the composition layer for the stereo split.
     *
     * <p>{@link MangaPanelScale} sizes the texture to the panel's on-screen
     * footprint, which is right for 2D. In stereo the texture is cut in two,
     * so the same budget has to be doubled. The cap keeps a fallback value
     * ({@code displayDpi/100}) from turning into a swapchain that cannot be
     * allocated - the failure mode there is a black panel with "Widget not
     * found" in the log.
     */
    private void applyStereoTextureScale(boolean stereo) {
        WidgetPlacement p = getPlacement();
        if (p == null || mWidgetManager == null) {
            return;
        }
        float base = MangaPanelScale.textureScale(getContext(), p);
        float want = stereo ? base * STEREO_TEXTURE_MULT : base;
        final float maxScale = 4096f / Math.max(1f, p.width * Math.max(0.5f, p.density));
        want = Math.max(0.05f, Math.min(want, maxScale));
        if (Math.abs(p.textureScale - want) < 0.005f) {
            return;
        }
        p.textureScale = want;
        mWidgetManager.updateWidget(this);
        Log.i(TAG, "stereo textureScale " + p.textureScale + " -> tex "
                + p.textureWidth() + "x" + p.textureHeight());
        // The pre-scaled copy targets the screen, and the screen share of a
        // surface texel just changed: recompute it or the page stays at the
        // old (half-size in stereo) copy after 3D is switched off.
        applyImageTransform();
    }

    /**
     * A split surface cannot show a single overlay: the compositor hands the
     * left half of the texture to the left eye and the right half to the right
     * one, so anything centred on the page is cut in two at the seam and its
     * hit area no longer matches what is drawn. Overlays are therefore hidden
     * for as long as stereo is on; the parts that must stay reachable (the 3D
     * panel, page jump) live in their own widgets or drop back to 2D first.
     */
    private void applyStereoChrome(boolean stereo) {
        if (stereo) {
            View[] chrome = {mPageCounter, mHint, mLoadingOverlay, mGotoDialog};
            for (View view : chrome) {
                if (view != null) {
                    view.setVisibility(GONE);
                }
            }
            return;
        }
        // Only the counter has a lasting "should be visible" state; the hint,
        // the loading overlay and the jump dialog are transient and their own
        // callers decide when to bring them back.
        if (mPageCounter != null) {
            mPageCounter.setVisibility(mSettings.bool(MangaSettings.READER_SHOW_PAGE_NUMBER)
                    ? VISIBLE : GONE);
        }
    }

    /** Drops the eye images and returns to plain 2D painting. */
    private void clearStereoVisual() {
        m3dEyes = null;
        mStereoDraw = false;
        mStereoEye = 0;
        if (mPageImage != null && mPageImage.getVisibility() != View.VISIBLE) {
            mPageImage.setVisibility(View.VISIBLE);
        }
        if (mStereoView != null && mStereoView.getVisibility() != View.GONE) {
            mStereoView.setVisibility(View.GONE);
        }
        setStereoLayer(false);
        if (!mDestroyed) {
            invalidate();
        }
    }

    /**
     * Converts the page now on screen, or paints the cached result at once.
     * The page stays 2D until the eyes are ready; switching later is a single
     * invalidate, which is what "先以 2D 显示，加载完成再切 3D" asks for.
     */
    private void schedule3dForCurrent(Bitmap page) {
        if (m3dEnabled && m3dExecutor != null && !mDestroyed && isContinuous()) {
            refreshStrip3d();
            return;
        }
        if (!stereoCapable()) {
            clearStereoVisual();
            return;
        }
        final int index = mIndex;
        Bitmap[] cached = m3dCache != null ? m3dCache.get(index) : null;
        if (cached != null && cached[0] != null && !cached[0].isRecycled()) {
            apply3dForCurrent(index, cached);
            prefetch3d(index);
            return;
        }
        final int token = m3dToken;
        final int[] size = eyeSizeFor(page.getWidth(), page.getHeight(), eyeScaleFor());
        final int mode = m3dMode;
        final float strength = m3dStrength;
        final float convergence = m3dConvergence;
        try {
            m3dExecutor.execute(() -> {
                Bitmap[] eyes = convert(page, size[0], size[1], mode, strength, convergence, index);
                if (eyes == null) {
                    return;
                }
                mMainHandler.post(() -> {
                    if (mDestroyed || token != m3dToken || index != mIndex) {
                        recycleEyes(eyes);
                        return;
                    }
                    if (m3dCache != null) {
                        m3dCache.put(index, eyes);
                    }
                    apply3dForCurrent(index, eyes);
                    prefetch3d(index);
                });
            });
        } catch (Throwable t) {
            Log.w(TAG, "3D worker rejected the page", t);
        }
    }

    /** Shared by the current page and the prefetcher. */
    private Bitmap[] convert(Bitmap page, int w, int h, int mode,
                             float strength, float convergence, int index) {
        try {
            final boolean layered = mode == MangaSettings.MODE_STATIC;
            // The cut-out is only as good as the mask, so it always runs the
            // high resolution pass. The warp smears its own mistakes anyway
            // and can afford the fast one.
            final int depthMode = layered ? Manga3DDepth.MODE_FINE : Manga3DDepth.MODE_FAST;
            final int key = index * 4 + depthMode;
            Manga3DDepth.Depth depth;
            synchronized (m3dDepthCache) {
                depth = m3dDepthCache.get(key);
            }
            if (depth == null) {
                depth = Manga3DDepth.estimate(getContext(), page, depthMode);
                if (depth == null) {
                    warn3dOnce();
                    return null;
                }
                synchronized (m3dDepthCache) {
                    m3dDepthCache.put(key, depth);
                }
            }
            Bitmap[] eyes = null;
            if (layered) {
                eyes = Manga3DCutout.buildEyes(getContext(), page, depth, w, h,
                        strength, convergence, maskDumpFile(index));
            } else {
                // Spatial stereo needs the eyes; without a pose there is nothing
                // to project from and the warp below is the honest fallback.
                final float[] pose = spatialPose();
                if (pose != null) {
                    eyes = Manga3DSpatial.buildEyes(page, depth, w, h, pose,
                            strength, convergence, spatialRefZ(index, pose));
                }
            }
            if (eyes == null) {
                // No separable subject (or a mask that came out unusable):
                // a soft warp still beats dropping back to flat 2D.
                eyes = Manga3DConverter.buildEyes(page, depth, w, h,
                        strength, convergence);
            }
            diagnostic("3d page=" + index + " " + w + "x" + h + " mode=" + mode
                    + (layered ? " depth=" + depthMode : ""));
            return eyes;
        } catch (Throwable t) {
            Log.w(TAG, "3D conversion failed for page " + index, t);
            return null;
        }
    }

    /** Hands out a file for the first few masks only; conversion runs on the
     *  worker, so this is race-free enough for a diagnostic. */
    private File maskDumpFile(int index) {
        if (m3dMaskDumps >= 3) {
            return null;
        }
        File dir = getContext().getExternalFilesDir(null);
        if (dir == null) {
            return null;
        }
        m3dMaskDumps++;
        return new File(dir, "3d_mask_" + index + ".png");
    }

    private void warn3dOnce() {
        if (m3dWarned) {
            return;
        }
        m3dWarned = true;
        final String reason = Manga3DDepth.failureReason();
        mMainHandler.post(() -> showHint(reason == null
                ? "3D 模型不可用，已回退 2D" : "3D 模型不可用：" + reason));
    }

    private void apply3dForCurrent(int index, Bitmap[] eyes) {
        if (eyes == null || mDestroyed || index != mIndex || !stereoCapable()) {
            return;
        }
        // Local contrast on the finished pair, as the reference player does in
        // its photo shader. The reprojection resamples and the panel is sampled
        // again by the compositor; neither is undone anywhere else.
        for (Bitmap eye : eyes) {
            Manga3DConverter.sharpen(eye, STEREO_SHARPNESS);
        }
        m3dEyes = eyes;
        mStereoDraw = true;
        syncSpatialTracking();
        if (eyes[0] != null) {
            Log.i(TAG, "apply3d index=" + index + " eye="
                    + eyes[0].getWidth() + "x" + eyes[0].getHeight()
                    + " display=" + mDisplayWidth + "x" + mDisplayHeight
                    + " view=" + getWidth() + "x" + getHeight()
                    + " layerOn=" + mStereoLayerOn);
        }
        if (m3dDumps < 2) {
            m3dDumps++;
            File dir = getContext().getExternalFilesDir(null);
            if (dir != null) {
                dump3d(eyes[0], dir, "3d_eye_left.png");
                dump3d(eyes[1], dir, "3d_eye_right.png");
            }
        }
        // The page is painted by dispatchDraw so the two passes can use
        // different eye images; the ImageView must not paint over them.
        if (mPageImage != null) {
            mPageImage.setVisibility(View.INVISIBLE);
        }
        if (mStereoView != null) {
            mStereoView.setVisibility(View.VISIBLE);
        }
        setStereoLayer(true);
        invalidate();
        // A page converted right after being opened can land before the image
        // view has been measured, in which case the record below bakes in an
        // identity matrix and the frame looks zoomed into the top-left corner.
        // Re-record once layout has produced the real transform.
        if (mPageImage != null) {
            mPageImage.post(this::invalidateStereo);
        }
        if (!mWidgetDumped) {
            postDelayed(this::dumpCompositeOnce, 700);
        }
    }

    /** Writes an eye image to app storage so the conversion can be inspected
     *  without the headset (diagnostic only, first two pages). */
    private static void dump3d(Bitmap aBitmap, File aDir, String aName) {
        if (aBitmap == null || aBitmap.isRecycled()) {
            return;
        }
        try {
            final int w = Math.min(480, aBitmap.getWidth());
            final int h = Math.max(1, aBitmap.getHeight() * w / Math.max(1, aBitmap.getWidth()));
            Bitmap small = Bitmap.createScaledBitmap(aBitmap, w, h, true);
            File out = new File(aDir, aName);
            try (java.io.FileOutputStream stream = new java.io.FileOutputStream(out)) {
                small.compress(Bitmap.CompressFormat.PNG, 90, stream);
            }
            if (small != aBitmap) {
                small.recycle();
            }
            Log.i(TAG, "3d dump " + out.getAbsolutePath() + " " + w + "x" + h);
        } catch (Throwable t) {
            Log.w(TAG, "3d dump failed", t);
        }
    }

    private static void recycleEyes(Bitmap[] eyes) {
        if (eyes == null) {
            return;
        }
        for (Bitmap b : eyes) {
            if (b != null && !b.isRecycled()) {
                b.recycle();
            }
        }
    }

    /**
     * Eye pixels per source pixel.
     *
     * <p>The stereo painter squeezes each eye into half the layer's width, so
     * an eye only ever lands on {@code drawnWidth / 2} layer pixels. Sizing it
     * from the *decoded* page (the old "long side <= 1024" cap) meant a page
     * that filled the view was upscaled inside the canvas by up to 1.7x - that
     * was the soft text in 3D. Matching the drawn size makes the blit 1:1.
     */
    private float eyeScaleFor() {
        float drawnW = 0f;
        if (!mTiledPage && mPageImage != null) {
            android.graphics.drawable.Drawable d = mPageImage.getDrawable();
            if (d != null && d.getIntrinsicWidth() > 0) {
                m3dSizeRect.set(0f, 0f, d.getIntrinsicWidth(), d.getIntrinsicHeight());
                mMatrix.mapRect(m3dSizeRect);
                drawnW = m3dSizeRect.width();
            }
        }
        if (drawnW < 32f) {
            drawnW = Math.max(1f, getWidth());
        }
        // The split pass records this layer at `textureScale` texels per view
        // pixel (see applyStereoTextureScale), so half a view pixel is only the
        // right answer when that scale is 1. At the 2x used for stereo, sizing
        // the eye from view pixels alone handed the compositor a bitmap at half
        // the texel density it displays - a 2x upscale over the whole panel,
        // which is most of the softness that was left after the matte fix.
        float texelsPerView = STEREO_TEXTURE_MULT;
        WidgetPlacement placement = getPlacement();
        if (placement != null && placement.textureScale > 0.05f) {
            texelsPerView = Math.max(STEREO_TEXTURE_MULT, placement.textureScale);
        }
        return Math.max(0.02f, drawnW * 0.5f * texelsPerView);
    }

    /** Page aspect scaled to {@code basePixelsPerPagePixel}, long side capped
     *  so a pathological zoom cannot allocate a 60 MB pair per page. */
    private static int[] eyeSizeFor(int w, int h, float pixelsPerPagePixel) {
        if (w <= 0 || h <= 0) {
            return new int[]{16, 16};
        }
        float k = pixelsPerPagePixel / w;
        final int cap = 1600;
        float longSide = Math.max(w, h) * k;
        if (longSide > cap) {
            k *= cap / longSide;
        }
        return new int[]{Math.max(16, Math.round(w * k)),
                Math.max(16, Math.round(h * k))};
    }

    /**
     * Converts the next few pages in the background. Deliberately independent
     * from {@link #preloadNext()}: that one fills the flat Bitmap cache, this
     * one fills {@link #m3dCache}. Continuous mode is the reason it exists - a
     * page must already have its eyes ready before it scrolls into view,
     * otherwise the second page would pop from 2D to 3D under the reader's
     * eyes.
     */
    private void prefetch3d(int from) {
        if (!m3dEnabled || m3dPreload <= 0 || m3dExecutor == null) {
            return;
        }
        for (int k = 1; k <= m3dPreload; k++) {
            final int index = from + k;
            if (index < 0 || index >= mPages.size() || isVideoIndex(index)) {
                continue;
            }
            if (m3dCache != null && m3dCache.get(index) != null) {
                continue;
            }
            synchronized (m3dPending) {
                if (!m3dPending.add(index)) {
                    continue;
                }
            }
            final int mode = m3dMode;
            final float strength = m3dStrength;
            final float convergence = m3dConvergence;
            // Read on the main thread: the worker must not touch the view.
            final float eyeScale = eyeScaleFor();
            try {
                m3dExecutor.execute(() -> {
                try {
                    if (mDestroyed || index >= mPages.size()) {
                        return;
                    }
                    Bitmap page = mCache != null ? mCache.get(displayKey(index)) : null;
                    if (page == null || page.isRecycled()) {
                        page = decodePage(mPages.get(index), CONTINUOUS_PAGE_BYTES);
                    }
                    if (page == null || page.isRecycled()) {
                        return;
                    }
                    final int[] size = eyeSizeFor(page.getWidth(), page.getHeight(), eyeScale);
                    Bitmap[] eyes = convert(page, size[0], size[1], mode,
                            strength, convergence, index);
                    if (eyes == null) {
                        return;
                    }
                    final Bitmap[] result = eyes;
                    mMainHandler.post(() -> {
                        if (mDestroyed) {
                            recycleEyes(result);
                            return;
                        }
                        if (m3dCache == null) {
                            recycleEyes(result);
                            return;
                        }
                        Bitmap[] existing = m3dCache.get(index);
                        if (existing == null) {
                            m3dCache.put(index, result);
                        } else {
                            recycleEyes(result);
                        }
                    });
                } catch (Throwable t) {
                    Log.w(TAG, "3D prefetch failed for page " + index, t);
                } finally {
                    synchronized (m3dPending) {
                        m3dPending.remove(index);
                    }
                }
            });
            } catch (Throwable t) {
                synchronized (m3dPending) {
                    m3dPending.remove(index);
                }
            }
        }
    }

    /**
     * Continuous mode: the strip view paints five pages, so each slot needs its
     * own pair of eyes. Slots whose conversion is still running keep the flat
     * page for now - the moment it lands the slot switches to 3D, which is what
     * makes the SECOND page already be 3D when the reader scrolls onto it.
     */
    private void refreshStrip3d() {
        if (mStripView == null || mDestroyed || !isContinuous()) {
            return;
        }
        long now = android.os.SystemClock.uptimeMillis();
        if (now - mLastStrip3dAt < 120L) {
            return;
        }
        mLastStrip3dAt = now;
        if (!m3dEnabled || m3dExecutor == null) {
            mStripView.setStereoOn(false);
            if (mStereoDraw) {
                mStereoDraw = false;
                setStereoLayer(false);
                invalidate();
            }
            return;
        }
        final Bitmap[][] eyes = new Bitmap[5][];
        boolean any = false;
        for (int slot = 0; slot < 5; slot++) {
            int idx = mIndex + (slot - 2);
            if (idx < 0 || idx >= mPages.size() || isVideoIndex(idx)) {
                continue;
            }
            Bitmap[] e = m3dCache != null ? m3dCache.get(idx) : null;
            if (e != null) {
                eyes[slot] = e;
                any = true;
            } else {
                requestStrip3d(slot, idx);
            }
        }
        mStripView.setStereoEyes(eyes);
        mStripView.setStereoOn(any);
        mStereoDraw = any;
        setStereoLayer(any);
        if (any) {
            invalidate();
        }
        if (!any) {
            invalidate();
        }
    }

    /** Converts one strip slot in the background (page index already resolved). */
    private void requestStrip3d(int slot, int index) {
        if (mStripView == null || mStripView.getWidth() <= 0) {
            return;
        }
        Bitmap base = mStripSegments[slot];
        if (base == null || base.isRecycled()) {
            return;
        }
        synchronized (m3dPending) {
            if (!m3dPending.add(index)) {
                return;
            }
        }
        final int eyeW = Math.max(320, Math.min(1024, mStripView.getWidth()));
        final int eyeH = Math.max(16,
                Math.round(eyeW * base.getHeight() / (float) base.getWidth()));
        final int mode = m3dMode;
        final float strength = m3dStrength;
        final float convergence = m3dConvergence;
        m3dExecutor.execute(() -> {
            try {
                if (mDestroyed) {
                    return;
                }
                Bitmap[] eyes = convert(base, eyeW, eyeH, mode, strength, convergence, index);
                if (eyes == null) {
                    return;
                }
                final Bitmap[] result = eyes;
                mMainHandler.post(() -> {
                    if (mDestroyed) {
                        recycleEyes(result);
                        return;
                    }
                    if (m3dCache == null) {
                        recycleEyes(result);
                        return;
                    }
                    Bitmap[] existing = m3dCache.get(index);
                    if (existing == null) {
                        m3dCache.put(index, result);
                    } else {
                        recycleEyes(result);
                    }
                    refreshStrip3d();
                });
            } catch (Throwable t) {
                Log.w(TAG, "3D strip conversion failed for page " + index, t);
            } finally {
                synchronized (m3dPending) {
                    m3dPending.remove(index);
                }
            }
        });
    }

    /** Offset of the page ImageView inside this widget, for manual painting. */
    /** Page offset inside the stereo paints' canvas, whose origin is pageStage. */
    private void pageImageOffset(float[] out) {
        out[0] = mPageImage != null ? mPageImage.getLeft() : 0f;
        out[1] = mPageImage != null ? mPageImage.getTop() : 0f;
    }

    private final float[] m3dOffset = new float[2];
    private final RectF m3dDst = new RectF();
    /** Scratch for mapping the page bitmap through the view matrix. */
    private final RectF m3dSizeRect = new RectF();

    private void drawStereoPage(Canvas canvas, int eyeIndex) {
        if (m3dEyes == null || eyeIndex < 0 || eyeIndex > 1) {
            return;
        }
        Bitmap eye = m3dEyes[eyeIndex];
        if (eye == null || eye.isRecycled() || mDisplayWidth <= 0 || mDisplayHeight <= 0) {
            return;
        }
        pageImageOffset(m3dOffset);
        // The ImageView may be showing a *prefiltered* copy smaller than the
        // decoded page (mShownK < 1), and mMatrix is compensated for that. So
        // the eye has to be drawn into the size of the bitmap that is actually
        // installed, not into the decode size: using mDisplayWidth here scaled
        // the picture by 1/mShownK - a freshly opened page showed only its
        // top-left corner until the next page turn reset the copy.
        float drawW = mDisplayWidth;
        float drawH = mDisplayHeight;
        if (mPageImage != null) {
            android.graphics.drawable.Drawable shown = mPageImage.getDrawable();
            if (shown != null) {
                final int iw = shown.getIntrinsicWidth();
                final int ih = shown.getIntrinsicHeight();
                if (iw > 0 && ih > 0) {
                    drawW = iw;
                    drawH = ih;
                }
            }
        }
        m3dDst.set(0f, 0f, drawW, drawH);
        canvas.save();
        canvas.translate(m3dOffset[0], m3dOffset[1]);
        canvas.concat(mMatrix);
        canvas.drawBitmap(eye, null, m3dDst, m3dPaint);
        canvas.restore();
    }

    /**
     * Draws the whole widget twice, once per eye, each pass squeezed into half
     * the width. The composition layer above shows each half to one eye only
     * (see {@link com.igalia.wolvic.manga.Manga3DDepth} users / native
     * SetWidgetStereo), so what the eye sees is a full-width page again.
     */
    @Override
    protected void dispatchDraw(Canvas canvas) {
        // Children paint themselves. The stereo pair is produced inside the
        // child that owns the page content: a hardware display list is
        // recorded once per invalidate and replayed unchanged for every pass,
        // so repainting children twice per frame would repeat one eye in both
        // halves instead of showing two.
        super.dispatchDraw(canvas);
    }

    /** Renders the stereo painter into a bitmap so the texture halves can be
     *  checked without the headset: the left half must be the left eye and the
     *  right half the right one, each squeezed to half width (diagnostic only,
     *  once per reader). */
    private void dumpCompositeOnce() {
        if (mWidgetDumped || mDestroyed || mStereoView == null) {
            return;
        }
        final int w = mStereoView.getWidth();
        final int h = mStereoView.getHeight();
        if (w < 8 || h < 8) {
            return;
        }
        File dir = getContext().getExternalFilesDir(null);
        if (dir == null) {
            return;
        }
        mWidgetDumped = true;
        try {
            final float k = Math.min(1f, 1200f / w);
            Bitmap bm = Bitmap.createBitmap(Math.max(2, (int) (w * k)),
                    Math.max(2, (int) (h * k)), Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bm);
            canvas.scale(k, k);
            mStereoView.draw(canvas);
            File out = new File(dir, "3d_composite.png");
            try (java.io.FileOutputStream stream = new java.io.FileOutputStream(out)) {
                bm.compress(Bitmap.CompressFormat.PNG, 92, stream);
            }
            bm.recycle();
            Log.i(TAG, "composite dump " + out.getAbsolutePath()
                    + " " + w + "x" + h + " offset=" + m3dOffset[0] + "," + m3dOffset[1]);
        } catch (Throwable t) {
            Log.w(TAG, "composite dump failed", t);
        }
    }

    /** Releases the worker and the layer state when the reader goes away. */
    private void release3d() {
        setStereoLayer(false);
        m3dEyes = null;
        mStereoDraw = false;
        if (m3dCache != null) {
            m3dCache.evictAll();
        }
        if (m3dExecutor != null) {
            m3dExecutor.shutdownNow();
            m3dExecutor = null;
        }
    }

    private void diagnostic(String message) {
        if (mSettings != null && mSettings.bool(MangaSettings.ADV_LOGGING)) {
            Log.d(TAG, message);
        }
    }

    /** Last line of defence: ImageView draws through RecordingCanvas, which
     *  crashes the whole process for any bitmap above ~100 MB. Never hand it
     *  such a bitmap - downsample just this once if a code path slipped
     *  through the tiling decision. Normal 1:1 pages arrive here well below
     *  the cap, so nothing is lost for regular reading. */
    /** Puts [bitmap] on the page ImageView with bilinear filtering AND
     *  mipmaps enabled. setImageBitmap() builds a BitmapDrawable whose mipmap
     *  flag is off, so a page drawn at 1/3 of its pixel size re-sampled one
     *  texel per pixel: thin glyph strokes then sparkled / crawled ("像素抖动"). */
    private void showOnPageImage(Bitmap bitmap) {
        showOnPageImage(bitmap, 1.0f);
    }

    /** [k] is the shown-bitmap / page-width ratio; applyImageTransform divides
     *  the matrix scale by it so the picture keeps the exact same on-screen
     *  geometry while the GPU sees an almost 1:1 texture. */
    private void showOnPageImage(Bitmap bitmap, float k) {
        Bitmap shown = safeForImageView(bitmap);
        if (shown == null || shown.isRecycled()) {
            mPageImage.setImageDrawable(null);
            mShownK = 1.0f;
            return;
        }
        mShownK = (k > 0.05f && k <= 1.0f) ? k : 1.0f;
        if (mShownK >= 0.99f) {
            // A full-resolution page just replaced whatever was shown; force
            // the next transform to re-evaluate whether a prefiltered copy is
            // needed (page turns happen at the same scale, so an unchanged
            // value would otherwise skip the resample forever).
            mPrescaleWanted = -1f;
        }
        // safeForImageView() may shrink an over-budget page on its own; then
        // the ratio must come from the bitmap that really got installed.
        if (bitmap != null && shown.getWidth() != bitmap.getWidth()
                && mDisplayWidth > 0) {
            mShownK = shown.getWidth() / (float) mDisplayWidth;
        }
        try {
            android.graphics.drawable.BitmapDrawable drawable =
                    new android.graphics.drawable.BitmapDrawable(getResources(), shown);
            drawable.setFilterBitmap(true);
            drawable.setMipMap(true);
            mPageImage.setImageDrawable(drawable);
        } catch (Throwable t) {
            mPageImage.setImageBitmap(shown);
        }
    }

    private Bitmap safeForImageView(Bitmap bitmap) {
        if (bitmap == null || bitmap.isRecycled()) {
            return bitmap;
        }
        // Mipmaps are the only way to stop a large page that is drawn much
        // smaller than its pixel size from "crawling": without them the GPU
        // reads one texel per screen pixel and thin strokes sparkle/moire,
        // which is exactly the "像素抖动，文字看不清" report. ~33% more video
        // memory per page is a fair trade for readable text.
        if (!bitmap.hasMipMap()) {
            try {
                bitmap.setHasMipMap(true);
            } catch (Throwable ignored) {
                // Immutable/hardware backed bitmaps may refuse; not fatal.
            }
        }
        long bytes = bitmap.getAllocationByteCount();
        if (bytes <= SINGLE_BITMAP_LIMIT) {
            return bitmap;
        }
        double ratio = Math.sqrt((double) SINGLE_BITMAP_LIMIT / (double) bytes);
        int w = Math.max(1, (int) (bitmap.getWidth() * ratio));
        int h = Math.max(1, (int) (bitmap.getHeight() * ratio));
        Bitmap scaled = MangaImageDecoder.scaleFiltered(bitmap, w, h);
        Log.w(TAG, "bitmap over draw limit, downsampled " + bitmap.getWidth() + "x"
                + bitmap.getHeight() + " -> " + w + "x" + h);
        return scaled != null ? scaled : bitmap;
    }

    /** Continuous mode keeps 5 pages decoded at once, so it needs a much
     *  smaller per-page budget than single-page viewing. */
    private static final long CONTINUOUS_PAGE_BYTES = 24L * 1024 * 1024;

    private Bitmap decodePage(File file) {
        return decodePage(file, SINGLE_BITMAP_LIMIT);
    }

    private Bitmap decodePage(File file, long byteBudget) {
        return decodePage(file, byteBudget, mSettings.bool(MangaSettings.READER_CROP_BORDERS));
    }

    private Bitmap decodePage(File file, long byteBudget, boolean crop) {
        try {
            if (MangaImageDecoder.isAvif(file)) {
                // AVIF has no tiled fallback, and decoding the full frame of a
                // large page takes seconds. Keep the budget at the single
                // bitmap limit: the panel texture is far smaller than that, so
                // a bigger source buys nothing visible but costs load time.
                Bitmap bitmap = MangaImageDecoder.decodeAvifWithinBudget(file, byteBudget);
                return bitmap != null && crop ? cropBorders(bitmap) : bitmap;
            }
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            MangaImageDecoder.decodeBounds(file, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return null;
            }
            // No resolution cap. Every page decodes at 1:1 native resolution;
            // the old 4096-edge / 150 MB downsampling was exactly what made
            // zoomed-in comic text look blurry. Only the continuous-mode path
            // (which needs one Bitmap per page) falls back to a sample when a
            // single bitmap would exceed Canvas' draw limit. Single-page mode
            // uses decodePageTiles() for those pages and stays at full res.
            // Bytes AND longest edge matter: a 3000x40000 strip can be under
            // the byte budget yet exceed the GPU texture height, in which case
            // BitmapFactory / Canvas silently fails and the page won't open.
            final int MAX_EDGE = 16384;
            int sample = 1;
            while (sample <= 32) {
                long w = (bounds.outWidth + sample - 1L) / sample;
                long h = (bounds.outHeight + sample - 1L) / sample;
                if (Math.max(w, h) <= MAX_EDGE && w * h * 4L <= byteBudget) {
                    break;
                }
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            // ARGB_8888, NOT RGB_565. 565 keeps only 5-6 bits per channel, so
            // every anti-aliased stroke edge is quantised to steps of 8: on
            // dense manga text that reads as speckle/"抖动" that survives
            // zooming (the error is baked into the bitmap). The byte budgets
            // above already assume 4 bytes per pixel, so nothing overflows.
            Bitmap bitmap = MangaImageDecoder.decodeSampled(file, sample,
                    Bitmap.Config.ARGB_8888);
            if (bitmap != null && crop) {
                Bitmap cropped = cropBorders(bitmap);
                if (cropped != null && cropped != bitmap) {
                    return cropped;
                }
            }
            return bitmap;
        } catch (Throwable t) {
            return null;
        }
    }

    /** True when a page cannot be drawn as a single Bitmap and must be tiled. */
    private boolean needsTiling(File file) {
        // Android's region decoder cannot tile AVIF; never fully decode it on the UI thread.
        if (MangaImageDecoder.isAvif(file)) {
            return false;
        }
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            MangaImageDecoder.decodeBounds(file, bounds);
            long bytes = (long) bounds.outWidth * bounds.outHeight * 4L;
            // Anything that would exceed the Canvas DRAW limit must be tiled.
            // A 7008x4672 page (124.9 MB) used to fall through to a single
            // bitmap here because the threshold was 150 MB - and crashed.
            return bounds.outWidth > 0 && bounds.outHeight > 0
                    && bytes > SINGLE_BITMAP_LIMIT && bytes <= MAX_TILED_BYTES;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Full-resolution decode of a very tall / high-res page. The page is cut
     *  into vertical strips that are each small enough for RecordingCanvas;
     *  MangaStripView draws them as one continuous image. No pixel is ever
     *  discarded, so zooming in keeps every bit of the original detail. */
    private Bitmap[] decodePageTiles(File file) {
        try {
            BitmapRegionDecoder decoder = BitmapRegionDecoder.newInstance(
                    file.getAbsolutePath(), false);
            if (decoder == null) {
                return null;
            }
            final int w = decoder.getWidth();
            final int h = decoder.getHeight();
            if (w <= 0 || h <= 0) {
                decoder.recycle();
                return null;
            }
            final int rows = (int) Math.max(1L, TILE_BYTES_LIMIT / ((long) w * 4L));
            if ((h + rows - 1) / rows > MAX_TILES) {
                decoder.recycle();
                return null; // too large to hold at 1:1; caller uses a sampled bitmap
            }
            List<Bitmap> tiles = new ArrayList<>();
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = 1;
            for (int top = 0; top < h; top += rows) {
                int bottom = Math.min(h, top + rows);
                Bitmap tile = decoder.decodeRegion(new Rect(0, top, w, bottom), opts);
                if (tile == null) {
                    break;
                }
                tiles.add(tile);
            }
            decoder.recycle();
            return tiles.isEmpty() ? null : tiles.toArray(new Bitmap[0]);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Trims uniform white/black margins; bounded to 8% of each edge. */
    private Bitmap cropBorders(Bitmap source) {
        try {
            int width = source.getWidth();
            int height = source.getHeight();
            int limitY = Math.max(1, height / 12);
            int limitX = Math.max(1, width / 12);
            int top = 0;
            int bottom = height;
            int left = 0;
            int right = width;
            for (int y = 0; y < limitY; y++) {
                if (!blankRow(source, y, 0, width)) {
                    top = y;
                    break;
                }
            }
            for (int y = height - 1; y >= height - limitY; y--) {
                if (!blankRow(source, y, 0, width)) {
                    bottom = y + 1;
                    break;
                }
            }
            for (int x = 0; x < limitX; x++) {
                if (!blankColumn(source, x, top, bottom)) {
                    left = x;
                    break;
                }
            }
            for (int x = width - 1; x >= width - limitX; x--) {
                if (!blankColumn(source, x, top, bottom)) {
                    right = x + 1;
                    break;
                }
            }
            if (right - left < width / 2 || bottom - top < height / 2) {
                return source;
            }
            if (top == 0 && left == 0 && bottom == height && right == width) {
                return source;
            }
            return Bitmap.createBitmap(source, left, top, right - left, bottom - top);
        } catch (Throwable t) {
            return source;
        }
    }

    private boolean blankRow(Bitmap bitmap, int y, int from, int to) {
        int step = Math.max(1, (to - from) / 32);
        for (int x = from; x < to; x += step) {
            if (!blankPixel(bitmap.getPixel(x, y))) {
                return false;
            }
        }
        return true;
    }

    private boolean blankColumn(Bitmap bitmap, int x, int from, int to) {
        int step = Math.max(1, (to - from) / 32);
        for (int y = from; y < to; y += step) {
            if (!blankPixel(bitmap.getPixel(x, y))) {
                return false;
            }
        }
        return true;
    }

    private static boolean blankPixel(int color) {
        int r = (color >> 16) & 0xFF;
        int g = (color >> 8) & 0xFF;
        int b = color & 0xFF;
        return (r > 238 && g > 238 && b > 238) || (r < 18 && g < 18 && b < 18);
    }

    private int preloadRadius() {
        // In-RAM window: how many pages are DECODED ahead of the current one.
        // Independent from READER_FETCH_AHEAD (how many are pulled to disk).
        int radius = Math.max(0, Math.min(8, mSettings.integer(MangaSettings.READER_PRELOAD)));
        return isContinuous() ? Math.max(2, radius) : radius;
    }

    /** Pages decoded BEHIND the current one. One step back must be instant
     *  too, but a full mirrored window doubles the RAM cost for a direction
     *  the reader rarely needs (continuous mode still uses both: up-scrolling
     *  lands on the previous page's tail). */
    private int preloadBehind() {
        int radius = preloadRadius();
        return isContinuous() ? radius : Math.min(radius, 1);
    }

    /** How many not-yet-downloaded pages a remote chapter fetches ahead.
     *  CAPACITY based on purpose: the user sets a disk budget (设置 → 图片缓存
     *  上限 · 硬盘, e.g. 2 GB) and prefetch keeps pulling pages until that
     *  budget is used up. The old page-count knob meant "2 GB" silently
     *  behaved like "4 pages". */
    private int fetchAhead() {
        long avg = averagePageBytes();
        return RemoteChapterLoader.pagesByBudget(getContext(), avg);
    }

    /** Average size of an already-landed page in this chapter (cheap: samples
     *  at most 8 files). 0 when nothing is on disk yet. */
    private long averagePageBytes() {
        if (mPages == null || mPages.isEmpty()) {
            return 0L;
        }
        long sum = 0L;
        int n = 0;
        for (int i = 0; i < mPages.size() && n < 8; i += Math.max(1, mPages.size() / 8)) {
            File f = mPages.get(i);
            if (f != null && f.isFile() && f.length() > 0) {
                sum += f.length();
                n++;
            }
        }
        return n == 0 ? 0L : sum / n;
    }

    private long pageCacheBudget() {
        // Deliberately NOT divided by the preload window: that made a bigger
        // preload window silently halve the per-page decode budget, so "预载 4
        // 页" produced blurrier pages than "预载 2 页". A fixed quarter of the
        // RAM cache is enough for four full-size pages; extra preload pages
        // simply evict the oldest.
        long budget = (long) mCache.maxSize() * 1024 / 4;
        return Math.min(isContinuous() ? CONTINUOUS_PAGE_BYTES : SINGLE_BITMAP_LIMIT, budget);
    }

    private void preloadNext() {
        if (mDestroyed || mPages.isEmpty()) {
            return;
        }
        List<PageLoad> ordered = new ArrayList<>();
        mWindowKeys.clear();
        addWindowPage(mIndex, ordered);
        // A video page buffers/downloads in the background. Decoding 4K image
        // neighbours at the same time starves the main thread with arraycopy +
        // GC (huge 44 MB bitmaps), which freezes playback setup AND controller
        // input ("cannot go back"). Keep only the current page while a video
        // is showing; images resume normally once the user pages away.
        if (isVideoPage()) {
            for (String key : new ArrayList<>(mPendingPages.keySet())) {
                if (!mWindowKeys.contains(key)) {
                    mPendingPages.remove(key).cancelled = true;
                }
            }
            mPreloadExecutor.getQueue().clear();
            Log.i(TAG, "preload skip neighbours (video page) index=" + mIndex);
            return;
        }
        int direction = mSettings.integer(MangaSettings.READER_DIRECTION) == 1 ? -1 : 1;
        for (int distance = 1; distance <= preloadRadius(); distance++) {
            addWindowPage(mIndex + direction * distance, ordered);
        }
        for (int distance = 1; distance <= preloadBehind(); distance++) {
            addWindowPage(mIndex - direction * distance, ordered);
        }
        if (!isContinuous()) {
            // Keep the upgraded detail passes of the current neighbourhood so
            // paging back and forth never re-decodes (AVIF takes seconds).
            for (int i = mIndex - 1; i <= mIndex + 1; i++) {
                if (i >= 0 && i < mPages.size() && !isVideoIndex(i)) {
                    mWindowKeys.add(detailKey(i));
                }
            }
        }
        for (String key : new ArrayList<>(mPendingPages.keySet())) {
            if (!mWindowKeys.contains(key)) {
                mPendingPages.remove(key).cancelled = true;
            }
        }
        for (String key : mCache.snapshot().keySet()) {
            if (!mWindowKeys.contains(key)) {
                mCache.remove(key);
            }
        }
        // Do NOT clear the whole queue. Every landed remote page calls
        // refreshChapterPageList() -> preloadNext(), so a blanket clear threw
        // away a half-finished multi-second AVIF decode on the NEXT page and
        // restarted it from scratch - which is exactly why "预加载开着也不快".
        // Only tasks that left the window are dropped.
        mExecutor.getQueue().removeIf(task -> task instanceof PageLoad
                && !mWindowKeys.contains(((PageLoad) task).key));
        mPreloadExecutor.getQueue().removeIf(task -> task instanceof PageLoad
                && !mWindowKeys.contains(((PageLoad) task).key));
        // The page the user is waiting for owns the decoder first; neighbours
        // follow a beat later. Submitting them together made a neighbour grab
        // the AVIF slot before the current page, which then queued behind a
        // whole multi-second decode - the "opening a book takes forever" case.
        List<PageLoad> neighbours = new ArrayList<>();
        for (PageLoad load : ordered) {
            if (load.started) {
                continue;
            }
            if (load.index == mIndex) {
                mExecutor.execute(load);
            } else {
                neighbours.add(load);
            }
        }
        if (!neighbours.isEmpty()) {
            final List<PageLoad> deferred = neighbours;
            if (mNeighbourPreload != null) {
                mMainHandler.removeCallbacks(mNeighbourPreload);
            }
            mNeighbourPreload = () -> {
                for (PageLoad load : deferred) {
                    if (!load.started) {
                        mPreloadExecutor.execute(load);
                    }
                }
            };
            mMainHandler.postDelayed(mNeighbourPreload, 900L);
        }
        Log.i(TAG, "preload window index=" + mIndex + " radius=" + preloadRadius()
                + " cached=" + mCache.snapshot().size() + " pending=" + mPendingPages.size());
        // Online chapters (SMB/115/extension): mPages only contains pages that
        // have landed. Prefetch the ones in the read-ahead window that are
        // still on the server, otherwise paging always downloads one at a time.
        if (mChapterProvider != null && mPageTotal > mPages.size()) {
            int ahead = fetchAhead();
            // Window arithmetic must happen in REMOTE page numbers: a partially
            // downloaded chapter has gaps, so position+1 is not the next page.
            int base = currentRemoteIndex();
            if (base < 0) {
                base = mIndex;
            }
            for (int d = 1; d <= ahead; d++) {
                fetchIfMissing(base + d);
                if (d <= preloadBehind()) {
                    fetchIfMissing(base - d);
                }
            }
        }
        if (mChapterProvider != null && mChapterDirs != null && mChapterDirs.size() > 1) {
            int radius = Math.max(1, preloadRadius());
            int current = currentRemoteIndex();
            if (current + radius >= pageTotal() - 1 && hasChapter(mChapterIndex + 1)) {
                mChapterProvider.prefetchChapter(mChapterIndex + 1,
                        prefetchStartFor(mChapterIndex + 1));
            }
            if (current - radius <= 0 && hasChapter(mChapterIndex - 1)) {
                mChapterProvider.prefetchChapter(mChapterIndex - 1,
                        prefetchStartFor(mChapterIndex - 1));
            }
        }
    }

    /** Where a neighbour chapter's disk prefetch starts: the page it was left
     *  at, so warming it up skips everything already read. */
    private int prefetchStartFor(int chapterIndex) {
        int mark = chapterMarkPage(chapterIndex);
        return mark > 0 ? mark : 0;
    }

    /** Fetches a not-yet-cached page of an online chapter in the background.
     *  [remoteIndex] is the PAGE NUMBER on the server, not a list position. */
    private void fetchIfMissing(int remoteIndex) {
        if (mChapterProvider == null) {
            return;
        }
        if (remoteIndex < 0 || remoteIndex >= pageTotal()) {
            return;
        }
        if (positionOfRemotePage(remoteIndex) >= 0) {
            return;   // already on disk
        }
        if (mPrefetchInFlight.contains(remoteIndex) || mFetchQueue.contains(remoteIndex)) {
            return;
        }
        mFetchQueue.add(remoteIndex);
        pumpFetchQueue();
    }

    /** Starts queued prefetches while fewer than FETCH_INFLIGHT_MAX run. */
    private void pumpFetchQueue() {
        if (mPumpingFetch) {
            return;
        }
        mPumpingFetch = true;
        try {
            while (mFetchActive < FETCH_INFLIGHT_MAX && !mFetchQueue.isEmpty()) {
                Integer next = mFetchQueue.iterator().next();
                mFetchQueue.remove(next);
                if (next == null || positionOfRemotePage(next) >= 0) {
                    continue;
                }
                mFetchActive++;
                requestSinglePage(next, true);
            }
        } finally {
            mPumpingFetch = false;
        }
    }

    private void clearFetchQueue() {
        mFetchQueue.clear();
        mFetchActive = 0;
        mPumpingFetch = false;
    }


    private void addWindowPage(int index, List<PageLoad> ordered) {
        if (index < 0 || index >= mPages.size() || isVideoIndex(index)) {
            return;
        }
        String key = isContinuous() ? stripKey(index) : displayKey(index);
        mWindowKeys.add(key);
        if (mCache.get(key) != null) {
            return;
        }
        PageLoad load = mPendingPages.get(key);
        if (load == null) {
            File second = mDoublePage && !isContinuous() && index + 1 < mPages.size()
                    && !isVideoIndex(index + 1) ? mPages.get(index + 1) : null;
            load = new PageLoad(key, index, mPages.get(index), second,
                    pageCacheBudget(), mSettings.bool(MangaSettings.READER_CROP_BORDERS));
            mPendingPages.put(key, load);
        }
        ordered.add(load);
    }

    private final class PageLoad implements Runnable {
        final String key;
        final int index;
        final File first;
        final File second;
        final long budget;
        final boolean crop;
        volatile boolean started;
        volatile boolean cancelled;
        volatile int retries;

        PageLoad(String key, int index, File first, File second, long budget, boolean crop) {
            this.key = key;
            this.index = index;
            this.first = first;
            this.second = second;
            this.budget = budget;
            this.crop = crop;
        }

        @Override
        public void run() {
            synchronized (this) {
                if (started || cancelled) {
                    return;
                }
                started = true;
            }
            long start = android.os.SystemClock.uptimeMillis();
            MangaImageDecoder.setAvifPriority(index == mIndex);
            Bitmap bitmap;
            try {
                bitmap = decodeDisplay(first, second, budget, crop, () -> cancelled);
            } finally {
                MangaImageDecoder.setAvifPriority(false);
            }
            mMainHandler.post(() -> {
                if (mDestroyed || cancelled || mPendingPages.get(key) != this) {
                    return;
                }
                if (bitmap == null) {
                    // The native AVIF decoder makes preloads yield while a
                    // foreground page is decoding (returns null instead of
                    // queueing behind it). Without a retry the window stayed
                    // empty forever and every page turn re-decoded from zero.
                    if (mWindowKeys.contains(key) && retries < 3) {
                        retries++;
                        mMainHandler.postDelayed(() -> {
                            synchronized (PageLoad.this) {
                                if (cancelled) {
                                    return;
                                }
                                started = false;
                            }
                            if (!mDestroyed && mPendingPages.get(key) == PageLoad.this) {
                                if (index == mIndex) {
                                    mExecutor.execute(PageLoad.this);
                                } else {
                                    mPreloadExecutor.execute(PageLoad.this);
                                }
                            }
                        }, 300L * retries);
                    } else {
                        mPendingPages.remove(key);
                    }
                    return;
                }
                mPendingPages.remove(key);
                if (!mWindowKeys.contains(key)) {
                    return;
                }
                mCache.put(key, bitmap);
                Log.i(TAG, "page decoded index=" + index + " ms="
                        + (android.os.SystemClock.uptimeMillis() - start)
                        + " bytes=" + bitmap.getAllocationByteCount());
                if (key.equals(mRequestedPageKey)) {
                    displayLoadedPage(bitmap);
                } else if (isContinuous() && key.equals(stripKey(index))) {
                    int slot = index - mIndex + 2;
                    if (slot >= 0 && slot < mStripSegments.length) {
                        mStripSegments[slot] = bitmap;
                        updateStripTransform();
                    }
                }
            });
        }
    }

    // -------------------------------------------------- continuous long strip

    private boolean isContinuous() {
        return mStripView != null && mSettings != null
                && mSettings.integer(MangaSettings.READER_DIRECTION) == 2;
    }

    private String stripKey(int index) {
        return "strip:" + (mFolder == null ? "" : mFolder.getAbsolutePath()) + ":" + index
                + ":" + pageCacheBudget() + ":" + mSettings.bool(MangaSettings.READER_CROP_BORDERS);
    }

    private void setStripVisible(boolean visible) {
        if (mStripView == null) {
            return;
        }
        if (!visible && mStereoDraw && isContinuous()) {
            // Leaving the long-strip canvas: drop the strip's stereo state so
            // the single-page path starts from a clean 2D frame.
            mStereoDraw = false;
            setStereoLayer(false);
            if (mPageImage != null) {
                mPageImage.setVisibility(VISIBLE);
            }
        }
        mStripView.setVisibility(visible ? VISIBLE : GONE);
        if (!visible) {
            mStripView.setStrip(new Bitmap[5], 1.0f, 1.0f, 0.0f);
            mStripView.clearTiles();
        }
    }

    private void clearStripSegments() {
        for (int i = 0; i < 5; i++) {
            mStripSegments[i] = null;
        }
    }

    /** Seeds the five-page window around the current page and decodes the
     *  missing neighbours in the background. Both directions are always read,
     *  so scrolling up from the very top of a page lands on the previous
     *  page's tail with no blank frame. */
    private void rebuildStrip(Bitmap current, int generation) {
        if (!isContinuous()) {
            return;
        }
        clearStripSegments();
        mStripSegments[2] = current;
        mStripOffset = 0.0f;
        mStripScale = 1.0f;
        mStripLastZoom = mZoom;
        updateStripTransform();
        // The strip may not have been laid out yet when the first page decodes.
        mStripView.post(this::updateStripTransform);
        loadStripNeighbours(generation);
    }

    private void loadStripNeighbours(int generation) {
        boolean retry = false;
        for (int slot = 0; slot < 5; slot++) {
            if (slot == 2 || mStripSegments[slot] != null) {
                continue;
            }
            final int targetSlot = slot;
            final int targetIndex = mIndex + (slot - 2);
            if (targetIndex < 0 || targetIndex >= mPages.size()) {
                continue;
            }
            final File file = mPages.get(targetIndex);
            if (MangaSettings.hasExtension(file.getName(), mSettings.videoExtensions())) {
                continue;
            }
            final String key = stripKey(targetIndex);
            Bitmap cached = mCache.get(key);
            if (cached != null && !cached.isRecycled()) {
                mStripSegments[targetSlot] = cached;
                updateStripTransform();
                continue;
            }
            retry |= !mPendingPages.containsKey(key);
        }
        long now = android.os.SystemClock.uptimeMillis();
        if (retry && now - mLastStripRetry >= 1000L) {
            mLastStripRetry = now;
            preloadNext();
        }
    }

    /** Recomputes the shared scale and pushes the five pages into the strip
     *  view. All pages use the CURRENT page's width scale, so crossing a seam
     *  never causes a sudden size jump. */
    private void updateStripTransform() {
        if (mStripView == null || !isContinuous()) {
            return;
        }
        Bitmap cur = mStripSegments[2];
        if (cur == null && mCurrent != null) {
            mStripSegments[2] = mCurrent;
            cur = mCurrent;
        }
        if (cur == null || cur.isRecycled()) {
            return;
        }
        if (mStripView != null) {
            mStripView.setRenderScale(panelScreenShare());
        }
        float vw = mStripView.getWidth() > 0 ? mStripView.getWidth() : mPageImage.getWidth();
        if (vw <= 0) {
            // Still push the pages so scrolling has segment heights to work
            // with; a layout callback will refine the scale right after.
            mStripView.setStripFill(mStripSegments, mZoom, mStripOffset, mPanX, mPanY);
            return;
        }
        float newScale = vw / (float) cur.getWidth();
        // Only rescale the offset when the CANVAS width actually changed.
        // Adjacent comic pages have different intrinsic widths; recomputing on
        // every seam used to yank the content back (the "upward twitch").
        if (mLastStripViewWidth > 0f
                && Math.abs(vw - mLastStripViewWidth) > 0.5f) {
            mStripOffset *= vw / mLastStripViewWidth;
        }
        mLastStripViewWidth = vw;
        // Crossing a seam changes the CURRENT page, and the strip scale is
        // anchored on the current page's width. Keep the viewer at the same
        // CONTENT position: offset is in view pixels, so it must follow the
        // scale change. Without this, an up-crossing (offset ~ page height)
        // landed a fraction of a page away - the "jump to previous page top"
        // whenever neighbouring pages had different widths. Down-crossings
        // (offset ~ 0) were insensitive, which is why only up-scroll jumped.
        if (mLastStripSourceWidth > 0 && cur.getWidth() != mLastStripSourceWidth) {
            mStripOffset *= (float) mLastStripSourceWidth / cur.getWidth();
        }
        mLastStripSourceWidth = cur.getWidth();
        mStripScale = newScale;
        if (mStripLastZoom > 0f && Math.abs(mZoom - mStripLastZoom) > 0.0001f) {
            mStripOffset *= mZoom / mStripLastZoom;
        }
        mStripLastZoom = mZoom;
        if (mPendingStripFrac != 0f) {
            float pendingH = mStripView.scaledHeight(2);
            float pendingVh = mStripView.getHeight();
            if (pendingH > 0f) {
                mStripOffset = mPendingStripFrac < 0f
                        ? Math.max(0f, pendingH - pendingVh)
                        : Math.min(mPendingStripFrac * pendingH, Math.max(0f, pendingH - pendingVh));
                mPendingStripFrac = 0f;
            }
        }
        // Fill-width mode: every page fills the canvas using its own width, so
        // a small page is full-width the moment it scrolls into view instead of
        // appearing narrow and jumping big near the middle. Pan is carried so
        // pointer-anchored / trigger-drag zoom works in continuous mode too.
        mStripView.setStripFill(mStripSegments, mZoom, mStripOffset, mPanX, mPanY);
        // Keep the per-slot eye images in sync with the pages now on screen.
        refreshStrip3d();
    }

    /** Scrolls the long strip. Positive delta moves down the comic (content
     *  moves up). When the current page leaves the viewport the array slides by
     *  one page: the very same bitmaps are reused, so the seam is invisible. */
    private void scrollContinuous(float delta) {
        if (!isContinuous() || mStripSegments[2] == null) {
            return;
        }
        // A single input frame must never jump over several pages. Very large
        // deltas (fast stick + high zoom) used to overshoot and bounce back,
        // which looked like random up-jumps. Cap each frame to 30% viewport.
        final float vh = mStripView.getHeight();
        final float maxStep = Math.max(48f, vh * 0.30f);
        mStripOffset += Math.max(-maxStep, Math.min(maxStep, delta));
        // At most one seam per frame: crossing several in one tick forces
        // repeated array shifts and visible jumps.
        for (int guard = 0; guard < 1; guard++) {
            float curH = mStripView.scaledHeight(2);
            if (curH <= 0f) {
                break;
            }
            if (mStripOffset >= curH) {
                if (mIndex + 1 >= pageTotal()) {
                    chapterLoadingGuard();
                    if (hasChapter(mChapterIndex + 1) && !mChapterLoading) {
                        advanceChapter(1);
                        return;
                    }
                    mStripOffset = Math.max(0f, curH - Math.max(0f, vh));
                    break;
                }
                if (mIndex + 1 >= mPages.size()) {
                    // Next page is downloading - hold at the seam, don't jump
                    // to the next chapter and don't bounce off the page bottom.
                    mStripOffset = curH;
                    loadStripNeighbours(mStripGeneration);
                    break;
                }
                if (isVideoIndex(mIndex + 1)) {
                    mStripOffset = Math.max(0f, curH - Math.max(0f, vh));
                    break;
                }
                // Never advance onto a neighbour that is still decoding. Hold
                // just past the bottom seam instead of clamping a whole viewport
                // back to the current page's bottom: clamping made a held stick
                // oscillate ("scrolls down then rolls back"). Once the neighbour
                // decodes the same delta crosses the seam smoothly.
                Bitmap next = mStripSegments[3];
                if (next == null || next.isRecycled()) {
                    mStripOffset = curH + 0.001f;
                    loadStripNeighbours(mStripGeneration);
                    break;
                }
                mStripOffset -= curH;
                shiftStrip(1);
            } else if (mStripOffset < 0f) {
                if (mIndex - 1 < 0) {
                    chapterLoadingGuard();
                    if (hasChapter(mChapterIndex - 1) && !mChapterLoading) {
                        advanceChapter(-1);
                        return;
                    }
                    mStripOffset = 0f;
                    break;
                }
                if (isVideoIndex(mIndex - 1)) {
                    mStripOffset = 0f;
                    break;
                }
                // Check BEFORE shifting: shifting first and then discovering
                // the page is undecoded used to snap the offset to zero and
                // yank the picture back to the top (the "upward jump").
                Bitmap prev = mStripSegments[1];
                if (prev == null || prev.isRecycled()) {
                    // Hold just above the seam, NOT at the current page's top:
                    // snapping to 0 made the next frame (once the neighbour
                    // decoded) cross the seam with a full frame of accumulated
                    // delta and land on the previous page's TOP - the reported
                    // up-scroll jump. Holding here keeps the view at the seam
                    // so the crossing lands on the previous page's tail.
                    mStripOffset = -0.001f;
                    Log.i(TAG, "continuous up-hold at seam index=" + mIndex
                            + " prev decoding");
                    loadStripNeighbours(mStripGeneration);
                    break;
                }
                float prevH = mStripView.scaledHeight(1);
                if (prevH > 0f) {
                    // After the shift the previous page IS the current page and
                    // the viewport sits near its BOTTOM: the offset must be a
                    // large POSITIVE value (prevH + offset). Clamping it to <= 0
                    // snapped every up-crossing to the previous page's TOP, and
                    // holding the stick chained one top-jump per page backwards.
                    mStripOffset = Math.max(0f, Math.min(prevH, mStripOffset + prevH));
                }
                shiftStrip(-1);
            }
        }
        mStripView.setOffset(mStripOffset);
        mMainHandler.removeCallbacks(mChapterSaveTick);
        mMainHandler.postDelayed(mChapterSaveTick, 500);
    }

    /** Thumbstick scrolling is expressed in CONTENT pixels so one notch always
     *  moves the same amount of comic (e.g. one line of dialogue) regardless of
     *  canvas or image zoom. scrollContinuous() itself takes VIEW pixels. */
    private void scrollContinuousStick(float deltaContent) {
        float scale;
        if (mStripSegments[2] != null && mStripView.getWidth() > 0) {
            // Fill-width mode: content pixels map via this page's own fill scale.
            scale = (mStripView.getWidth() / (float) mStripSegments[2].getWidth()) * mZoom;
        } else {
            scale = mStripScale * mZoom;
        }
        if (scale <= 0.001f) {
            scale = 1f;
        }
        scrollContinuous(deltaContent * scale);
    }

    /** Same compensation for the non-strip vertical mode (mScrollY is in view
     *  pixels while the image is drawn through a Matrix). */
    private float imageScaleFactor() {
        if (mDisplayWidth <= 0 || mPageImage.getWidth() <= 0) {
            return 1f;
        }
        return Math.max(0.05f,
                (mPageImage.getWidth() / (float) mDisplayWidth) * mZoom);
    }

    private boolean isVideoIndex(int index) {
        return index >= 0 && index < mPages.size()
                && MangaSettings.hasExtension(mPages.get(index).getName(),
                        mSettings.videoExtensions());
    }

    /** Slides the five-page window by one page without reloading the visible
     *  bitmaps. Only the new far end needs decoding. */
    private void shiftStrip(int delta) {
        if (delta > 0) {
            for (int i = 0; i < 4; i++) {
                mStripSegments[i] = mStripSegments[i + 1];
            }
            mStripSegments[4] = null;
            mIndex++;
        } else {
            for (int i = 4; i > 0; i--) {
                mStripSegments[i] = mStripSegments[i - 1];
            }
            mStripSegments[0] = null;
            mIndex--;
        }
        mCurrent = mStripSegments[2];
        mPageCounter.setText(counterText());
        notifyTrayProgress();
        if (mSettings.bool(MangaSettings.PROGRESS_ENABLED)) {
            progressPrefs().edit().putInt(pageProgressKey(), mIndex).apply();
        }
        saveChapterProgress();
        applyDisplaySettings();
        // Recompute the width-anchored scale NOW, together with the matching
        // offset rescale in updateStripTransform(). Keeping the old scale here
        // left the new current page drawn at the wrong width until a neighbour
        // decode happened to trigger updateStripTransform() seconds later -
        // the visible jump when up-scrolling across pages of different widths.
        updateStripTransform();
        preloadNext();
        loadStripNeighbours(mStripGeneration);
        Log.i(TAG, "continuous shift to " + (mIndex + 1) + "/" + mPages.size()
                + " offset=" + mStripOffset + " scale=" + mStripScale
                + " curW=" + (mStripSegments[2] != null ? mStripSegments[2].getWidth() : 0));
    }

    // ---------------------------------------------------------- settings

    private void applyDisplaySettings() {
        if (mRootView != null) {
            mRootView.setBackgroundColor(mSettings.backgroundColor());
            mRootView.setKeepScreenOn(mSettings.bool(MangaSettings.READER_KEEP_AWAKE));
        }
        if (mBrightnessOverlay != null) {
            int brightness = mSettings.integer(MangaSettings.READER_BRIGHTNESS);
            mBrightnessOverlay.setAlpha(Math.max(0f, Math.min(0.8f,
                    (100 - brightness) / 100.0f * 0.8f)));
        }
        if (mPageCounter != null) {
            mPageCounter.setVisibility(mSettings.bool(MangaSettings.READER_SHOW_PAGE_NUMBER)
                    && !mStereoLayerOn ? VISIBLE : GONE);
        }
        // READER_RENDER_SCALE may have changed: re-evaluate the resample.
        applyImageTransform();
        // 3D preferences may have changed while the settings panel was open.
        final boolean was3d = m3dEnabled;
        final int old3dMode = m3dMode;
        final float old3dStrength = m3dStrength;
        reload3dSettings();
        final boolean same3d = was3d == m3dEnabled && old3dMode == m3dMode
                && Math.abs(old3dStrength - m3dStrength) < 1e-4f;
        if (!same3d) {
            if (m3dEnabled && m3dExecutor != null) {
                m3dExecutor.execute(() -> Manga3DDepth.prepare(getContext()));
            }
            // Cached pairs were built with the previous mode/strength.
            dropStereoCache();
            if (m3dEnabled && mCurrent != null && !mCurrent.isRecycled()) {
                schedule3dForCurrent(mCurrent);
            } else if (!m3dEnabled && isContinuous()) {
                refreshStrip3d();
            }
        }
    }

    private void applyImageTransform() {
        if (isContinuous()) {
            updateStripTransform();
            return;
        }
        float bw = mDisplayWidth;
        float bh = mDisplayHeight;
        float vw = (mTiledPage && mStripView.getWidth() > 0)
                ? mStripView.getWidth() : mPageImage.getWidth();
        float vh = (mTiledPage && mStripView.getHeight() > 0)
                ? mStripView.getHeight() : mPageImage.getHeight();
        if (bw <= 0 || bh <= 0 || vw <= 0 || vh <= 0) {
            return;
        }
        int mode = mSettings.integer(MangaSettings.READER_SCALE);
        int direction = mSettings.integer(MangaSettings.READER_DIRECTION);
        float sx;
        float sy;
        if (direction == 2) {
            sx = sy = vw / bw;
        } else {
            switch (mode) {
                case 1:
                    sx = vw / bw;
                    sy = vh / bh;
                    break;
                case 2:
                    sx = sy = Math.max(vw / bw, vh / bh);
                    break;
                case 3:
                    sx = sy = 1.0f;
                    break;
                default:
                    sx = sy = Math.min(vw / bw, vh / bh);
                    break;
            }
        }
        sx *= mZoom;
        sy *= mZoom;
        float dx = (vw - bw * sx) / 2.0f;
        float dy = (vh - bh * sy) / 2.0f;
        if (direction == 2) {
            dy = Math.max(vh - bh * sy, Math.min(0.0f, -mScrollY));
            if (vh >= bh * sy) {
                dy = (vh - bh * sy) / 2.0f;
            }
        }
        // Pan a zoomed picture, clamped so the image can never be dragged
        // completely off screen (max pan = half the overflow on each side).
        float maxPanX = Math.max(0f, (bw * sx - vw) / 2.0f);
        float maxPanY = Math.max(0f, (bh * sy - vh) / 2.0f);
        mPanX = Math.max(-maxPanX, Math.min(maxPanX, mPanX));
        mPanY = Math.max(-maxPanY, Math.min(maxPanY, mPanY));
        dx += mPanX;
        dy += mPanY;
        // Whole-pixel translation. With a fractional offset the bilinear tap
        // blends a different pair of rows/columns on every scroll frame, which
        // is what makes edges wobble at 1:1 and the whole page shimmer when
        // zoomed out. Rounding pins the picture to the device pixel grid.
        dx = Math.round(dx);
        dy = Math.round(dy);
        // When a prefiltered copy is on the ImageView, compensate its smaller
        // pixel size so the on-screen geometry is unchanged.
        float shownK = (!mTiledPage && mShownK > 0.05f && mShownK <= 1.0f) ? mShownK : 1.0f;
        mMatrix.setScale(sx / shownK, sy / shownK);
        mMatrix.postTranslate(dx, dy);
        if (mTiledPage) {
            mStripView.setTileMatrix(mMatrix);
        } else {
            mPageImage.setImageMatrix(mMatrix);
        }
        if (!mTiledPage) {
            schedulePrescale(sx);
        }
        // While stereo is on the page is painted by StereoLayerView, which
        // records mMatrix into a hardware display list when it is invalidated.
        // Updating the matrix alone leaves that display list untouched, so the
        // new geometry only showed up after the next page turn re-recorded it.
        invalidateStereo();
    }

    /** Forces the stereo painter to re-record its display list (it reads
     *  mMatrix and the page offset at record time, not at replay time). */
    private void invalidateStereo() {
        if (mStereoDraw && mStereoView != null
                && mStereoView.getVisibility() == View.VISIBLE) {
            mStereoView.invalidate();
        }
    }

    /** Keeps the ImageView's bitmap close to the number of pixels it actually
     *  covers. Same idea as Aves/Glide decoding at display size: a page drawn
     *  at 1/3 of its resolution is resampled by the GPU with a plain bilinear
     *  tap, which skips source pixels and crawls while anything moves. A CPU
     *  resample with our step-halving filter (MangaImageDecoder.scaleFiltered)
     *  removes the aliasing before it reaches the sampler. */
    private void schedulePrescale(float scale) {
        if (mDestroyed || isContinuous() || mTiledPage) {
            return;
        }
        // The page is drawn into a surface whose pixel size is textureWidth(),
        // which is not the same thing as the pixels the panel covers on screen.
        // Resampling to the screen's pixel count means the canvas ends up
        // drawing the copy at 1:1, so the compositor has nothing left to shrink
        // and its single bilinear tap never has to skip a source pixel.
        float want = Math.max(0.02f, scale * panelScreenShare());
        if (Math.abs(want - mPrescaleWanted) > 0.01f) {
            mPrescaleWanted = want;
            mMainHandler.removeCallbacks(mPrescaleTask);
            mMainHandler.postDelayed(mPrescaleTask, 160L);
        }
    }

    /** Screen pixels per surface pixel of the reader panel.
     *
     *  <p>The widget surface is exactly {@code textureWidth()} px wide, so its
     *  canvas is not the screen: at 1x the texture is already sized to the
     *  panel's on-screen footprint and this is 1, on an oversampled panel it is
     *  below 1. Pre-scaled copies have to target the screen, not the canvas -
     *  a copy sized to the canvas instead gets shrunk a second time by the
     *  compositor's one bilinear tap, which is exactly the softness (and the
     *  edge crawl that never goes away) seen at 1x. */
    private float panelScreenShare() {
        if (mWidgetPlacement == null) {
            return 1.0f;
        }
        final float texW = mWidgetPlacement.textureWidth();
        if (texW <= 0.0f) {
            return 1.0f;
        }
        final float share = MangaPanelScale.screenFootprintPx(mWidgetPlacement) / texW;
        return (share > 0.05f && share < 8.0f) ? share : 1.0f;
    }

    private void prescalePageNow() {
        if (mDestroyed || isContinuous() || mTiledPage) {
            return;
        }
        final Bitmap full = mCurrent;
        if (full == null || full.isRecycled() || mDisplayWidth <= 0) {
            return;
        }
        final float want = mPrescaleWanted;
        if (want >= 0.92f) {
            if (mShownK < 0.99f) {
                showOnPageImage(full);
                applyImageTransform();
            }
            return;
        }
        // Snap to within ~1.5% of the exact target instead of rounding UP: the
        // old ceil() could leave the copy up to 6% wider than the panel
        // texture, and the compositor then had to shrink it once more. At 1:1
        // that extra downscale is exactly the softness that is visible.
        float q = (float) Math.round(want * 32f) / 32f;
        if (q < 0.0625f) {
            q = 0.0625f;
        }
        if (q >= 1f) {
            return;
        }
        final int tw = Math.max(48, Math.round(mDisplayWidth * q));
        final int th = Math.max(1, Math.round(mDisplayHeight * q));
        if (tw >= full.getWidth()) {
            return;
        }
        if (Math.abs(mShownK - q) < 0.03f) {
            return;
        }
        final int generation = mLoadGeneration;
        final float k = tw / (float) full.getWidth();
        mExecutor.execute(() -> {
            Bitmap scaled = null;
            try {
                scaled = MangaImageDecoder.scaleFiltered(full, tw, th);
            } catch (Throwable ignored) {
                // OOM: stay on the full-resolution bitmap.
            }
            if (scaled == null || scaled == full || scaled.isRecycled()) {
                return;
            }
            final Bitmap result = scaled;
            mMainHandler.post(() -> {
                if (mDestroyed || generation != mLoadGeneration || mCurrent != full
                        || isContinuous() || mTiledPage || mPageImage == null) {
                    return;
                }
                showOnPageImage(result, k);
                applyImageTransform();
            });
        });
    }

    private void applyTransition() {
        int type = mSettings.integer(MangaSettings.READER_TRANSITION);
        int direction = mSettings.integer(MangaSettings.READER_DIRECTION);
        Animation animation = null;
        if (type == 1) {
            animation = new AlphaAnimation(0.3f, 1.0f);
            animation.setDuration(220);
        } else if (type == 2) {
            float offset = direction == 1 ? 0.12f : -0.12f;
            animation = new TranslateAnimation(
                    Animation.RELATIVE_TO_SELF, offset, Animation.RELATIVE_TO_SELF, 0f,
                    Animation.RELATIVE_TO_SELF, 0f, Animation.RELATIVE_TO_SELF, 0f);
            animation.setDuration(220);
        }
        if (animation != null && mStage != null) {
            mStage.startAnimation(animation);
        }
    }

    private void scheduleAuto() {
        cancelAuto();
        if (mDestroyed || !mSettings.bool(MangaSettings.READER_AUTO_ADVANCE)
                || mPages.isEmpty() || isVideoPage()) {
            return;
        }
        int seconds = Math.max(2, mSettings.integer(MangaSettings.READER_AUTO_ADVANCE_SEC));
        mMainHandler.postDelayed(mAutoTick, seconds * 1000L);
        notifyTrayAuto(true);
    }

    private void cancelAuto() {
        mMainHandler.removeCallbacks(mAutoTick);
        notifyTrayAuto(false);
    }

    private void onAutoTick() {
        if (mDestroyed || !isVisible() || !mSettings.bool(MangaSettings.READER_AUTO_ADVANCE)) {
            return;
        }
        int current = mChapterProvider != null ? currentRemoteIndex() : mIndex;
        if (current + 1 < pageTotal()) {
            if (mChapterProvider != null) {
                requestRemotePage(current + 1);
            } else {
                requestPage(mIndex + 1);
            }
            if (mIndex + 1 >= mPages.size()) {
                // Target still downloading; wait for it instead of falling
                // through to the next chapter or declaring "last page".
                return;
            }
        } else if (mChapterDirs != null && mChapterIndex + 1 < mChapterDirs.size()) {
            advanceChapter(1);
        } else {
            notifyTrayAuto(false);
            showHint("已到最后一页");
        }
    }

    private void notifyTrayAuto(boolean active) {
        Context context = getContext();
        if (context instanceof VRBrowserActivity) {
            TrayWidget tray = ((VRBrowserActivity) context).getTray();
            if (tray != null) {
                tray.setReaderAutoActive(active);
            }
        }
    }

    private boolean isVideoPage() {
        return mIndex >= 0 && mIndex < mPages.size()
                && MangaSettings.hasExtension(mPages.get(mIndex).getName(),
                mSettings.videoExtensions());
    }

    private boolean usingExo() {
        return mExoPlayer != null;
    }

    private boolean hasVideoEngine() {
        return mExoPlayer != null || mMediaPlayer != null;
    }

    private int videoPositionMs() {
        try {
            if (mExoPlayer != null) return (int) Math.max(0L, mExoPlayer.getCurrentPosition());
            if (mMediaPlayer != null) return mMediaPlayer.getCurrentPosition();
        } catch (Exception ignored) { }
        return 0;
    }

    private int videoDurationMs() {
        try {
            if (mExoPlayer != null) {
                long d = mExoPlayer.getDuration();
                return d > 0 && d != androidx.media3.common.C.TIME_UNSET ? (int) d : -1;
            }
            if (mMediaPlayer != null) return mMediaPlayer.getDuration();
        } catch (Exception ignored) { }
        return -1;
    }

    private boolean videoEnginePlaying() {
        try {
            if (mExoPlayer != null) return mExoPlayer.isPlaying();
            return mMediaPlayer != null && mMediaPlayer.isPlaying();
        } catch (Exception ignored) {
            return false;
        }
    }

    private void videoSeekTo(int positionMs) {
        try {
            if (mExoPlayer != null) {
                mExoPlayer.seekTo(positionMs);
            } else if (mMediaPlayer != null) {
                mMediaPlayer.seekTo(positionMs);
            }
        } catch (Exception ignored) { }
    }

    private void videoPause() {
        try {
            if (mExoPlayer != null) {
                mExoPlayer.pause();
            } else if (mMediaPlayer != null) {
                mMediaPlayer.pause();
            }
        } catch (Exception ignored) { }
    }

    private void videoStart() {
        try {
            if (mExoPlayer != null) {
                mExoPlayer.play();
            } else if (mMediaPlayer != null) {
                startPreparedVideo(mMediaPlayer);
            }
        } catch (Exception ignored) { }
    }

    private boolean isPortraitPage(File file) {
        if (file == null) {
            return false;
        }
        int[] cached = MangaImageDecoder.cachedDimensions(file);
        if (cached != null && cached.length >= 2 && cached[0] > 0 && cached[1] > 0) {
            return cached[1] >= cached[0];
        }
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        if (!MangaImageDecoder.decodeBounds(file, bounds) || bounds.outWidth <= 0
                || bounds.outHeight <= 0) {
            return false;
        }
        return bounds.outHeight >= bounds.outWidth;
    }

    private boolean isPortraitIndex(int index) {
        return index >= 0 && index < mPages.size() && !isVideoIndex(index)
                && isPortraitPage(mPages.get(index));
    }

    /** Mirrors decodeDisplay(): only two consecutive portrait stills form a
     *  two-page spread. Landscape pages and videos are always single pages. */
    private boolean startsTwoPageSpread(int index) {
        return mDoublePage && !isContinuous()
                && isPortraitIndex(index) && isPortraitIndex(index + 1);
    }

    /** Anchors of the ACTUAL displayed page groups. Example:
     *  P,P,L,P,P,P -> anchors 0(P+P),2(L),3(P+P),5(P single).
     *  Paging must move between anchors, never to the second page of a spread:
     *  going back from the landscape page at 2 returns to anchor 0, not 1. */
    private int[] pageGroupAnchors() {
        // Memoised: this is O(pages) and every isPortraitPage() call may decode
        // a page's bounds, so recomputing on every page turn made a 65-page
        // folder decode all its headers again and again (5 s+ freezes).
        if (mAnchorCache != null && mAnchorCacheSize == mPages.size()
                && mAnchorCacheDouble == (mDoublePage && !isContinuous())) {
            return mAnchorCache;
        }
        ArrayList<Integer> list = new ArrayList<>();
        if (mPages.isEmpty()) {
            mAnchorCache = new int[0];
            mAnchorCacheSize = 0;
            mAnchorCacheDouble = mDoublePage && !isContinuous();
            return mAnchorCache;
        }
        int index = 0;
        while (index < mPages.size()) {
            list.add(index);
            index += startsTwoPageSpread(index) ? 2 : 1;
        }
        int[] anchors = new int[list.size()];
        for (int i = 0; i < anchors.length; i++) {
            anchors[i] = list.get(i);
        }
        mAnchorCache = anchors;
        mAnchorCacheSize = mPages.size();
        mAnchorCacheDouble = mDoublePage && !isContinuous();
        return anchors;
    }

    private int pageGroupAnchorFor(int index, int[] anchors) {
        if (anchors == null || anchors.length == 0) {
            return index;
        }
        int anchor = anchors[0];
        for (int a : anchors) {
            if (a > index) break;
            anchor = a;
        }
        return anchor;
    }

    private int pageGroupPosition(int anchor, int[] anchors) {
        for (int i = 0; i < anchors.length; i++) {
            if (anchors[i] == anchor) return i;
        }
        return -1;
    }

    // ------------------------------------------------------------ controls

    public void pageDelta(int delta) {
        int direction = mSettings.integer(MangaSettings.READER_DIRECTION);
        if (direction == 1) {
            delta = -delta;
        }
        chapterLoadingGuard();
        if (mChapterProvider != null) {
            pageDeltaRemote(delta);
            return;
        }
        // Double-page mode is GROUP-based, not stride-based. Two consecutive
        // portrait pages are one displayed group; a landscape page is its own
        // group. Turning pages moves to the previous/next GROUP anchor, so a
        // backward turn from a landscape page returns to the whole portrait
        // spread before it instead of landing on its second page.
        if (delta != 0 && mDoublePage && !isContinuous() && !isVideoPage()
                && !mPages.isEmpty()) {
            int[] anchors = pageGroupAnchors();
            int currentAnchor = pageGroupAnchorFor(mIndex, anchors);
            int pos = pageGroupPosition(currentAnchor, anchors);
            int targetAnchor;
            if (pos >= 0 && delta > 0) {
                targetAnchor = pos + 1 < anchors.length
                        ? anchors[pos + 1] : pageTotal();
            } else if (pos > 0) {
                targetAnchor = anchors[pos - 1];
            } else {
                targetAnchor = -1;
            }
            delta = targetAnchor - mIndex;
        }
        // If the user scrubbed to a page that is still downloading, turns must
        // continue from THAT page, not from the last one that happened to be
        // decoded (which made "previous" jump to an unrelated earlier image).
        int base = mPendingTargetPage >= 0 ? mPendingTargetPage : mIndex;
        int target = base + delta;
        chapterLoadingGuard();
        Log.i(TAG, "pageDelta target=" + target + " base=" + base + " pages=" + mPages.size()
                + " chapters=" + (mChapterDirs == null ? 0 : mChapterDirs.size())
                + " chapterIndex=" + mChapterIndex + " loading=" + mChapterLoading);
        int total = pageTotal();
        if (mChapterDirs != null && mChapterDirs.size() > 1) {
            // Only cross chapters at the REAL end of the chapter. A page that
            // is part of this chapter but still downloading must be waited for,
            // not mistaken for the chapter boundary (the old bug: partial
            // folder of 8 -> turning past page 8 jumped to the next chapter).
            if (target >= total) {
                Log.i(TAG, "pageDelta -> next chapter");
                advanceChapter(1);
                return;
            }
            if (target < 0) {
                Log.i(TAG, "pageDelta -> previous chapter");
                advanceChapter(-1);
                return;
            }
        }
        requestPage(target);
    }

    /**
     * Page turn for an ONLINE chapter (SMB / 115 / source).
     *
     * mPages only holds the pages that have landed, and they land in download
     * order ("the page you opened first, then outwards"), so a list POSITION is
     * not a page NUMBER. Turning in position space was the reason "previous"
     * left the chapter - after entering at the end, the only landed page sits
     * at position 0, so delta -1 was read as "before page 1" and skipped to the
     * previous chapter (= the beginning of the book) - while "next" fetched
     * page 2 of 184. Both directions are computed in page numbers here.
     */
    private void pageDeltaRemote(int delta) {
        int base = mPendingTargetPage >= 0 ? mPendingTargetPage : currentRemoteIndex();
        int target = base + delta;
        int total = pageTotal();
        Log.i(TAG, "pageDelta(remote) base=" + base + " target=" + target
                + " total=" + total + " known=" + mPageTotal + " landed=" + mPages.size());
        // Cross a chapter boundary only when the chapter's real page count is
        // known. Before the downloader reports it, pageTotal() is just "how
        // many pages happen to be on disk", so page 184 of a 184 page chapter
        // would look like it is past the end and skip a whole chapter.
        if (mChapterDirs != null && mChapterDirs.size() > 1 && mPageTotal > 0) {
            if (target >= total) {
                Log.i(TAG, "pageDelta -> next chapter");
                advanceChapter(1);
                return;
            }
            if (target < 0) {
                Log.i(TAG, "pageDelta -> previous chapter");
                advanceChapter(-1);
                return;
            }
        }
        requestRemotePage(target);
    }

    /** Shows the page with this SERVER page number, fetching it if it is not
     *  on disk yet (and remembering the intent so it is displayed the moment
     *  the download lands). */
    private void requestRemotePage(int remote) {
        if (remote < 0) {
            return;
        }
        int position = positionOfRemotePage(remote);
        if (position >= 0) {
            mPendingTargetPage = -1;
            mOpenAtChapterEnd = false;
            showPage(position);
            return;
        }
        if (mPageTotal > 0 && remote >= mPageTotal) {
            return;
        }
        mPendingTargetPage = remote;
        mRequestedPage = -1;
        mOpenAtChapterEnd = false;
        showLoading("加载第 " + (remote + 1) + " 张…", -1, -1, -1, -1);
        requestSinglePage(remote);
    }

    public void cycleScale() {
        int value = (mSettings.integer(MangaSettings.READER_SCALE) + 1) % 4;
        mSettings.put(MangaSettings.READER_SCALE, value);
        mZoom = 1.0f;
        applyImageTransform();
        String[] names = {"适应屏幕", "拉伸填满", "居中裁剪", "原始尺寸"};
        showHint("缩放模式：" + names[value]);
    }

    public void cycleDirection() {
        int value = (mSettings.integer(MangaSettings.READER_DIRECTION) + 1) % 3;
        mSettings.put(MangaSettings.READER_DIRECTION, value);
        mScrollY = 0.0f;
        mStripOffset = 0.0f;
        if (value == 2 && mDoublePage) {
            mDoublePage = false;
            mSettings.put(MangaSettings.READER_DOUBLE_PAGE, false);
        }
        // Continuous mode has its own canvas aspect (1:1 by default).
        reapplyCanvasSize();
        String[] names = {"从左到右", "从右到左", "纵向连续"};
        showHint("阅读方向：" + names[value]);
        if (!mPages.isEmpty()) {
            showPage(mIndex);
        }
    }

    public void cycleBrightness() {
        int[] levels = {40, 60, 80, 100};
        int current = mSettings.integer(MangaSettings.READER_BRIGHTNESS);
        int next = levels[0];
        for (int i = 0; i < levels.length; i++) {
            if (levels[i] == current) {
                next = levels[(i + 1) % levels.length];
                break;
            }
        }
        mSettings.put(MangaSettings.READER_BRIGHTNESS, next);
        applyDisplaySettings();
        showHint("亮度：" + next + "%");
    }

    public void toggleAutoAdvance() {
        boolean value = !mSettings.bool(MangaSettings.READER_AUTO_ADVANCE);
        mSettings.put(MangaSettings.READER_AUTO_ADVANCE, value);
        cancelAuto();
        if (value) {
            scheduleAuto();
        }
        showHint(value ? "自动翻页：开" : "自动翻页：关");
    }

    /** Jump straight to a 0-based page, used by the tray scrubber. For an
     *  online chapter the scrubber's value is a SERVER page number. */
    public void jumpToPage(int index) {
        if (mPages.isEmpty()) {
            return;
        }
        restartPrefetchFrom(index);
        if (mChapterProvider != null) {
            requestRemotePage(index);
            return;
        }
        requestPage(index);
    }

    /**
     * A slide on the progress bar defines a NEW reading origin: whatever was
     * being read ahead for the old position is useless. Drop the in-memory
     * read-ahead queue, cancel queued page downloads and tell the chapter
     * downloader to continue from [page] instead, so the transfer stops
     * feeding pages the user has just skipped over.
     */
    private void restartPrefetchFrom(int page) {
        if (page < 0) {
            return;
        }
        clearFetchQueue();
        mPrefetchInFlight.clear();
        if (mNeighbourPreload != null) {
            mMainHandler.removeCallbacks(mNeighbourPreload);
            mNeighbourPreload = null;
        }
        if (!mPages.isEmpty()) {
            // Cancelled loads are re-created from the new page by showPage().
            for (String key : new ArrayList<>(mPendingPages.keySet())) {
                mPendingPages.remove(key).cancelled = true;
            }
            mPreloadExecutor.getQueue().clear();
        }
        if (mChapterProvider != null) {
            mChapterProvider.restartPrefetch(mChapterIndex, page);
        }
        Log.i(TAG, "prefetch re-anchored at page " + page);
    }

    /** Shows [index] if it is already on disk. If it belongs to the chapter but
     *  has not downloaded yet, remember it and wait for that page to land
     *  instead of mistaking the partial folder for a chapter boundary. */
    private void requestPage(int index) {
        int total = pageTotal();
        if (index < 0 || index >= total) {
            return;
        }
        if (index < mPages.size()) {
            mPendingTargetPage = -1;
            showPage(index);
        } else {
            // This page belongs to the chapter but has not landed yet. Fetch
            // it explicitly: the background downloader may be working on a
            // far-away page and would otherwise keep the user waiting forever.
            mPendingTargetPage = index;
            showLoading("加载第 " + (index + 1) + " 张…", -1, -1, -1, -1);
            requestSinglePage(index);
            chapterLoadingGuard();
        }
    }

    private void notifyTrayProgress() {
        Context context = getContext();
        if (!(context instanceof VRBrowserActivity)) {
            return;
        }
        TrayWidget tray = ((VRBrowserActivity) context).getTray();
        if (tray == null) {
            return;
        }
        int chapterCount = mChapterDirs == null ? 1 : mChapterDirs.size();
        tray.updateReaderProgress(mChapterProvider != null ? currentRemoteIndex() : mIndex,
                pageTotal(), mChapterIndex, chapterCount);
    }

    public void openGotoDialog() {
        if (mPages.isEmpty()) {
            return;
        }
        // The dialog is a normal overlay and would be cut in half by the stereo
        // seam, so step out of 3D for as long as it is open.
        if (mStereoLayerOn) {
            mStereoPaused = true;
            clearStereoVisual();
        }
        mGotoDialog.setVisibility(VISIBLE);
        mGotoInput.setText(String.valueOf(currentRemoteIndex() + 1));
        mGotoInput.setHint("1 - " + pageTotal());
        mGotoInput.requestFocus();
        mGotoInput.selectAll();
    }

    /** Closes the jump dialog and restores the stereo view it stepped out of. */
    private void hideGotoDialog() {
        if (mGotoDialog != null) {
            mGotoDialog.setVisibility(GONE);
        }
        if (!mStereoPaused) {
            return;
        }
        mStereoPaused = false;
        if (m3dEnabled && mCurrent != null && !mCurrent.isRecycled()) {
            schedule3dForCurrent(mCurrent);
        }
    }

    private void confirmGoto() {
        try {
            int page = Integer.parseInt(mGotoInput.getText().toString().trim());
            if (page >= 1 && page <= pageTotal()) {
                hideGotoDialog();
                restartPrefetchFrom(page - 1);
                if (mChapterProvider != null) {
                    requestRemotePage(page - 1);
                } else {
                    requestPage(page - 1);
                }
            } else {
                Toast.makeText(getContext(), "页码范围 1 - " + pageTotal(),
                        Toast.LENGTH_SHORT).show();
            }
        } catch (NumberFormatException e) {
            Toast.makeText(getContext(), "请输入页码", Toast.LENGTH_SHORT).show();
        }
    }

    private void handleTap(float x) {
        if (isVideoPage()) {
            toggleVideoPlay();
            return;
        }
        if (!mSettings.bool(MangaSettings.READER_TAP_ZONES)) {
            return;
        }
        float third = (mStage != null ? mStage.getWidth() : getWidth()) / 3.0f;
        if (x < third) {
            pageDelta(-1);
        } else if (x > third * 2.0f) {
            pageDelta(1);
        } else if (mPageCounter != null) {
            // Persist the toggle. applyDisplaySettings() runs on every page and
            // on every reopen, so a visibility that only lived in the View was
            // reset to "shown" immediately - the setting was never written.
            final boolean show = mPageCounter.getVisibility() != VISIBLE;
            mSettings.put(MangaSettings.READER_SHOW_PAGE_NUMBER, show);
            mPageCounter.setVisibility(show && !mStereoLayerOn ? VISIBLE : GONE);
            showHint(show ? "显示页码（点中间可隐藏）" : "已隐藏页码（点中间可显示）");
        }
    }

    private boolean isVideoPlaying() {
        return mVideoPrepared && videoEnginePlaying();
    }

    // ----------------------------------------------------- double page / joystick

    /** Toggles two-up reading. Double-page spreads and the vertical long strip
     *  are mutually exclusive: enabling it leaves continuous mode and starts
     *  again in the default left-to-right direction. */
    public void toggleDoublePage() {
        mDoublePage = !mDoublePage;
        mSettings.put(MangaSettings.READER_DOUBLE_PAGE, mDoublePage);
        boolean leftContinuous = false;
        if (mDoublePage && mSettings.integer(MangaSettings.READER_DIRECTION) == 2) {
            mSettings.put(MangaSettings.READER_DIRECTION, 0);
            mScrollY = 0f;
            mStripOffset = 0f;
            clearStripSegments();
            mStripView.clearTiles();
            leftContinuous = true;
            showHint("双页：开（已退出连续模式，从左到右）");
        } else {
            showHint(mDoublePage ? "双页：开" : "双页：关");
        }
        // Rebuilding the SurfaceTexture causes a visible flash. Only do it when
        // the reading MODE actually changed (and with it the canvas aspect).
        if (leftContinuous) {
            reapplyCanvasSize();
        }
        if (!mPages.isEmpty()) {
            showPage(mIndex);
        }
    }

    // --------------------------------------------------- external control API

    /** Called from the Activity with the VR pointer position in widget
     *  coordinates. Used as the anchor for pointer-centred image zoom. */
    public void onPointerPosition(float x, float y) {
        mPointerX = x;
        mPointerY = y;
        // Activity forwards other widgets' coordinates too; dispatch establishes pointer ownership.
        if (mVideoPointerInWidget) {
            updateVideoPointer(x - getBorderWidth(), y - getBorderWidth());
        }
    }

    @Override
    public boolean dispatchHoverEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_HOVER_EXIT) {
            mVideoPointerInWidget = false;
            mVideoPointerX = mVideoPointerY = -1f;
            // Delay hiding: a controller ray crossing between the video and the
            // bar (or flicking past) used to hide the bar instantly, making the
            // seek bar impossible to click. Keep it up for a full second.
            scheduleVideoBarHide();
        } else {
            mVideoPointerInWidget = true;
            // Show immediately - the hide delay must not slow down reveal.
            mMainHandler.removeCallbacks(mHideVideoBarRunnable);
            updateVideoPointer(event.getX(), event.getY());
        }
        // Observe the widget's event, not child hover exits when crossing buttons.
        return super.dispatchHoverEvent(event);
    }

    private void scheduleVideoBarHide() {
        mMainHandler.removeCallbacks(mHideVideoBarRunnable);
        // While the user is dragging the seek bar, never auto-hide.
        if (mVideoSeekDragging) {
            return;
        }
        mMainHandler.postDelayed(mHideVideoBarRunnable, VIDEO_BAR_HIDE_DELAY_MS);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        mVideoPointerInWidget = event.getActionMasked() != MotionEvent.ACTION_CANCEL;
        updateVideoPointer(event.getX(), event.getY());
        boolean handled = super.dispatchTouchEvent(event);
        if (event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
            mVideoSeekDragging = false;
            updateVideoBarVisibility();
        }
        return handled;
    }

    private void updateVideoPointer(float x, float y) {
        if (mStage == null) {
            return;
        }
        mVideoStageOffset.set(0, 0, 0, 0);
        offsetDescendantRectToMyCoords(mStage, mVideoStageOffset);
        mVideoPointerX = x - mVideoStageOffset.left;
        mVideoPointerY = y - mVideoStageOffset.top;
        updateVideoBarVisibility();
    }

    private void updateVideoBarVisibility() {
        if (mVideoBar == null) {
            return;
        }
        boolean inside = mVideoPointerInWidget
                && mVideoRect.contains(mVideoPointerX, mVideoPointerY);
        boolean atBottom = inside && mVideoPointerY >= mVideoRect.bottom - dp(32);
        FrameLayout.LayoutParams barLp = (FrameLayout.LayoutParams) mVideoBar.getLayoutParams();
        boolean overBar = inside && mVideoBar.getVisibility() == VISIBLE
                && mVideoPointerY >= barLp.topMargin;
        boolean shouldShow = isVideoPage() && !mVideoRect.isEmpty()
                && (mVideoSeekDragging || atBottom || overBar);
        if (shouldShow) {
            // Reveal at once and cancel any pending hide.
            mMainHandler.removeCallbacks(mHideVideoBarRunnable);
            showVideoBar(true);
        } else {
            // Do not yank the bar away mid-interaction; let the delayed hide
            // run so the pointer can still reach the seek bar / buttons.
            scheduleVideoBarHide();
        }
    }

    /** TEMPORARY image zoom: scales only the picture content inside a
     *  fixed-size window. showPage() resets mZoom, so the next page is 100%. */
    public void zoomBy(float factor) {
        zoomByAt(factor, mPointerX, mPointerY);
    }

    /** Zoom with an optional anchor. When the VR pointer is inside the
     *  picture, the comic content under the pointer stays fixed (zoom toward
     *  what you are looking at). When it is outside (or unset), fall back to
     *  the original centred zoom. */
    private void zoomByAt(float factor, float anchorX, float anchorY) {
        float vw = (mStage != null && mStage.getWidth() > 0)
                ? mStage.getWidth() : mPageImage.getWidth();
        float vh = (mStage != null && mStage.getHeight() > 0)
                ? mStage.getHeight() : mPageImage.getHeight();
        // The Activity forwards pointer coordinates in WIDGET space. Subtract
        // the border that MotionEventGenerator adds so they match stage space.
        int border = getBorderWidth();
        float px = anchorX - border;
        float py = anchorY - border;
        boolean inside = vw > 0 && vh > 0 && px >= 0 && px <= vw
                && py >= 0 && py <= vh;
        float oldZoom = mZoom;
        float newZoom = clamp(oldZoom * factor, 0.2f, 8.0f);
        if (inside && oldZoom > 0f) {
            // Keep the image point under the pointer fixed. Only the zoom
            // RATIO matters here (the base fit scale cancels out):
            //   newPan = pan + (pointer - centre - pan) * (1 - newZoom/oldZoom)
            float cx = vw / 2f;
            float cy = vh / 2f;
            float ratio = 1f - newZoom / oldZoom;
            mPanX += (px - cx - mPanX) * ratio;
            mPanY += (py - cy - mPanY) * ratio;
            Log.d(TAG, "anchor zoom pointer=" + px + "," + py
                    + " zoom " + oldZoom + "->" + newZoom + " pan=" + mPanX + "," + mPanY);
        } else if (anchorX >= 0) {
            Log.d(TAG, "anchor zoom OUTSIDE pointer=" + px + "," + py
                    + " stage=" + vw + "x" + vh);
        }
        mZoom = newZoom;
        markZoomGesture();
        applyImageTransform();
        showZoomHint("图片缩放：" + Math.round(mZoom * 100) + "%（切页重置）");
    }

    /** Hint text changes force a full widget redraw. Throttle it so a stream
     *  of zoom steps cannot make the picture flicker. */
    private void showZoomHint(String text) {
        long now = System.currentTimeMillis();
        if (now - mLastZoomHint >= 250L) {
            mLastZoomHint = now;
            showHint(text);
        }
    }

    /** Coalesce all resize requests from one frame into a single placement
     *  update. post() applies on the very next frame (visibly immediate), while
     *  a delayed merge made zoom appear to "not take effect" until reopening. */
    private void requestUserScale() {
        if (mScaleUpdatePending) {
            return;
        }
        mScaleUpdatePending = true;
        // Coalesce to ~11 updates/second. Rebuilding the SurfaceTexture on
        // every 50 ms tick is what produced the visible flicker; this keeps
        // zoom responsive while cutting rebuilds by more than half. The
        // final value is always persisted by applyUserScale().
        mMainHandler.postDelayed(mScaleUpdate, 90L);
    }

    /** Zoom rate grows with stick deflection: a light nudge keeps fine
     *  control, a full push zooms about six times faster. */
    private static float zoomRateForMagnitude(float magnitude) {
        float m = Math.min(1.0f, Math.abs(magnitude));
        return 1.0f + 5.0f * m;
    }

    /** Drop any TEMPORARY picture zoom/pan immediately (used when the user
     *  resumes normal thumbstick navigation, even before a page turn). The
     *  persistent canvas scale is intentionally left alone. */
    private void resetTempZoom() {
        if (mZoom <= 1.001f && Math.abs(mPanX) < 0.5f && Math.abs(mPanY) < 0.5f) {
            return;
        }
        mZoom = 1.0f;
        mPanX = 0f;
        mPanY = 0f;
        if (isContinuous()) {
            mStripLastZoom = 1.0f;
            updateStripTransform();
        } else {
            applyImageTransform();
        }
    }

    /** PERSISTENT canvas zoom: resizes the widget itself (worldWidth / width /
     *  height). Saved to prefs, so it survives page changes and restarts. */
    public void scaleCanvasBy(float factor) {
        markZoomGesture();
        setActiveScale(clamp(activeScale() * factor, 0.4f, 3.0f));
        applyUserScale();
        showZoomHint("画布大小：" + Math.round(activeScale() * 100) + "%（"
                + (isContinuous() ? "连续" : "单/双页") + "，持久）");
    }

    /** Re-apply the default placement, window size and image zoom. */
    public void resetPosition() {
        setActiveScale(1.0f);
        mSettings.put(activeScaleKey(), 1.0f);
        mZoom = 1.0f;
        mPanX = 0f;
        mPanY = 0f;
        mScrollY = 0.0f;
        mStripOffset = 0.0f;
        mStripLastZoom = 1.0f;
        Context context = getContext();
        int windowWidth = SettingsStore.getInstance(context).getWindowWidth();
        int windowHeight = SettingsStore.getInstance(context).getWindowHeight();
        WidgetPlacement p = getPlacement();
        float previousY = p.translationY;
        float previousZ = p.translationZ;
        p.worldWidth = WidgetPlacement.floatDimension(context, R.dimen.window_world_width)
                * (float) windowWidth / (float) SettingsStore.WINDOW_WIDTH_DEFAULT * 0.73f;
        int netWidth = (int) (windowWidth * 0.78f);
        p.width = netWidth + mBorderWidth * 2;
        p.height = canvasHeight(netWidth, windowHeight, 1.0f);
        float readerWorldHeight = p.worldWidth
                * ((float) p.height / (float) p.width) * 360.0f;
        float trayY = WidgetPlacement.unitFromMeters(context, R.dimen.tray_world_y);
        p.translationY = (trayY + 60.0f) + readerWorldHeight * 0.5f;
        p.translationZ = WidgetPlacement.getWindowWorldZMeters(context) + 220.0f;
        mWidgetManager.updateWidget(this);
        notifyCanvasResized(p.translationY - previousY, p.translationZ - previousZ);
        applyImageTransform();
        showHint("已重置位置/大小");
    }

    /** Jump to the previous/next sibling folder (chapter) of the current one. */
    public void openSiblingFolder(int delta) {
        if (mFolder == null || mFolder.getParentFile() == null) {
            showHint("无法切换文件夹");
            return;
        }
        File parent = mFolder.getParentFile();
        File[] dirs = parent.listFiles((FileFilter) f -> f.isDirectory());
        if (dirs == null || dirs.length == 0) {
            showHint("没有同级文件夹");
            return;
        }
        List<File> list = new ArrayList<>();
        for (File d : dirs) {
            list.add(d);
        }
        Collections.sort(list, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        int idx = -1;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).getAbsolutePath().equals(mFolder.getAbsolutePath())) {
                idx = i;
                break;
            }
        }
        if (idx < 0) {
            showHint("当前文件夹不在父目录中");
            return;
        }
        int next = (idx + delta + list.size()) % list.size();
        setFolder(list.get(next));
        showHint("文件夹：" + list.get(next).getName());
    }

    public void setResizeModifier(boolean on) {
        if (on == mResizeModifier) {
            return;
        }
        mResizeModifier = on;
        if (on) {
            startJoyTick();
        } else {
            stopJoyTick();
        }
    }

    /** Execute a bound action (dispatched from VRBrowserActivity). */
    public void dispatchMangaAction(String action) {
        switch (action) {
            case MangaSettings.ACTION_PREV_PAGE:
                pageDelta(-1);
                break;
            case MangaSettings.ACTION_NEXT_PAGE:
                pageDelta(1);
                break;
            case MangaSettings.ACTION_PREV_FOLDER:
                openSiblingFolder(-1);
                break;
            case MangaSettings.ACTION_NEXT_FOLDER:
                openSiblingFolder(1);
                break;
            case MangaSettings.ACTION_ZOOM_IN:
                zoomBy(1.2f);
                break;
            case MangaSettings.ACTION_ZOOM_OUT:
                zoomBy(1.0f / 1.2f);
                break;
            case MangaSettings.ACTION_CANVAS_ZOOM_IN:
                scaleCanvasBy(1.15f);
                break;
            case MangaSettings.ACTION_CANVAS_ZOOM_OUT:
                scaleCanvasBy(1.0f / 1.15f);
                break;
            case MangaSettings.ACTION_RESET_POS:
                resetPosition();
                break;
            case MangaSettings.ACTION_TOGGLE_DOUBLE:
                toggleDoublePage();
                break;
            default:
                break;
        }
    }

    private String displayKey(int index) {
        // MUST include the folder: s:0 / d:0 are reused by every manga in the
        // shelf, so opening a different folder showed the previous manga's
        // page. Include the file name too so edits/reordering cannot collide.
        String path = mFolder == null ? "" : mFolder.getAbsolutePath();
        String name = mPages != null && index >= 0 && index < mPages.size()
                ? mPages.get(index).getAbsolutePath() : "";
        return (mDoublePage ? "d:" : "s:") + path + ":" + index + ":" + name
                + ":" + pageCacheBudget() + ":" + mSettings.bool(MangaSettings.READER_CROP_BORDERS);
    }

    private Bitmap decodeDisplay(File first, File second, long budget, boolean crop,
                                 java.util.function.BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            return null;
        }
        Bitmap a = decodePage(first, budget, crop);
        if (a == null || second == null || cancelled.getAsBoolean()) {
            return a;
        }
        Bitmap b = decodePage(second, budget, crop);
        if (b == null) {
            return a;
        }
        if (a.getHeight() >= a.getWidth() && b.getHeight() >= b.getWidth()) {
            Bitmap combined = combineSideBySide(a, b, budget);
            if (combined != a) {
                a.recycle();
            }
            b.recycle();
            return combined;
        }
        b.recycle();
        return a;
    }

    private Bitmap combineSideBySide(Bitmap a, Bitmap b, long budget) {
        try {
            int h = Math.max(a.getHeight(), b.getHeight());
            int wa = Math.round(a.getWidth() * ((float) h / a.getHeight()));
            int wb = Math.round(b.getWidth() * ((float) h / b.getHeight()));
            // Keep the combined spread within a safe texture ceiling. Two
            // full-resolution pages can otherwise add up to a 300+ MB bitmap
            // and throw OOM, which showed up as a brief zoom flash followed by
            // a silent fallback to a single page (or a page that won't open).
            final int MAX = 4096;
            int totalW = wa + wb;
            if (h > MAX || totalW > MAX || (long) totalW * h * 4L > budget) {
                float scale = Math.min(Math.min((float) MAX / h, (float) MAX / totalW),
                        (float) Math.sqrt((double) budget / ((long) totalW * h * 4L)));
                h = Math.max(1, (int) (h * scale));
                wa = Math.max(1, (int) (wa * scale));
                wb = Math.max(1, (int) (wb * scale));
            }
            Bitmap out = Bitmap.createBitmap(wa + wb, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            c.drawBitmap(a, null, new Rect(0, 0, wa, h), null);
            c.drawBitmap(b, null, new Rect(wa, 0, wa + wb, h), null);
            return out;
        } catch (Throwable t) {
            return a;
        }
    }

    // ------------------------------------------------------------- controller

    /** Native thumbstick deltas (VRBrowser::HandleScrollEvent) land here.
     *  Wolvic never forwards gamepad AXIS_X/Y to the widget's generic-motion
     *  listener in VR, so this top-level route is the only reliable one. The
     *  values are per-frame axis samples (roughly -1..1), not absolute stick
     *  positions, so accumulate them for discrete page turns / zoom steps. */
    public void onControllerScroll(float dx, float dy) {
        if (mDestroyed || !isVisible()) {
            return;
        }
        if (Math.abs(dx) < 0.001f && Math.abs(dy) < 0.001f) {
            return;
        }
        // WebKit's ScaleScrollDelta shrinks stick deltas to as little as 0.15x
        // for the first ~2 s of a gesture. In the browser that is fine, but in
        // the reader it made paging and canvas zoom feel dead unless the
        // pointer happened to hit the widget (which uses the unscaled axes).
        // Restore the true stick amplitude so controls work everywhere.
        final float gain = 4.0f;
        final float rawDy = dy; // unscaled amplitude, used for variable-speed zoom
        dx *= gain;
        dy *= gain;
        mScrollAccumX += dx;
        mScrollAccumY += dy;

        // On a video page the horizontal stick seeks +/-5 s instead of paging.
        if (isVideoPage() && !mResizeModifier) {
            if (!mJoyPageCooldown && Math.abs(mScrollAccumX) > 0.22f) {
                // Native dx>0 maps to "previous page" for images (see the
                // pageDelta(...) call below), i.e. physical LEFT. For video we
                // want the opposite so physical RIGHT = fast-forward, matching
                // the left-to-right seek bar. Hence the inverted sign here.
                seekVideo(mScrollAccumX > 0 ? -VIDEO_SEEK_STEP_MS : VIDEO_SEEK_STEP_MS);
                mScrollAccumX = 0f;
                mJoyPageCooldown = true;
                mMainHandler.postDelayed(() -> mJoyPageCooldown = false, 350);
            }
            mScrollAccumY = 0f;
            mMainHandler.removeCallbacks(mScrollDecay);
            mMainHandler.postDelayed(mScrollDecay, 220);
            return;
        }

        // While a resize / zoom gesture is active the stick's unavoidable
        // horizontal component must NOT be interpreted as a page turn.
        boolean pagingSuspended = mResizeModifier || zoomGestureActive();
        if (mResizeModifier) {
            markZoomGesture();
            // NEW MAPPING (per user): with the side button held, LEFT/RIGHT
            // resizes the CANVAS, UP/DOWN scales the PICTURE. Previously both
            // axes zoomed the canvas, and bare up/down also zoomed the picture,
            // which was easy to trigger by accident and conflicted with the
            // continuous-mode scroll habit.
            if (Math.abs(dx) > Math.abs(dy)) {
                float rate = 0.012f * zoomRateForMagnitude(dx / gain);
                setActiveScale(clamp(activeScale() * (1.0f - dx * rate), 0.4f, 3.0f));
                requestUserScale();
            } else {
                float rate = 0.010f * zoomRateForMagnitude(rawDy);
                zoomByAt(1.0f - dy * rate, mPointerX, mPointerY);
            }
        } else {
            // Normal controller navigation resumes: immediately drop any
            // temporary zoom/pan even if this motion is not a page turn yet.
            resetTempZoom();
            int direction = mSettings.integer(MangaSettings.READER_DIRECTION);
            if (direction == 2) {
                // Seamless long-strip scroll: dy > 0 scrolls down into the
                // next page, dy < 0 scrolls up into the previous page's tail.
                if (isContinuous()) {
                    scrollContinuousStick(-dy * 14.0f * scrollSpeed());
                } else {
                    mScrollY -= dy * 14.0f * scrollSpeed() * imageScaleFactor();
                    applyImageTransform();
                }
            }
            // Bare up/down no longer zooms the picture: it was too easy to
            // trigger and conflicting with continuous-mode scrolling.
            mScrollAccumY = 0f;
        }

        if (pagingSuspended) {
            // Discard the accumulated horizontal drift instead of letting it
            // fire as soon as the modifier is released.
            mScrollAccumX = 0f;
            mMainHandler.removeCallbacks(mScrollDecay);
            mMainHandler.postDelayed(mScrollDecay, 220);
            return;
        }
        // In seamless long-strip mode a diagonal stick gesture has an
        // unavoidable horizontal component. Treating it as a page turn calls
        // showPage(), which resets the strip and snaps scroll back to the top
        // of a page - the reported "scrolls down but jumps back a few pages".
        // Continuous navigation is vertical-only, so discard horizontal drift.
        if (isContinuous()) {
            mScrollAccumX = 0f;
        } else if (!mJoyPageCooldown && Math.abs(mScrollAccumX) > 0.22f) {
            pageDelta(mScrollAccumX > 0 ? -1 : 1);
            mScrollAccumX = 0f;
            mJoyPageCooldown = true;
            mMainHandler.postDelayed(() -> mJoyPageCooldown = false, 350);
        }

        // A released stick stops sending events, so expire the accumulator.
        mMainHandler.removeCallbacks(mScrollDecay);
        mMainHandler.postDelayed(mScrollDecay, 220);
    }

    /** True for ~400 ms after the last zoom/resize input. */
    private boolean zoomGestureActive() {
        return System.currentTimeMillis() < mZoomGestureUntil;
    }

    private void markZoomGesture() {
        mZoomGestureUntil = System.currentTimeMillis() + 400L;
    }

    /** User-tunable continuous-mode thumbstick scroll multiplier. */
    private float scrollSpeed() {
        return clamp(mSettings.getFloat(MangaSettings.READER_SCROLL_SPEED, 2.0f),
                0.25f, 8.0f);
    }

    private static boolean isResizeKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_BUTTON_R1
                || keyCode == KeyEvent.KEYCODE_BUTTON_L1
                || keyCode == KeyEvent.KEYCODE_BUTTON_THUMBL
                || keyCode == KeyEvent.KEYCODE_BUTTON_THUMBR
                || keyCode == KeyEvent.KEYCODE_BUTTON_MODE;
    }

    private boolean onJoyMotion(MotionEvent e) {
        if (e.getAction() == MotionEvent.ACTION_MOVE) {
            float x = e.getAxisValue(MotionEvent.AXIS_X);
            float y = e.getAxisValue(MotionEvent.AXIS_Y);
            float hatX = e.getAxisValue(MotionEvent.AXIS_HAT_X);
            float hatY = e.getAxisValue(MotionEvent.AXIS_HAT_Y);
            if (Math.abs(hatX) > Math.abs(x)) x = hatX;
            if (Math.abs(hatY) > Math.abs(y)) y = hatY;
            mAxisX = x;
            mAxisY = y;
            if (Math.abs(x) > 0.15f || Math.abs(y) > 0.15f) {
                startJoyTick();
            }
        }
        return true;
    }

    private void startJoyTick() {
        if (mJoyActive) {
            return;
        }
        mJoyActive = true;
        mMainHandler.post(mJoyTick);
    }

    private void stopJoyTick() {
        mJoyActive = false;
        mMainHandler.removeCallbacks(mJoyTick);
    }

    private void joyTick() {
        if (mDestroyed || !isVisible()) {
            mJoyActive = false;
            return;
        }
        float dead = 0.20f;
        boolean moving = Math.abs(mAxisX) > dead || Math.abs(mAxisY) > dead;
        if (!moving) {
            mJoyActive = false;
            return;
        }
        if (isVideoPage() && !mResizeModifier) {
            if (Math.abs(mAxisX) > dead && !mJoyPageCooldown) {
                // Physical RIGHT (native axis sign is inverted vs. intent, same
                // as the image-paging convention) = fast-forward.
                seekVideo(mAxisX > 0 ? -VIDEO_SEEK_STEP_MS : VIDEO_SEEK_STEP_MS);
                mJoyPageCooldown = true;
                mMainHandler.postDelayed(() -> mJoyPageCooldown = false, 350);
            }
            mMainHandler.postDelayed(mJoyTick, 120);
            return;
        }
        if (mResizeModifier) {
            // Side button + LEFT/RIGHT = canvas zoom; UP/DOWN = picture zoom.
            markZoomGesture();
            if (Math.abs(mAxisX) > Math.abs(mAxisY)) {
                float rate = 0.05f * zoomRateForMagnitude(mAxisX);
                setActiveScale(clamp(activeScale() * (1.0f - mAxisX * rate), 0.4f, 3.0f));
                requestUserScale();
            } else {
                float rate = 0.04f * zoomRateForMagnitude(mAxisY);
                zoomByAt(1.0f - mAxisY * rate, mPointerX, mPointerY);
            }
        } else {
            // Normal thumbstick navigation resumes: drop any temporary picture
            // zoom/pan at once, even if this nudge does not reach a page turn.
            resetTempZoom();
            int direction = mSettings.integer(MangaSettings.READER_DIRECTION);
            if (direction == 2) {
                // Vertical continuous scroll, like swiping a long image.
                if (isContinuous()) {
                    scrollContinuousStick(-mAxisY * 50.0f * scrollSpeed());
                } else {
                    mScrollY -= mAxisY * 50.0f * scrollSpeed() * imageScaleFactor();
                    applyImageTransform();
                }
            } else if (!mJoyPageCooldown && !zoomGestureActive()) {
                if (mAxisY < -dead) {
                    pageDelta(1);
                    mJoyPageCooldown = true;
                    mMainHandler.postDelayed(() -> mJoyPageCooldown = false, 350);
                } else if (mAxisY > dead) {
                    pageDelta(-1);
                    mJoyPageCooldown = true;
                    mMainHandler.postDelayed(() -> mJoyPageCooldown = false, 350);
                }
            }
        }
        mMainHandler.postDelayed(mJoyTick, 50);
    }

    /** One zoom record for single/double page (and video), a completely
     *  independent one for continuous mode - the two canvases have different
     *  aspect ratios, so a shared multiplier never fits both. */
    private boolean useContinuousScale() {
        // Video shares the single/double-page record even if the user happens
        // to open it from continuous mode.
        return isContinuous() && !isVideoPage();
    }

    private float activeScale() {
        return useContinuousScale() ? mContinuousScale : mUserScale;
    }

    private void setActiveScale(float value) {
        if (useContinuousScale()) {
            mContinuousScale = value;
        } else {
            mUserScale = value;
        }
    }

    private String activeScaleKey() {
        return useContinuousScale() ? MangaSettings.READER_CONTINUOUS_SCALE
                : MangaSettings.READER_CANVAS_SCALE;
    }

    private void applyUserScale() {
        WidgetPlacement p = getPlacement();
        Context context = getContext();
        int windowWidth = SettingsStore.getInstance(context).getWindowWidth();
        int windowHeight = SettingsStore.getInstance(context).getWindowHeight();
        float baseWorld = WidgetPlacement.floatDimension(context, R.dimen.window_world_width)
                * (float) windowWidth / (float) SettingsStore.WINDOW_WIDTH_DEFAULT * 0.60f;

        // Single point of persistence: buttons, thumbstick and startup restore
        // all pass through here, so each mode's size survives a restart.
        final float scale = activeScale();
        mSettings.put(activeScaleKey(), scale);

        // Remember the CURRENT bottom edge (which may have been moved by a
        // drag) and keep it pinned: zooming grows the canvas upwards only, so
        // it can never slide down behind the grab bar / control bar.
        float previousY = p.translationY;
        float previousZ = p.translationZ;
        float previousHeight = p.worldWidth
                * ((float) p.height / (float) Math.max(1, p.width)) * 360.0f;
        float bottomY = previousY - previousHeight * 0.5f;

        int netWidth = (int) (windowWidth * 0.78f * scale);
        p.worldWidth = baseWorld * scale;
        p.width = netWidth + mBorderWidth * 2;
        p.height = canvasHeight(netWidth, windowHeight, scale);
        float readerWorldHeight = p.worldWidth
                * ((float) p.height / (float) p.width) * 360.0f;
        p.translationY = bottomY + readerWorldHeight * 0.5f;
        mWidgetManager.updateWidget(this);
        notifyCanvasResized(p.translationY - previousY, p.translationZ - previousZ);
    }

    /** Continuous (webtoon) mode uses a configurable canvas aspect - 1:1 by
     *  default - instead of the browser window's 16:9, which made comic pages
     *  look wider than tall. Single/double page modes keep the stock ratio. */
    private int canvasHeight(int netWidth, int windowHeight, float scale) {
        if (isContinuous()) {
            float aspect = MangaSettings.aspectRatio(clampAspect(
                    mSettings.integer(MangaSettings.READER_CONTINUOUS_ASPECT)));
            return Math.round(netWidth / aspect) + mBorderWidth * 2;
        }
        return (int) (windowHeight * 0.82f * scale) + mBorderWidth * 2;
    }

    private static int clampAspect(int index) {
        return Math.max(0, Math.min(MangaSettings.ASPECT_LABELS.length - 1, index));
    }

    /** Lets the settings panel apply a newly chosen aspect immediately. */
    public void reapplyCanvasSize() {
        if (!mDestroyed) {
            applyUserScale();
        }
    }

    /** The tray and the floating grab bar are children of this surface. When
     *  its centre moves during a canvas zoom, their relative translation must
     *  be corrected by the same amount in BOTH axes so they stay put on screen.
     *  A Z change is what made the control bar look bigger/smaller before. */
    private void notifyCanvasResized(float deltaParentY, float deltaParentZ) {
        // Always notify, even for a zero delta: the tray/bar dimensions are
        // re-pinned on every call, which is what keeps the control bar fixed.
        Context context = getContext();
        if (context instanceof VRBrowserActivity) {
            ((VRBrowserActivity) context).onMangaCanvasResized(deltaParentY, deltaParentZ);
        }
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    public void persistState() {
        if (mVideoPrepared && hasVideoEngine() && !mVideoCompleted
                && mSettings.bool(MangaSettings.PROGRESS_ENABLED)
                && mSettings.bool(MangaSettings.PROGRESS_VIDEO)
                && mIndex >= 0 && mIndex < mPages.size()) {
            try {
                progressPrefs().edit()
                        .putInt(videoProgressKey(mPages.get(mIndex)), videoPositionMs())
                        .apply();
            } catch (Exception ignored) {
            }
        }
        if (mFolder != null && mSettings.bool(MangaSettings.PROGRESS_ENABLED)) {
            progressPrefs().edit().putInt(pageProgressKey(), mIndex).apply();
        }
        saveChapterProgress();
        Log.i(TAG, "persistState index=" + mIndex);
    }

    /** Shows the centered loading overlay. [done]/[total] are page counts;
     *  [bytesDone]/[bytesTotal] are optional byte counts (>=0) used to compute
     *  a live download speed. Call on the main thread. */
    private void showLoading(String label, int done, int total,
                             long bytesDone, long bytesTotal) {
        if (mLoadingOverlay == null) {
            return;
        }
        // First line: what is being downloaded now (file name + its size/%) or
        // a generic status label. Kept short so long VR-panel text still fits.
        String labelText = (label == null || label.isEmpty()) ? "正在加载…" : label;
        // Long CJK filenames (e.g. whole manga titles) overflow the VR panel;
        // keep the leading part plus an ellipsis.
        if (labelText.length() > 42) labelText = labelText.substring(0, 42) + "…";
        mLoadingLabel.setText(labelText);
        // Progress bar = overall page count (downloaded / total).
        if (mLoadingBar != null) {
            if (total > 0) {
                mLoadingBar.setIndeterminate(false);
                mLoadingBar.setMax(total);
                mLoadingBar.setProgress(Math.max(0, Math.min(done, total)));
            } else {
                mLoadingBar.setIndeterminate(true);
            }
        }
        // Second line: overall count + live speed. Never a grand total size.
        // For video buffering the "page counts" are actually byte percentages,
        // so show buffered bytes instead of "N files".
        boolean videoBuffering = labelText != null && labelText.startsWith("正在缓冲视频");
        String overall;
        if (videoBuffering) {
            overall = (bytesTotal > 0)
                    ? formatMiB(bytesDone) + " / " + formatMiB(bytesTotal)
                    : "";
        } else {
            overall = (total > 0)
                    ? "已下载 " + done + " / " + total + " 个文件"
                    : "";
        }
        String speed = "";
        if (bytesDone > 0 && mLoadBytesStartMs > 0L) {
            long elapsed = System.currentTimeMillis() - mLoadBytesStartMs;
            if (elapsed > 250) {
                double kbps = (bytesDone * 1000.0 / elapsed) / 1024.0;
                speed = kbps >= 1024
                        ? String.format(java.util.Locale.ROOT, " · %.2f MB/s", kbps / 1024.0)
                        : String.format(java.util.Locale.ROOT, " · %.0f KB/s", kbps);
            }
        }
        mLoadingSpeed.setText(overall + speed);
        if (!mStereoLayerOn) {
            mLoadingOverlay.setVisibility(VISIBLE);
        }
    }

    private void hideLoading() {
        mMainHandler.removeCallbacks(mShowDecodeLoading);
        if (mLoadingOverlay != null) {
            mLoadingOverlay.setVisibility(GONE);
        }
    }

    /** Hides the overlay UNLESS a page is still being decoded.
     *
     *  A download-progress callback used to hide it unconditionally once the
     *  chapter's pages had all landed - but the page the user was waiting for
     *  was still decoding at that moment (AVIF takes seconds), leaving a pure
     *  black screen with no information at all. The 20 s guard keeps a lost
     *  decode from pinning the overlay forever. */
    private void hideLoadingUnlessDecoding() {
        if (mDecodePending
                && android.os.SystemClock.uptimeMillis() - mDecodeSince < 20000L) {
            showLoading("正在加载图片…", -1, -1, -1, -1);
            return;
        }
        hideLoading();
    }

    private static String formatMiB(long bytes) {
        if (bytes < 0) return "?";
        if (bytes < 1024L * 1024L) {
            return String.format(java.util.Locale.ROOT, "%.0f KB", bytes / 1024.0);
        }
        return String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    /** Called from chapter onProgress (main thread). Shows/updates the centered
     *  download overlay ONLY while the screen has no readable content (a page
     *  image or a prepared video). Once something is displayed the overlay is
     *  suppressed so background page downloads never cover what is being read. */
    private void updateChapterDownloadProgress(File dir, int done, int total,
                                               String curName, long curDone, long curTotal) {
        // The user asked for a specific page (chapter end / scrubbed target) and
        // it is not on disk yet: keep telling them what is happening, even if
        // the head of the chapter is already readable. Silence here looked
        // exactly like a frozen reader on a black screen.
        final boolean waiting = mPendingTargetPage >= 0 || mOpenAtChapterEnd;
        if (!waiting && hasVisibleContent()) {
            // The page the user opened is already on screen. A background
            // download of the REST of the chapter must not leave a stale
            // "已下载 x / y 个文件" bar hanging over readable content.
            hideLoading();
            return;
        }
        // A page is decoding (cache miss) - the overlay must say "正在加载图片",
        // NOT the chapter's background download progress. Those are different
        // things; showing download numbers over a decoding page is misleading.
        // The flag can be left behind by a cancelled decode, so it expires.
        if (mDecodePending && !waiting
                && android.os.SystemClock.uptimeMillis() - mDecodeSince < 4000L) {
            return;
        }
        // A video page buffers via MediaDataSource, NOT via the chapter image
        // downloader. Showing "downloading <image>.jpg" over a black video
        // screen is misleading - the user thinks the video is being downloaded
        // when it is actually streaming. Let the video's own overlay own this.
        if (isVideoPage()) {
            if (!mVideoPrepared && !mVideoPlayFailed) {
                showLoading("正在缓冲视频…", -1, -1, -1, -1);
            }
            return;
        }
        if (mLoadBytesStartMs <= 0L) {
            mLoadBytesStartMs = System.currentTimeMillis();
        }
        // Per-file line: "文件名 (x MB / y MB, 42%)". No grand total bytes.
        String fileLine = "";
        if (curName != null && !curName.isEmpty()) {
            String sizePart = "";
            if (curTotal > 0) {
                long pct = curDone * 100 / curTotal;
                sizePart = " " + formatMiB(curDone) + " / " + formatMiB(curTotal)
                        + " (" + pct + "%)";
            } else if (curDone > 0) {
                sizePart = " " + formatMiB(curDone);
            }
            fileLine = curName + sizePart;
        }
        if (waiting) {
            int target = mPendingTargetPage + 1;
            String head = target > 0
                    ? "正在定位第 " + target + " 张…"
                    : "正在定位本章末页…";
            showLoading(head + (fileLine.isEmpty() ? "" : " · " + fileLine),
                    done, total, -1L, -1L);
            return;
        }
        showLoading(fileLine, done, total, -1L, -1L);
    }

    /** True when the reader is currently showing an image page or a prepared
     *  video - i.e. the screen is NOT a blank "nothing loaded yet" state. */
    private boolean hasVisibleContent() {
        if (mVideoPrepared && hasVideoEngine()) return true;
        // mCurrent is assigned in every image display path (single, tiled,
        // continuous strip) and cleared when a new session/page starts.
        return mCurrent != null;
    }

    /** Begin a fresh loading cycle: reset speed baseline and show overlay. */
    private void startChapterLoading(String label) {
        mLoadBytesStartMs = System.currentTimeMillis();
        mLoadBytesDone = 0L;
        mLoadBytesTotal = -1L;
        showLoading(label, -1, -1, -1, -1);
    }

    /** Sums the byte size of all landed (non-.tmp) media files in a chapter
     *  cache dir - used to derive a live download speed without changing the
     *  downloader's progress interface. */
    private long dirBytes(File dir) {
        if (dir == null || !dir.isDirectory()) return 0L;
        File[] files = dir.listFiles();
        if (files == null) return 0L;
        long n = 0L;
        for (File f : files) {
            if (f != null && f.isFile() && !f.getName().endsWith(".tmp")) {
                n += f.length();
            }
        }
        return n;
    }

    private void showHint(String message) {
        if (mHint == null) {
            return;
        }
        mHint.setText(message);
        // A centred toast would be sliced in half at the stereo seam; the 3D
        // panel carries its own status line while stereo is on.
        if (!mStereoLayerOn) {
            mHint.setVisibility(VISIBLE);
        }
        mMainHandler.removeCallbacks(mHideHint);
        mMainHandler.postDelayed(mHideHint, 1800);
    }

    // -------------------------------------------------------------- video

    /** Controls overlay the video's bottom; they never reserve canvas space. */
    private static final int VIDEO_SEEK_STEP_MS = 5000;
    private static final String[] VIDEO_FIT_LABELS = {
            "等比适应屏幕", "等比适应高度", "等比适应宽度", "原始比例(不放大)"};

    private void setupVideoBar() {
        LinearLayout bar = new LinearLayout(getContext());
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setBackgroundColor(0xE6202028);
        bar.setPadding(dp(4), dp(2), dp(4), dp(2));
        bar.setClickable(true);
        bar.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or_, ob) -> {
            if (isVideoPage()) {
                layoutVideoOverlays();
            }
        });

        LinearLayout row1 = new LinearLayout(getContext());
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout row2 = new LinearLayout(getContext());
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        bar.addView(row1, rowLp);

        mVideoPlayButton = videoButton("▶ 播放");
        mVideoPlayButton.setOnClickListener(v -> toggleVideoPlay());
        row1.addView(mVideoPlayButton);

        Button back = videoButton("« 5秒");
        back.setOnClickListener(v -> seekVideo(-VIDEO_SEEK_STEP_MS));
        row1.addView(back);

        Button forward = videoButton("5秒 »");
        forward.setOnClickListener(v -> seekVideo(VIDEO_SEEK_STEP_MS));
        row1.addView(forward);

        mVideoTime = new TextView(getContext());
        mVideoTime.setText("00:00 / 00:00");
        mVideoTime.setTextColor(0xFFE0E0E8);
        mVideoTime.setTextSize(15f);
        mVideoTime.setGravity(Gravity.CENTER);
        bar.addView(mVideoTime, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        mVideoSeek = new SeekBar(getContext());
        mVideoSeek.setMax(1000);
        // Keep focus on the reader root so controller input is never swallowed.
        mVideoSeek.setFocusable(false);
        mVideoSeek.setFocusableInTouchMode(false);
        mVideoSeek.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(40)));
        mVideoSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) return;
                if (!mVideoPrepared || !hasVideoEngine()) return;
                // While dragging only paint the target; seek once on release.
                int duration = videoDurationMs();
                int target = (int) (duration * (long) progress / 1000L);
                mVideoSeekTargetMs = target;
                mVideoSeeking = true;
                paintVideoPosition(target, duration);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                mVideoSeekDragging = true;
                mMainHandler.removeCallbacks(mHideVideoBarRunnable);
                showVideoBar(true);
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                mVideoSeekDragging = false;
                int target = mVideoSeekTargetMs;
                if (mVideoPrepared && hasVideoEngine() && target >= 0) {
                    int duration = videoDurationMs();
                    mVideoSeekGeneration++;
                    mVideoSeekStartedAt = android.os.SystemClock.uptimeMillis();
                    mVideoSeekWaitingFinal = false;
                    if (usingExo()) {
                        // ExoPlayer reopens the byte source at the target and
                        // buffers straight into the decoder - no sparse file,
                        // no preroll dance, no post-seek frame kick.
                        videoSeekTo(target);
                        Log.i(TAG, "exo seek " + target + "ms");
                    } else if (mVideoFileCache != null && duration > 0) {
                        requestCachedSeek(mMediaPlayer, target);
                    } else {
                        videoSeekTo(target);
                    }
                }
                mMainHandler.removeCallbacks(mClearVideoSeekLock);
                mMainHandler.postDelayed(mClearVideoSeekLock, 300L);
                scheduleVideoBarHide();
            }
        });
        bar.addView(mVideoSeek);

        mVideoFitButton = videoButton(VIDEO_FIT_LABELS[mVideoFitMode]);
        mVideoFitButton.setOnClickListener(v -> cycleVideoFit());
        bar.addView(mVideoFitButton, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        bar.addView(row2, rowLp);

        Button zoomOut = videoButton("缩放 −");
        zoomOut.setOnClickListener(v -> adjustVideoZoom(-0.5f));
        row2.addView(zoomOut);

        Button zoomIn = videoButton("缩放 +");
        zoomIn.setOnClickListener(v -> adjustVideoZoom(0.5f));
        row2.addView(zoomIn);

        mVideoZoomText = new TextView(getContext());
        mVideoZoomText.setTextColor(0xFFFFD080);
        mVideoZoomText.setTextSize(15f);
        mVideoZoomText.setPadding(dp(6), 0, dp(6), 0);
        mVideoZoomText.setGravity(Gravity.CENTER);
        row2.addView(mVideoZoomText, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        // INVISIBLE still measures the bar, so revealing it cannot move the video.
        bar.setVisibility(INVISIBLE);
        mStage.addView(bar, new FrameLayout.LayoutParams(
                1, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.LEFT));
        mVideoBar = bar;
        updateVideoControls();
    }

    /** Thin white track sits on the video's bottom edge, above the controls. */
    private void setupVideoProgressTrack() {
        FrameLayout track = new FrameLayout(getContext());
        track.setBackgroundColor(0x44FFFFFF);
        track.setClickable(false);
        track.setFocusable(false);

        View fill = new View(getContext());
        fill.setBackgroundColor(0xFFFFFFFF);
        fill.setLayoutParams(new FrameLayout.LayoutParams(
                0, FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.START | Gravity.CENTER_VERTICAL));
        track.addView(fill);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                1, dp(2), Gravity.TOP | Gravity.LEFT);
        track.setLayoutParams(lp);
        track.setVisibility(GONE);
        mStage.addView(track);
        mVideoProgressTrack = track;
        mVideoProgressFill = fill;
    }

    private void layoutVideoOverlays() {
        if (mVideoBar == null || mVideoProgressTrack == null || mVideoRect.isEmpty()) {
            return;
        }
        int left = Math.round(mVideoRect.left);
        int right = Math.round(mVideoRect.right);
        int bottom = Math.round(mVideoRect.bottom);
        int width = Math.max(1, right - left);
        int trackHeight = Math.max(1, dp(2));
        setVideoOverlayBounds(mVideoProgressTrack, left, bottom - trackHeight, width);
        setVideoOverlayBounds(mVideoBar, left,
                Math.max(Math.round(mVideoRect.top), bottom - mVideoBar.getMeasuredHeight()), width);
        mVideoProgressTrack.setVisibility(isVideoPage() ? VISIBLE : GONE);
        updateVideoProgressTrackFill();
    }

    private void setVideoOverlayBounds(View view, int left, int top, int width) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) view.getLayoutParams();
        if (lp.width != width || lp.leftMargin != left || lp.topMargin != top) {
            lp.width = width;
            lp.leftMargin = left;
            lp.topMargin = top;
            view.setLayoutParams(lp);
        }
    }

    private void updateVideoProgressTrackFill() {
        if (mVideoProgressTrack == null || mVideoProgressFill == null) {
            return;
        }
        FrameLayout.LayoutParams tlp =
                (FrameLayout.LayoutParams) mVideoProgressTrack.getLayoutParams();
        int total = Math.max(1, tlp.width);
        float fraction = 0f;
        if (mVideoPrepared && hasVideoEngine()) {
            try {
                int duration = videoDurationMs();
                if (duration > 0) {
                    int position = mVideoSeeking ? mVideoSeekTargetMs : videoPositionMs();
                    fraction = Math.max(0f, Math.min(1f,
                            (float) position / (float) duration));
                }
            } catch (Exception ignored) {
            }
        }
        int fillW = Math.round(total * fraction);
        FrameLayout.LayoutParams flp =
                (FrameLayout.LayoutParams) mVideoProgressFill.getLayoutParams();
        if (flp.width != fillW) {
            flp.width = fillW;
            mVideoProgressFill.setLayoutParams(flp);
        }
    }

    private Button videoButton(String text) {
        Button b = new Button(getContext());
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(15f);
        b.setTextColor(0xFFFFFFFF);
        b.setBackgroundColor(0xFF33333F);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(40));
        b.setMinimumHeight(dp(40));
        b.setPadding(dp(2), 0, dp(2), 0);
        // Do not let video controls steal focus from the reader: when a Button
        // or SeekBar holds focus, controller stick/keys and Back stop working.
        b.setFocusable(false);
        b.setFocusableInTouchMode(false);
        b.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return b;
    }

    private void showVideoBar(boolean visible) {
        if (mVideoBar == null) {
            return;
        }
        int visibility = visible ? VISIBLE : INVISIBLE;
        if (mVideoBar.getVisibility() == visibility) {
            return;
        }
        mVideoBar.setVisibility(visibility);
        // The thin track and its tick are independent of control visibility.
        if (visible) {
            updateVideoControls();
            updateVideoProgressTrackFill();
        }
    }

    private void updateVideoControls() {
        if (mVideoBar == null) {
            return;
        }
        if (mVideoPlayButton != null) {
            mVideoPlayButton.setEnabled(!hasVideoEngine() || mVideoPrepared);
            mVideoPlayButton.setText(isVideoPlaying() ? "⏸ 暂停" : "▶ 播放");
        }
        if (mVideoSeek != null) {
            mVideoSeek.setEnabled(mVideoPrepared && hasVideoEngine());
        }
        if (mVideoFitButton != null) {
            mVideoFitButton.setText(VIDEO_FIT_LABELS[mVideoFitMode]);
        }
        if (mVideoZoomText != null) {
            mVideoZoomText.setText(mVideoZoom + "×");
        }
    }

    /** Runs for the whole lifetime of a video page, regardless of whether the
     *  hover control strip is showing. */
    private void updateVideoProgress() {
        updateVideoProgressTrackFill();
        boolean barVisible = mVideoBar != null && mVideoBar.getVisibility() == VISIBLE;
        if (barVisible && mVideoPrepared && hasVideoEngine() && !mVideoSeekDragging) {
            try {
                int duration = videoDurationMs();
                int position = displayVideoPosition();
                if (duration > 0 && mVideoSeek != null) {
                    mVideoSeek.setProgress((int) (position * 1000L / duration));
                }
                if (mVideoTime != null) {
                    mVideoTime.setText(formatTime(position) + " / " + formatTime(duration));
                }
            } catch (Exception ignored) {
            }
        }
        if (barVisible) {
            updateVideoControls();
        }
        // Fallback frame bridge: even if onSurfaceTextureUpdated() is not
        // delivered by this VR/system build, force the widget to re-composite
        // the latest TextureView frame periodically so the VR surface never
        // freezes black. The per-frame bridge handles smoothness; this is the
        // safety net. postInvalidate on a drawn widget is cheap.
        if (mVideoPrepared && hasVideoEngine()) {
            postInvalidate();
        }
        // Keep a single chained tick; startVideoTick() removes any pending one.
        mMainHandler.removeCallbacks(mVideoTick);
        if (isVideoPage() && mVideoPrepared && hasVideoEngine() && !mDestroyed) {
            mMainHandler.postDelayed(mVideoTick, 400L);
        }
    }

    private void startVideoTick() {
        mMainHandler.removeCallbacks(mVideoTick);
        mMainHandler.post(mVideoTick);
    }

    private void stopVideoTick() {
        mMainHandler.removeCallbacks(mVideoTick);
    }

    private static String formatTime(int millis) {
        int total = Math.max(0, millis) / 1000;
        return String.format(Locale.ROOT, "%02d:%02d", total / 60, total % 60);
    }

    private void toggleVideoPlay() {
        if (!hasVideoEngine()) {
            if (isVideoPage()) {
                playVideo(mPages.get(mIndex));
            }
            return;
        }
        if (!mVideoPrepared) {
            return;
        }
        try {
            if (videoEnginePlaying()) {
                videoPause();
            } else {
                videoStart();
            }
        } catch (Exception ignored) {
        }
        updateVideoControls();
    }

    private void startPreparedVideo(MediaPlayer player) {
        if (!mVideoPrepared || player == null || player != mMediaPlayer
                || mDestroyed || mVideoPaused) {
            Log.w(TAG, "startPreparedVideo skip: prepared=" + mVideoPrepared
                    + " identity=" + (player == mMediaPlayer) + " paused=" + mVideoPaused
                    + " visible=" + isVisible());
            return;
        }
        try {
            player.start();
            mVideoCompleted = false;
            Log.i(TAG, "video start called");
            mMainHandler.removeCallbacks(mHideHint);
            mHideHint.run();
            // One-shot kick: on Pico VR the first frame after prepare() often
            // never reaches the surface (black screen). A tiny forward seek
            // flushes the decoder and emits a keyframe, which makes the picture
            // appear -- exactly what the manual stick-nudge did. Do it once,
            // shortly after start, and never disturb a real user seek.
            if (!mVideoKickstartDone) {
                mVideoKickstartDone = true;
                mMainHandler.postDelayed(() -> {
                    if (player != mMediaPlayer || !mVideoPrepared || mDestroyed
                            || mVideoSeekDragging || mVideoSeeking) return;
                    try {
                        int dur = player.getDuration();
                        int pos = player.getCurrentPosition();
                        // Seek far enough to cross a GOP boundary so the decoder
                        // emits a fresh keyframe; a +1 ms nudge was optimized away.
                        int kick = pos + 2000;
                        if (dur > 1 && kick >= dur) kick = Math.max(0, dur - 500);
                        if (kick > pos) {
                            player.seekTo(kick);
                            Log.i(TAG, "kickstart seek to " + kick + "ms (from " + pos + ")");
                        }
                    } catch (Exception ignored) { }
                }, 350L);
            }
        } catch (Exception e) {
            Log.w(TAG, "video start failed", e);
        }
    }

    /** Routes a user seek through the local file cache. Cached remote videos
     *  are sparse files; seeking into an unfilled region gives black/stall. */
    private void requestCachedSeek(final MediaPlayer player, final int positionMs) {
        com.igalia.wolvic.manga.VideoFileCache cache = mVideoFileCache;
        if (cache == null) {
            mVideoSeekWaitingFinal = false;
            try { player.seekTo(positionMs); } catch (Exception ignored) { }
            return;
        }
        int duration;
        try { duration = player.getDuration(); } catch (Exception e) { duration = -1; }
        if (duration <= 0 || cache.size() <= 0) {
            mVideoSeekWaitingFinal = false;
            try { player.seekTo(positionMs); } catch (Exception ignored) { }
            return;
        }
        long size = cache.size();
        long targetByte = (long) positionMs * size / duration;
        int preroll = Math.max(0, positionMs - VIDEO_SEEK_PREROLL_MS);
        long prerollByte = (long) preroll * size / duration;
        // Freshly fetch the preroll point through the final target. The old
        // code only invalidated +/-1 MB around the final target, so after a
        // "+2 s kick" the decoder could land in a hole and stay black.
        cache.seekTo(prerollByte, Math.max(4L * 1024 * 1024,
                targetByte - prerollByte + 4L * 1024 * 1024));
        mVideoSeekWaitingFinal = preroll < positionMs;
        seekWhenReady(player, positionMs, cache, prerollByte, targetByte, preroll);
    }

    /** Seeks a local-cached video only after the relevant byte regions have
     *  been downloaded. Seeking into the pre-allocated zero area yields black
     *  screen with audio (or a decoder stall). Polls while the region fills. */
    private void seekWhenReady(final MediaPlayer player, final int targetMs,
                               final com.igalia.wolvic.manga.VideoFileCache cache,
                               final long prerollBytePos, final long targetBytePos,
                               final int prerollMs) {
        final int gen = mVideoSeekGeneration;
        final Runnable attempt = new Runnable() {
            int tries = 0;
            @Override public void run() {
                if (player != mMediaPlayer || mDestroyed || !mVideoPrepared
                        || gen != mVideoSeekGeneration) return;
                boolean ready = cache.regionReady(prerollBytePos)
                        && (targetBytePos <= prerollBytePos || cache.regionReady(targetBytePos));
                if (!ready && tries++ < 150) {
                    // Only the target region is being fetched. NEVER show
                    // cache.downloaded()/size() here: on a sparse cached file
                    // those report whole-file backfill progress and produce a
                    // scary "downloading the full 3 GB from 0%" bar on every seek.
                    showLoading("正在缓冲跳转位置…", -1, -1, -1, -1);
                    mMainHandler.postDelayed(this, 200L);
                    return;
                }
                hideLoading();  // clear any buffering overlay we showed
                if (ready && prerollMs < targetMs) {
                    // Two-phase seek: preroll first, then the exact target in
                    // OnSeekCompleteListener. This is the automatic version of
                    // the stick nudge, but it never overshoots the target.
                    player.seekTo(prerollMs);
                    Log.i(TAG, "two-phase seek preroll=" + prerollMs
                            + "ms target=" + targetMs + "ms tries=" + tries);
                } else {
                    mVideoSeekWaitingFinal = false;
                    player.seekTo(targetMs);
                    Log.i(TAG, "seek executed target=" + targetMs
                            + "ms ready=" + ready + " tries=" + tries);
                }
            }
        };
        mMainHandler.post(attempt);
    }

    private void seekVideo(int deltaMs) {
        if (!mVideoPrepared || !hasVideoEngine()) {
            return;
        }
        try {
            int duration = videoDurationMs();
            // Accumulate from the pending TARGET, not the lagging playback
            // position, so repeated stick nudges (350ms cooldown) add up.
            int base = mVideoSeeking ? mVideoSeekTargetMs : videoPositionMs();
            int position = Math.max(0, Math.min(duration, base + deltaMs));
            mVideoSeekGeneration++;
            mVideoSeekTargetMs = position;
            mVideoSeeking = true;
            mVideoSeekWaitingFinal = false;
            mVideoSeekStartedAt = android.os.SystemClock.uptimeMillis();
            mMainHandler.removeCallbacks(mClearVideoSeekLock);
            if (usingExo()) {
                // ExoPlayer owns the full seek/buffer/decode path.
                videoSeekTo(position);
            } else if (mVideoFileCache != null && duration > 0) {
                requestCachedSeek(mMediaPlayer, position);
            } else {
                videoSeekTo(position);
            }
            mVideoCompleted = false;
            paintVideoPosition(position, duration);
        } catch (Exception ignored) {
        }
        updateVideoControls();
    }

    /** Paints the seek bar, time label and thin fill from an explicit position
     *  instead of player.getCurrentPosition() (which lags during a seek). */
    /** Position the UI should show: while a seek is in flight, the decoder's
     *  getCurrentPosition() still lags behind, so use the locked target. */
    private int displayVideoPosition() {
        if (mVideoSeeking) {
            return mVideoSeekTargetMs;
        }
        return videoPositionMs();
    }

    private void paintVideoPosition(int position, int duration) {
        if (mVideoSeek != null && duration > 0) {
            mVideoSeek.setProgress((int) (position * 1000L / duration));
        }
        if (mVideoTime != null) {
            mVideoTime.setText(formatTime(position) + " / " + formatTime(duration));
        }
        updateVideoProgressTrackFill();
    }

    private void cycleVideoFit() {
        mVideoFitMode = (mVideoFitMode + 1) % VIDEO_FIT_LABELS.length;
        mSettings.put(MangaSettings.READER_VIDEO_FIT, mVideoFitMode);
        applyVideoTransform();
        updateVideoControls();
        showZoomHint("视频缩放：" + VIDEO_FIT_LABELS[mVideoFitMode]);
    }

    private void adjustVideoZoom(float delta) {
        mVideoZoom = clamp(mVideoZoom + delta, 0.5f, 4.0f);
        mSettings.put(MangaSettings.READER_VIDEO_ZOOM, mVideoZoom);
        applyVideoTransform();
        updateVideoControls();
        showZoomHint("视频倍率：" + mVideoZoom + "×");
    }

    private void applyVideoTransform() {
        if (mVideoWidth <= 0 || mVideoHeight <= 0
                || mVideoTexture.getWidth() <= 0 || mVideoTexture.getHeight() <= 0) {
            return;
        }
        final float vw = mVideoTexture.getWidth();
        final float vh = mVideoTexture.getHeight();
        // Fit against the WHOLE canvas, never against space left by controls.
        final float bw = mVideoWidth;
        final float bh = mVideoHeight;
        float scale;
        switch (mVideoFitMode) {
            case 1:
                scale = vh / bh;
                break;
            case 2:
                scale = vw / bw;
                break;
            case 3:
                scale = Math.min(1.0f, Math.min(vw / bw, vh / bh));
                break;
            default:
                scale = Math.min(vw / bw, vh / bh);
                break;
        }
        scale *= mVideoZoom;
        final float drawWidth = bw * scale;
        final float drawHeight = bh * scale;
        final float left = (vw - drawWidth) / 2f;
        final float top = (vh - drawHeight) / 2f;
        Matrix matrix = new Matrix();
        // TextureView already stretches the buffer to its bounds; undo that stretch per axis.
        matrix.setScale(drawWidth / vw, drawHeight / vh);
        matrix.postTranslate(left, top);
        mVideoTexture.setTransform(matrix);
        // Explicit zoom may crop the picture; overlays must stay inside the visible viewport.
        float textureX = mVideoTexture.getX();
        float textureY = mVideoTexture.getY();
        mVideoRect.set(textureX + Math.max(0f, left), textureY + Math.max(0f, top),
                textureX + Math.min(vw, left + drawWidth),
                textureY + Math.min(vh, top + drawHeight));
        if (!mVideoRect.intersect(0f, 0f, mStage.getWidth(), mStage.getHeight())) {
            mVideoRect.setEmpty();
        }
        layoutVideoOverlays();
        updateVideoBarVisibility();
        String transformLog = "video transform view=" + vw + "x" + vh + " buffer=" + bw + "x" + bh
                + " draw=" + drawWidth + "x" + drawHeight + " offset=" + left + "," + top
                + " visible=" + mVideoRect + " fit=" + mVideoFitMode + " zoom=" + mVideoZoom;
        if (!transformLog.equals(mLastVideoTransformLog)) {
            mLastVideoTransformLog = transformLog;
            Log.i(TAG, transformLog);
        }
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    /** Retries an autoplay attempt that ran before the Surface existed. Without
     *  this the page stayed black with no hint and no player (the "视频打不开"
     *  case that left no trace in logcat). */
    private int mVideoWatchdogTries;
    private final Runnable mVideoWatchdog = new Runnable() {
        @Override
        public void run() {
            if (mDestroyed || !isVideoPage() || hasVideoEngine()) return;
            if (mVideoWatchdogTries++ >= 8) {
                showHint("视频未能启动：" + mPages.get(mIndex).getName());
                return;
            }
            File page = mPages.get(mIndex);
            Log.i(TAG, "video watchdog retry " + mVideoWatchdogTries
                    + " file=" + page.getName());
            playVideo(page);
            mMainHandler.postDelayed(this, 1000L);
        }
    };

    private void scheduleVideoWatchdog() {
        mMainHandler.removeCallbacks(mVideoWatchdog);
        if (!mSettings.bool(MangaSettings.READER_VIDEO_AUTOPLAY)) {
            return;   // user will start it by tapping
        }
        mMainHandler.postDelayed(mVideoWatchdog, 1200L);
    }

    private void playVideo(File page) {
        if (mDestroyed || !isVideoPage() || !page.equals(mPages.get(mIndex))) {
            return;
        }
        // Page opening and surface availability can request the same player concurrently.
        if (hasVideoEngine() && page.equals(mVideoPage)) {
            return;
        }
        if (mVideoSurface == null || !mVideoSurface.isValid()) {
            mPendingVideoPage = page;
            Log.i(TAG, "playVideo deferred: surface not ready yet");
            return; // Normal asynchronous surface creation, not a playback failure.
        }
        Log.i(TAG, "playVideo file=" + page.getName());
        stopVideo(false);
        final int generation = mLoadGeneration;
        final MediaPlayer player = new MediaPlayer();
        mVideoPrepared = false;
        mVideoPlayFailed = false;
        mVideoKickstartDone = false;
        mVideoPaused = false;  // a fresh player must not inherit a stale pause
        mMediaPlayer = player;
        mVideoPage = page;
        mVideoSeeking = false;
        mVideoSeekWaitingFinal = false;
        mMainHandler.removeCallbacks(mClearVideoSeekLock);
        showLoading("正在准备视频…", -1, -1, -1, -1);
        showHint("正在准备视频…");
        updateVideoControls();
        // Seek completion is the authoritative moment to release the UI lock.
        // Without this the 400ms tick would keep showing the pre-seek position
        // until the decoder caught up, which reads as "fast-forward failed".
        player.setOnSeekCompleteListener(mp -> {
            mMainHandler.post(() -> {
                if (player != mMediaPlayer || mDestroyed) return;
                final int gen = mVideoSeekGeneration;
                // Drop stale completions BEFORE touching the two-phase flag;
                // otherwise an old seek can consume the new seek's preroll state.
                if (gen != mVideoSeekGeneration) return;
                // Two-phase cached seek: the first completion is the preroll
                // point. Move to the exact target now that a keyframe has been
                // decoded, and keep the UI lock until the FINAL seek completes.
                if (mVideoSeekWaitingFinal) {
                    mVideoSeekWaitingFinal = false;
                    try {
                        mp.seekTo(mVideoSeekTargetMs);
                        Log.i(TAG, "two-phase seek final target=" + mVideoSeekTargetMs + "ms");
                    } catch (Exception ignored) { }
                    return;
                }
                // Paint our target, NOT getCurrentPosition(): at this instant
                // the decoder may still report the pre-seek position.
                paintVideoPosition(mVideoSeekTargetMs, mp.getDuration());
                // Drop stale completions from an earlier seek so they cannot
                // release a newer seek's lock prematurely.
                if (gen != mVideoSeekGeneration) return;
                mMainHandler.removeCallbacks(mClearVideoSeekLock);
                mClearVideoSeekLock.run();
            });
        });
        player.setOnPreparedListener(mp -> {
            // Player identity is the ONLY stable guard. Page-list growth during a
            // long buffer bumps mLoadGeneration and can clear mVideoPage briefly;
            // gating on either made prepare get dropped (stuck buffering).
            if (player != mMediaPlayer || mDestroyed) {
                Log.w(TAG, "onPrepared dropped: identity=" + (player == mMediaPlayer));
                return;
            }
            // Must precede transforms: size/layout can update progress immediately.
            mVideoPrepared = true;
            mVideoPlayFailed = false;
            hideLoading();
            mVideoWidth = mp.getVideoWidth();
            mVideoHeight = mp.getVideoHeight();
            Log.i(TAG, "video prepared " + mVideoWidth + "x" + mVideoHeight
                    + " duration=" + mp.getDuration());
            applyVideoTransform();
            updateVideoControls();
            startVideoTick();
            if (mSettings.bool(MangaSettings.PROGRESS_ENABLED)
                    && mSettings.bool(MangaSettings.PROGRESS_VIDEO)
                    && mSettings.bool(MangaSettings.READER_VIDEO_RESUME)) {
                int saved = progressPrefs().getInt(videoProgressKey(page), 0);
                if (saved > 0 && saved < mp.getDuration()) {
                    mVideoSeekGeneration++;
                    mVideoSeekTargetMs = saved;
                    mVideoSeeking = true;
                    mVideoSeekWaitingFinal = false;
                    mVideoSeekStartedAt = android.os.SystemClock.uptimeMillis();
                    mMainHandler.removeCallbacks(mClearVideoSeekLock);
                    mMainHandler.postDelayed(mClearVideoSeekLock, 150L);
                    mp.seekTo(saved);
                }
            }
            startPreparedVideo(mp);
            updateVideoControls();
        });
        player.setOnVideoSizeChangedListener((mp, width, height) -> {
            if (player == mMediaPlayer && mVideoPage != null && mVideoPage.equals(page)
                    && !mDestroyed && width > 0 && height > 0) {
                mVideoWidth = width;
                mVideoHeight = height;
                applyVideoTransform();
            }
        });
        player.setOnCompletionListener(mp -> {
            if (player != mMediaPlayer || mVideoPage == null || !mVideoPage.equals(page)
                    || !mVideoPrepared || mDestroyed) {
                return;
            }
            mVideoCompleted = true;
            progressPrefs().edit().putInt(videoProgressKey(page), 0).apply();
            if (mSettings.bool(MangaSettings.READER_VIDEO_NEXT_ON_END)
                    && mIndex + 1 < mPages.size()) {
                showPage(mIndex + 1);
            }
        });
        player.setOnErrorListener((mp, what, extra) -> {
            if (player == mMediaPlayer && mVideoPage != null && mVideoPage.equals(page)
                    && !mDestroyed) {
                mVideoPrepared = false;
                mVideoPlayFailed = true;  // keep buffering overlay from returning
                // Do NOT auto-advance on error. The next page is often a huge
                // image, so an unsupported codec turned into a "video failed"
                // hint followed immediately by a fatal Canvas crash.
                Log.e(TAG, "video error what=" + what + " extra=" + extra
                        + " file=" + page.getName());
                stopVideo(false);
                hideLoading();
                showHint("视频无法播放(what=" + what + "/extra=" + extra
                        + ")：" + page.getName());
            }
            return true;
        });
        // Remote videos (SMB/115) are tiny marker files. Download the real
        // bytes to a LOCAL file in the background, then play that local path.
        // A local file gives MediaPlayer its full (OS-cached, large) buffer and
        // removes all network jitter from the decoder - the only reliable fix
        // for the every-few-seconds stutter of MediaDataSource streaming.
        // Remote videos (SMB/115) are tiny marker files. Playback is done the
        // way NextPlayer does it (Media3 ExoPlayer + a stream opened at the
        // byte offset) instead of the old sparse local file: the local-file
        // path needed a "wait until this region is downloaded" lock for every
        // seek, and repeated seeks thrashed that lock until the UI looked
        // frozen. Streaming has no such lock - a seek just reopens the stream.
        // Extension-source video page: a marker holding the direct stream URL.
        // Streaming it keeps mixed chapters (clip + photo set) usable instead of
        // waiting forever for a multi-megabyte download of page 0.
        if (mRemoteManga == null && SourceVideo.isMarker(page)) {
            try { player.reset(); player.release(); } catch (Throwable ignored) { }
            if (mMediaPlayer == player) mMediaPlayer = null;
            startExoSourceVideo(page);
            return;
        }
        if (mRemoteManga != null && RemoteManga.isVideoMarker(page)) {
            RemoteManga.PageInfo pi = RemoteManga.readVideoMarker(page);
            try { player.reset(); player.release(); } catch (Throwable ignored) { }
            if (mMediaPlayer == player) mMediaPlayer = null;
            startExoVideo(page, pi);
            return;
        }
        prepareLocalPathVideo(player, page);
    }

    /** A seek that never becomes ready used to leave the buffering overlay on
     *  screen forever, which reads as a frozen reader. After 12 s we surface a
     *  hint and give the UI back while the loader keeps working. */
    private long mExoBufferingSince;
    private final Runnable mExoStallCheck = new Runnable() {
        @Override
        public void run() {
            if (mDestroyed || mExoPlayer == null || mExoBufferingSince == 0L) {
                return;
            }
            long waited = android.os.SystemClock.uptimeMillis() - mExoBufferingSince;
            if (waited >= 12000L) {
                Log.w(TAG, "exo buffering stuck " + waited + "ms, releasing UI");
                mExoBufferingSince = 0L;
                hideLoading();
                showHint("缓冲超时（" + (waited / 1000) + "s），可再拖一次或返回");
                return;
            }
            mMainHandler.postDelayed(this, 2000L);
        }
    };

    /** Opens an SMB/115 video with Media3 ExoPlayer, the mature open-source
     *  playback engine. ExoPlayer handles network buffering, seeking, A/V sync
     *  and MediaCodec decoding; the only custom part is the byte transport
     *  (SMB random-access reader / 115 HTTP Range). */
    /** Resets every playback flag and waits for the SurfaceTexture. Returns
     *  false when the surface is not ready yet (the watchdog retries). */
    private boolean beginExoPage(final File page) {
        stopVideo(false);
        mVideoPrepared = false;
        mVideoPlayFailed = false;
        mVideoCompleted = false;
        mVideoPaused = false;
        mVideoPage = page;
        mVideoSeeking = false;
        mVideoSeekWaitingFinal = false;
        mVideoKickstartDone = true;   // ExoPlayer does not need the frame kick
        mExoResumeApplied = false;
        updateVideoControls();
        if (mVideoSurface == null) {
            // SurfaceTexture not ready yet; the watchdog retries shortly.
            mPendingVideoPage = page;
            Log.i(TAG, "startExoVideo deferred: surface not ready");
            scheduleVideoWatchdog();
            return false;
        }
        return true;
    }

    /** Plays a video page of an extension source straight from its URL. */
    private void startExoSourceVideo(final File page) {
        if (!beginExoPage(page)) {
            return;
        }
        final SourceVideo.Stream stream = SourceVideo.read(page);
        if (stream == null) {
            mVideoPlayFailed = true;
            hideLoading();
            showHint("视频信息读取失败：" + page.getName());
            return;
        }
        showLoading("正在连接视频…", -1, -1, -1, -1);
        androidx.media3.datasource.DefaultHttpDataSource.Factory http =
                new androidx.media3.datasource.DefaultHttpDataSource.Factory()
                        .setUserAgent("Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36"
                                + " (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36")
                        .setAllowCrossProtocolRedirects(true)
                        .setConnectTimeoutMs(20000)
                        .setReadTimeoutMs(30000);
        final java.util.Map<String, String> headers = new java.util.HashMap<>();
        if (stream.headers != null) {
            headers.putAll(stream.headers);
        }
        // Membership clips are served only to a logged-in session. Extensions
        // share the WebView cookie jar, so the login the user already did in
        // the browser applies here too - ExoPlayer just needs it as a header.
        try {
            String cookie = android.webkit.CookieManager.getInstance().getCookie(stream.url);
            if (cookie != null && !cookie.isEmpty()) {
                headers.put("Cookie", cookie);
            }
        } catch (Throwable ignored) { }
        if (!headers.isEmpty()) {
            http.setDefaultRequestProperties(headers);
        }
        startExoWithFactory(page, stream.url, http);
    }

    private void startExoVideo(final File page, final RemoteManga.PageInfo pi) {
        if (!beginExoPage(page)) {
            return;
        }
        if (pi == null) {
            mVideoPlayFailed = true;
            hideLoading();
            showHint("视频信息读取失败：" + page.getName());
            return;
        }
        showLoading("正在连接视频…", -1, -1, -1, -1);
        try {
            final RemoteManga.VideoStream stream = mRemoteManga.openVideoStream(pi);
            if (stream == null || stream.uri == null || stream.uri.isEmpty()) {
                mVideoPlayFailed = true;
                hideLoading();
                showHint("视频地址获取失败：" + page.getName());
                return;
            }
            final androidx.media3.datasource.DataSource.Factory factory;
            if (stream.reader != null) {
                factory = new com.igalia.wolvic.manga.ReaderVideoDataSource.Factory(
                        mRemoteManga, pi, android.net.Uri.parse(stream.uri));
            } else {
                androidx.media3.datasource.DefaultHttpDataSource.Factory http =
                        new androidx.media3.datasource.DefaultHttpDataSource.Factory()
                                .setUserAgent("Mozilla/5.0 115Browser/27.0.5.7")
                                .setAllowCrossProtocolRedirects(true)
                                .setConnectTimeoutMs(15000)
                                .setReadTimeoutMs(20000);
                if (stream.headers != null) {
                    http.setDefaultRequestProperties(stream.headers);
                }
                factory = http;
            }
            startExoWithFactory(page, stream.uri, factory);
        } catch (Throwable e) {
            Log.e(TAG, "ExoPlayer create failed: " + e.getMessage(), e);
            releaseExo();
            mVideoPlayFailed = true;
            hideLoading();
            showHint("视频打开失败：" + e.getMessage());
        }
    }

    /** Creates ExoPlayer over [factory] and plays [uri]; shared by SMB/115 and
     *  extension-source videos so both get the same buffer / seek tuning. */
    private void startExoWithFactory(final File page, final String uri,
                                     final androidx.media3.datasource.DataSource.Factory factory) {
        try {
            final androidx.media3.exoplayer.ExoPlayer exo =
                    new androidx.media3.exoplayer.ExoPlayer.Builder(getContext())
                            .setMediaSourceFactory(
                                    new androidx.media3.exoplayer.source.DefaultMediaSourceFactory(factory))
                            // A 4K LAN stream needs a much deeper buffer than the
                            // 50 s / 64 MB default: with the default the loader
                            // sat right at the bitrate and any smbj hiccup showed
                            // up as a rebuffer ("一直在缓冲"). 30 s minimum,
                            // 180 s max, 192 MB target.
                            .setLoadControl(new androidx.media3.exoplayer.DefaultLoadControl.Builder()
                                    // 800 ms to start / 1500 ms after a rebuffer:
                                    // the old 2 s/5 s values made every seek sit
                                    // on "正在缓冲" for seconds before resuming.
                                    .setBufferDurationsMs(30000, 180000, 800, 1500)
                                    .setTargetBufferBytes(192 * 1024 * 1024)
                                    .build())
                            .build();
            mExoPlayer = exo;
            mExoListener = new androidx.media3.common.Player.Listener() {
                @Override
                public void onPlaybackStateChanged(int state) {
                    if (exo != mExoPlayer || mDestroyed) return;
                    switch (state) {
                        case androidx.media3.common.Player.STATE_BUFFERING:
                            if (!mVideoPlayFailed) {
                                showLoading("正在缓冲视频…", -1, -1, -1, -1);
                                if (mExoBufferingSince == 0L) {
                                    mExoBufferingSince = android.os.SystemClock.uptimeMillis();
                                    mMainHandler.removeCallbacks(mExoStallCheck);
                                    mMainHandler.postDelayed(mExoStallCheck, 2000L);
                                }
                            }
                            break;
                        case androidx.media3.common.Player.STATE_READY:
                            mExoBufferingSince = 0L;
                            mMainHandler.removeCallbacks(mExoStallCheck);
                            mVideoPrepared = true;
                            mVideoPlayFailed = false;
                            hideLoading();
                            startVideoTick();
                            updateVideoControls();
                            postInvalidate();
                            if (!mExoResumeApplied) {
                                mExoResumeApplied = true;
                                if (mSettings.bool(MangaSettings.PROGRESS_ENABLED)
                                        && mSettings.bool(MangaSettings.PROGRESS_VIDEO)
                                        && mSettings.bool(MangaSettings.READER_VIDEO_RESUME)) {
                                    int saved = progressPrefs().getInt(videoProgressKey(page), 0);
                                    long dur = exo.getDuration();
                                    if (saved > 1000 && dur > 0
                                            && dur != androidx.media3.common.C.TIME_UNSET
                                            && saved < dur - 3000) {
                                        exo.seekTo(saved);
                                        Log.i(TAG, "ExoPlayer resume " + saved + "ms");
                                    }
                                }
                            }
                            break;
                        case androidx.media3.common.Player.STATE_ENDED:
                            mExoBufferingSince = 0L;
                            mMainHandler.removeCallbacks(mExoStallCheck);
                            mVideoCompleted = true;
                            progressPrefs().edit().putInt(videoProgressKey(page), 0).apply();
                            if (mSettings.bool(MangaSettings.READER_VIDEO_NEXT_ON_END)
                                    && mIndex + 1 < mPages.size()) {
                                showPage(mIndex + 1);
                            }
                            break;
                        default:
                            break;
                    }
                }

                @Override
                public void onPlayerError(androidx.media3.common.PlaybackException error) {
                    if (exo != mExoPlayer || mDestroyed) return;
                    mVideoPlayFailed = true;
                    mVideoPrepared = false;
                    Log.e(TAG, "ExoPlayer error: " + error.getErrorCodeName()
                            + " " + error.getMessage(), error);
                    hideLoading();
                    showHint("视频无法播放(" + error.getErrorCodeName() + ")：" + page.getName());
                }

                @Override
                public void onVideoSizeChanged(androidx.media3.common.VideoSize size) {
                    if (exo != mExoPlayer || mDestroyed
                            || size.width <= 0 || size.height <= 0) return;
                    mVideoWidth = size.width;
                    mVideoHeight = size.height;
                    applyVideoTransform();
                    postInvalidate();
                }

                @Override
                public void onIsPlayingChanged(boolean isPlaying) {
                    if (exo != mExoPlayer || mDestroyed) return;
                    updateVideoControls();
                }
            };
            exo.addListener(mExoListener);
            exo.setVideoSurface(mVideoSurface);
            exo.setMediaItem(androidx.media3.common.MediaItem.fromUri(uri));
            exo.setPlayWhenReady(true);
            exo.prepare();
            mMainHandler.removeCallbacks(mVideoWatchdog);
            mVideoDataSource = null;
            Log.i(TAG, "ExoPlayer open " + uri);
        } catch (Throwable e) {
            Log.e(TAG, "ExoPlayer create failed: " + e.getMessage(), e);
            releaseExo();
            mVideoPlayFailed = true;
            hideLoading();
            showHint("视频打开失败：" + e.getMessage());
        }
    }

    private void releaseExo() {
        mExoBufferingSince = 0L;
        mMainHandler.removeCallbacks(mExoStallCheck);
        final androidx.media3.exoplayer.ExoPlayer exo = mExoPlayer;
        mExoPlayer = null;
        if (exo != null) {
            try {
                if (mExoListener != null) exo.removeListener(mExoListener);
                exo.setVideoSurface(null);
                exo.stop();
                exo.clearMediaItems();
                exo.release();
            } catch (Throwable ignored) { }
        }
        mExoListener = null;
    }

    /** Starts a background download of a remote video into the local cache,
     *  then plays the local file once the head is ready. */
    private void startLocalVideoCache(final MediaPlayer player, final File page,
                                      final int generation) {
        RemoteManga.PageInfo pi = RemoteManga.readVideoMarker(page);
        if (pi == null) {
            hideLoading();
            showHint("视频信息读取失败：" + page.getName());
            return;
        }
        PrefetchVideoDataSource.Reader reader = mRemoteManga.openVideoReader(pi);
        if (reader == null) {
            // Fallback: lazy MediaDataSource streaming if this source has no
            // reader implementation.
            try {
                android.media.MediaDataSource ds = mRemoteManga.openVideo(pi);
                if (ds != null) {
                    mVideoDataSource = ds;
                    player.setDataSource(ds);
                    player.setSurface(mVideoSurface);
                    player.prepareAsync();
                    return;
                }
            } catch (Exception e) {
                Log.w(TAG, "video stream fallback failed: " + e.getMessage());
            }
            hideLoading();
            showHint("该网盘暂不支持在线视频");
            return;
        }
        long size = pi.size > 0 ? pi.size : -1L;
        File cacheDir = new File(getContext().getExternalCacheDir(), "video-cache");
        String name = Integer.toHexString((mRemoteManga.key() + "|" + pi.id).hashCode()) + ".mp4";
        final File local = new File(cacheDir, name);
        // "视频预缓冲" setting: how much of the head to download before play.
        int preMb = mSettings.integer(MangaSettings.VIDEO_BUFFER_MB);
        if (preMb < 8 || preMb > 64) preMb = 12; // migrate old 4/12/20 values
        final long prefetchBytes = preMb * 1024L * 1024L;
        // Both onReady and onProgress run on the CACHE WORKER thread. Guard the
        // one-shot setDataSource/prepareAsync with an atomic flag so it fires on
        // EITHER callback - a dropped onReady can no longer strand the player.
        final java.util.concurrent.atomic.AtomicBoolean prepareStarted =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final Runnable doPrepare = () -> {
            if (!prepareStarted.compareAndSet(false, true)) return;
            if (player != mMediaPlayer || mDestroyed) {
                Log.w(TAG, "doPrepare skipped: identity="
                        + (player == mMediaPlayer) + " destroyed=" + mDestroyed);
                return;
            }
            long len = local.length();
            Log.i(TAG, "doPrepare setDataSource(direct) " + local.getName() + " len=" + len);
            try {
                if (len <= 0) throw new IllegalStateException("缓存文件为空");
                player.setDataSource(local.getAbsolutePath());
                player.setSurface(mVideoSurface);
                player.prepareAsync();
                Log.i(TAG, "playing local cached video " + local.getName());
            } catch (Exception e) {
                Log.e(TAG, "local video setDataSource failed: " + e.getMessage());
                mMainHandler.post(() -> {
                    hideLoading();
                    showHint("视频打开失败：" + e.getMessage());
                });
            }
        };
        com.igalia.wolvic.manga.VideoFileCache cache =
                new com.igalia.wolvic.manga.VideoFileCache(reader, local, size,
                        new com.igalia.wolvic.manga.VideoFileCache.Callback() {
                            @Override public void onReady(File f) {
                                // Direct call on the worker thread: never post to the
                                // main thread here, it can stall during Activity pause.
                                doPrepare.run();
                            }
                            @Override public void onProgress(long done, long total) {
                                // Do NOT trigger prepare from progress: fillRange()
                                // reports head-download progress too, so reaching
                                // prefetchBytes/2 happens BEFORE head+tail are both
                                // written -> prepare reads a half-written moov and
                                // fails with what=1 (the "SMB video won't play"
                                // symptom). onReady() is the authoritative signal:
                                // it fires only after head AND tail are real bytes.
                                mMainHandler.post(() -> {
                                    if (player != mMediaPlayer || mDestroyed
                                            || mVideoPrepared || mVideoPlayFailed
                                            || mVideoPage == null || !mVideoPage.equals(page)) return;
                                    if (mLoadBytesStartMs <= 0L) {
                                        mLoadBytesStartMs = System.currentTimeMillis();
                                    }
                                    int pct = total > 0 ? (int) (done * 100 / total) : -1;
                                    showLoading(pct >= 0 ? "正在缓冲视频 " + pct + "%" : "正在缓冲视频…",
                                            pct >= 0 ? pct : -1, pct >= 0 ? 100 : -1,
                                            done, total);
                                });
                            }
                            @Override public void onError(String msg) {
                                mMainHandler.post(() -> {
                                    if (player != mMediaPlayer || mDestroyed) return;
                                    mVideoPlayFailed = true;
                                    hideLoading();
                                    showHint("视频缓冲失败：" + msg);
                                });
                            }
                        }, prefetchBytes);
        mVideoFileCache = cache;
        cache.start();
    }

    /** Plays a local / extension-source video directly from its path. */
    private void prepareLocalPathVideo(MediaPlayer player, File page) {
        try {
            player.setDataSource(page.getAbsolutePath());
            player.setSurface(mVideoSurface);
            player.prepareAsync();
        } catch (Exception e) {
            Log.e(TAG, "setDataSource failed: " + e.getMessage(), e);
            if (player == mMediaPlayer) {
                stopVideo(false);
                hideLoading();
                showHint("视频无法打开：" + page.getName() + " · " + e.getMessage());
            }
        }
    }

    private void stopVideo(boolean savePosition) {
        stopVideoTick();
        mMainHandler.removeCallbacks(mVideoWatchdog);
        MediaPlayer player = mMediaPlayer;
        // Save BEFORE clearing the engine, otherwise persistState() has no
        // player to read the current playback position from.
        if (savePosition) {
            persistState();
        }
        releaseExo();
        mVideoPrepared = false;
        mMediaPlayer = null;
        mVideoPage = null;
        mPendingVideoPage = null;
        mVideoSeekDragging = false;
        mVideoSeeking = false;
        mVideoSeekWaitingFinal = false;
        mExoResumeApplied = false;
        mMainHandler.removeCallbacks(mClearVideoSeekLock);
        showVideoBar(false);
        updateVideoControls();
        if (player != null) {
            try {
                player.setOnPreparedListener(null);
                player.setOnSeekCompleteListener(null);
                player.setOnCompletionListener(null);
                player.setOnVideoSizeChangedListener(null);
                player.setOnErrorListener(null);
                player.reset();
                player.release();
            } catch (Exception ignored) {
            }
        }
        // Close the lazy network stream after the engine has released it.
        if (mVideoDataSource != null) {
            try { mVideoDataSource.close(); } catch (Exception ignored) { }
            mVideoDataSource = null;
        }
        // Stop any background local-cache download for this video. A fully
        // downloaded file is kept for instant replay next time.
        if (mVideoFileCache != null) {
            mVideoFileCache.cancel();
            mVideoFileCache = null;
        }
    }

    // ---------------------------------------------------------- lifecycle

    @Override
    protected void onDismiss() {
        Context context = getContext();
        if (context instanceof VRBrowserActivity) {
            ((VRBrowserActivity) context).closeMangaReader();
        }
    }

    @Override
    public void onPause() {
        mVideoPaused = true;
        persistState();
        if (mVideoPrepared && isVideoPlaying()) {
            videoPause();
        }
        cancelAuto();
    }

    @Override
    public void onResume() {
        mVideoPaused = false;
        updateWidget();
        if (isVisible() && mVideoPrepared && hasVideoEngine() && !mVideoCompleted) {
            videoStart();
        }
        if (isVisible() && mSettings.bool(MangaSettings.READER_AUTO_ADVANCE)) {
            scheduleAuto();
        }
    }

    @Override
    public void setVisible(boolean aVisible) {
        super.setVisible(aVisible);
        if (!aVisible) {
            persistState();
            cancelAuto();
            if (mVideoPrepared && isVideoPlaying()) {
                videoPause();
            }
        }
    }

    @Override
    public void hide(@HideFlags int aHideFlags) {
        if (aHideFlags == REMOVE_WIDGET && !mDestroyed) {
            mDestroyed = true;
            mLoadGeneration++;
            m3dToken++;
            release3d();
            cancelAuto();
            stopJoyTick();
            stopVideo(true);
            mExecutor.shutdownNow();
            mPreloadExecutor.shutdownNow();
            mScaleUpdatePending = false;
            mMainHandler.removeCallbacksAndMessages(null);
            if (mVideoSurface != null) {
                mVideoSurface.release();
                mVideoSurface = null;
            }
            mCache.evictAll();
        }
        super.hide(aHideFlags);
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
        if (mDestroyed || surface != mVideoTexture.getSurfaceTexture()) {
            return;
        }
        if (surface != mVideoSurfaceTexture || mVideoSurface == null) {
            if (mVideoSurface != null) {
                stopVideo(true);
                mVideoSurface.release();
            }
            mVideoSurfaceTexture = surface;
            mVideoSurface = new Surface(surface);
        }
        Log.i(TAG, "surface available " + width + "x" + height + " video=" + isVideoPage());
        if (isVideoPage() && (mPages.get(mIndex).equals(mPendingVideoPage)
                || mSettings.bool(MangaSettings.READER_VIDEO_AUTOPLAY))) {
            playVideo(mPages.get(mIndex));
        }
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
        if (!mDestroyed && surface == mVideoSurfaceTexture) {
            applyVideoTransform();
        }
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
        if (surface != mVideoSurfaceTexture) {
            return true;
        }
        File pending = mVideoPage != null ? mVideoPage : mPendingVideoPage;
        stopVideo(true);
        mPendingVideoPage = mDestroyed ? null : pending;
        if (mVideoSurface != null) {
            mVideoSurface.release();
            mVideoSurface = null;
        }
        mVideoSurfaceTexture = null;
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture surface) {
        // CRITICAL for VR: UIWidget only captures the view tree into the VR
        // surface when the view invalidates. TextureView video frames bypass
        // invalidate(), so the VR surface would freeze black while the decoder
        // runs normally -- the exact "black until a stick nudge" symptom. A
        // seek happened to invalidate via setProgress(), which is why nudging
        // fixed it. Bridge every decoded frame to a throttled invalidate so the
        // VR layer keeps showing live video. Throttled to ~30 fps to avoid
        // re-compositing the whole widget tree on every decoded frame.
        if (mDestroyed || surface != mVideoSurfaceTexture || !mVideoPrepared) {
            return;
        }
        long now = android.os.SystemClock.uptimeMillis();
        if (now - mLastVideoFramePushMs >= VIDEO_FRAME_PUSH_INTERVAL_MS) {
            mLastVideoFramePushMs = now;
            postInvalidate();
        }
    }

    private SharedPreferences progressPrefs() {
        return getContext().getSharedPreferences(MangaSettings.PROGRESS_PREFS, Context.MODE_PRIVATE);
    }

    private String pageProgressKey() {
        return "page:" + (mFolder == null ? "" : mFolder.getAbsolutePath());
    }

    private static String videoProgressKey(File page) {
        return "video:" + page.getAbsolutePath();
    }

    /**
     * Paints one eye per draw pass. Living inside the page container means the
     * reader's own black backdrop no longer covers it, and the per-eye clip and
     * squeeze applied by {@link #dispatchDraw} reach this canvas unchanged.
     */
    private final class StereoLayerView extends View {
        StereoLayerView(Context aContext) {
            super(aContext);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (!mStereoDraw || mDestroyed || m3dEyes == null) {
                return;
            }
            // Without a measured page there is no transform to paint with;
            // drawing anyway would show an unscaled page in a corner.
            if (mPageImage == null || mPageImage.getWidth() <= 0) {
                return;
            }
            final int w = getWidth();
            final int h = getHeight();
            if (w < 4 || h < 4) {
                return;
            }
            final float half = w / 2f;
            for (int eye = 0; eye < 2; eye++) {
                canvas.save();
                canvas.clipRect(eye * half, 0f, eye * half + half, h);
                canvas.translate(eye * half, 0f);
                canvas.scale(0.5f, 1f);
                drawStereoPage(canvas, eye);
                canvas.restore();
            }
        }
    }
}
