/* -*- Mode: Java; c-basic-offset: 4; tab-width: 4; indent-tabs-mode: nil; -*-
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package com.igalia.wolvic;

import static com.igalia.wolvic.ui.widgets.UIWidget.REMOVE_WIDGET;

import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.SurfaceTexture;
import android.net.Uri;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.util.Pair;
import android.view.KeyEvent;

import com.igalia.wolvic.manga.MangaChapterSession;
import com.igalia.wolvic.manga.MangaKeyCapture;
import com.igalia.wolvic.manga.MangaSettings;
import com.igalia.wolvic.manga.MangaSourceManager;
import android.view.Surface;
import android.view.View;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.FragmentController;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.LifecycleOwnerKt;
import androidx.lifecycle.LifecycleRegistry;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModelStore;
import androidx.lifecycle.ViewModelStoreOwner;
import androidx.preference.PreferenceManager;

import com.igalia.wolvic.audio.AndroidMediaPlayer;
import com.igalia.wolvic.audio.AndroidMediaPlayerSoundPool;
import com.igalia.wolvic.audio.AudioEngine;
import com.igalia.wolvic.browser.Accounts;
import com.igalia.wolvic.browser.Media;
import com.igalia.wolvic.browser.PermissionDelegate;
import com.igalia.wolvic.browser.SettingsStore;
import com.igalia.wolvic.browser.api.WRuntime;
import com.igalia.wolvic.browser.api.WSession;
import com.igalia.wolvic.browser.engine.EngineProvider;
import com.igalia.wolvic.browser.engine.Session;
import com.igalia.wolvic.browser.engine.SessionStore;
import com.igalia.wolvic.geolocation.GeolocationWrapper;
import com.igalia.wolvic.input.MotionEventGenerator;
import com.igalia.wolvic.search.SearchEngineWrapper;
import com.igalia.wolvic.speech.SpeechRecognizer;
import com.igalia.wolvic.speech.SpeechServices;
import com.igalia.wolvic.telemetry.OpenTelemetry;
import com.igalia.wolvic.telemetry.TelemetryService;
import com.igalia.wolvic.ui.OffscreenDisplay;
import com.igalia.wolvic.ui.adapters.Language;
import com.igalia.wolvic.ui.widgets.AbstractTabsBar;
import com.igalia.wolvic.ui.widgets.AppServicesProvider;
import com.igalia.wolvic.ui.widgets.HorizontalTabsBar;
import com.igalia.wolvic.ui.widgets.KeyboardWidget;
import com.igalia.wolvic.ui.widgets.MangaLibraryWidget;
import com.igalia.wolvic.ui.widgets.Manga3DPanelWidget;
import com.igalia.wolvic.ui.widgets.MangaReaderWidget;
import com.igalia.wolvic.ui.widgets.NavigationBarWidget;
import com.igalia.wolvic.ui.widgets.OverlayContentWidget;
import com.igalia.wolvic.ui.widgets.RootWidget;
import com.igalia.wolvic.ui.widgets.TrayWidget;
import com.igalia.wolvic.ui.widgets.UISurfaceTextureRenderer;
import com.igalia.wolvic.ui.widgets.UIWidget;
import com.igalia.wolvic.ui.widgets.VerticalTabsBar;
import com.igalia.wolvic.ui.widgets.WebXRInterstitialWidget;
import com.igalia.wolvic.ui.widgets.Widget;
import com.igalia.wolvic.ui.widgets.WidgetManagerDelegate;
import com.igalia.wolvic.ui.widgets.WidgetPlacement;
import com.igalia.wolvic.ui.widgets.WindowWidget;
import com.igalia.wolvic.ui.widgets.Windows;
import com.igalia.wolvic.ui.widgets.settings.SettingsView;
import com.igalia.wolvic.ui.widgets.dialogs.LegalDocumentDialogWidget;
import com.igalia.wolvic.ui.widgets.dialogs.PromptDialogWidget;
import com.igalia.wolvic.ui.widgets.dialogs.SendTabDialogWidget;
import com.igalia.wolvic.ui.widgets.dialogs.WhatsNewWidget;
import com.igalia.wolvic.ui.widgets.menus.VideoProjectionMenuWidget;
import com.igalia.wolvic.utils.BitmapCache;
import com.igalia.wolvic.utils.ConnectivityReceiver;
import com.igalia.wolvic.utils.DeviceType;
import com.igalia.wolvic.utils.LocaleUtils;
import com.igalia.wolvic.utils.StringUtils;
import com.igalia.wolvic.utils.SystemUtils;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import kotlinx.coroutines.CoroutineScope;

public class VRBrowserActivity extends PlatformActivity implements WidgetManagerDelegate,
        ComponentCallbacks2, LifecycleOwner, ViewModelStoreOwner, SharedPreferences.OnSharedPreferenceChangeListener, PlatformActivityPlugin.PlatformActivityPluginListener {

    public static final String CUSTOM_URI_SCHEME = "wolvic";
    public static final String CUSTOM_URI_HOST = "com.igalia.wolvic";
    public static final String EXTRA_INTENT_CMD = "intent_cmd";
    public static final String JSON_OVR_SOCIAL_LAUNCH = "ovr_social_launch";
    public static final String JSON_DEEPLINK_MESSAGE = "deeplink_message";
    public static final String EXTRA_URL = "url";
    public static final String EXTRA_OPEN_IN_BACKGROUND = "background";
    public static final String EXTRA_CREATE_NEW_WINDOW = "create_new_window";
    public static final String EXTRA_HIDE_WEBXR_INTERSTITIAL = "hide_webxr_interstitial";
    public static final String EXTRA_HIDE_WHATS_NEW = "hide_whats_new";
    public static final String EXTRA_KIOSK = "kiosk";
    private static final long BATTERY_UPDATE_INTERVAL = 60 * 1_000_000_000L; // 60 seconds

    private boolean mLaunchImmersive = false;
    public static final String EXTRA_LAUNCH_IMMERSIVE = "launch_immersive";
    // Element where a click would be simulated to launch the WebXR experience.
    public static final String EXTRA_LAUNCH_IMMERSIVE_PARENT_XPATH = "launch_immersive_parent_xpath";
    public static final String EXTRA_LAUNCH_IMMERSIVE_ELEMENT_XPATH = "launch_immersive_element_xpath";

    private boolean shouldRestoreHeadLockOnVRVideoExit;

    private LifecycleRegistry mLifeCycle;

    @NonNull
    @Override
    public Lifecycle getLifecycle() {
        // Ensure that mLifeCycle is initialized, because this method
        // may be called early by a superclass at construction time.
        return getLifecycleRegistry();
    }

    private LifecycleRegistry getLifecycleRegistry() {
        if (mLifeCycle == null) {
            mLifeCycle = new LifecycleRegistry(this);
        }
        return mLifeCycle;
    }

    public CoroutineScope getCoroutineScope() {
        return LifecycleOwnerKt.getLifecycleScope(this);
    }

    private final ViewModelStore mViewModelStore;

    @NonNull
    @Override
    public ViewModelStore getViewModelStore() {
        return mViewModelStore;
    }

    public VRBrowserActivity() {
        getLifecycleRegistry().setCurrentState(Lifecycle.State.INITIALIZED);

        mViewModelStore = new ViewModelStore();
    }

    class SwipeRunnable implements Runnable {
        boolean mCanceled = false;
        @Override
        public void run() {
            if (!mCanceled) {
                mLastGesture = NoGesture;
            }
        }
    }

    // Used to load the 'native-lib' library on application startup.
    static {
        System.loadLibrary("native-lib");
    }

    static final int NoGesture = -1;
    static final int GestureSwipeLeft = 0;
    static final int GestureSwipeRight = 1;
    static final int SwipeDelay = 1000; // milliseconds
    static final long RESET_CRASH_COUNT_DELAY = 5000;
    static final int UPDATE_NATIVE_WIDGETS_DELAY = 50; // milliseconds

    static final String LOGTAG = SystemUtils.createLogtag(VRBrowserActivity.class);

    // Auto Backup restricted-mode recovery (see onCreate). When the system runs the app in restricted
    // backup mode the base android.app.Application is bound instead of VRBrowserApplication; we detect that
    // and restart into a fresh process. These guard against a restart storm if a backup is still active.
    private static final String KEY_RESTRICTED_MODE_RESTART = "restricted_mode_restart_uptime";
    private static final long RESTRICTED_RESTART_WINDOW_MS = 10_000L;
    // How far the window travels for a given amount of hand travel. The distance range
    // spanned by window_world_z_min..max is wider than a comfortable reach, so the hand
    // needs amplifying to cover it: at 2.0 half a reach covers the whole range.
    private static final float WINDOW_MOVE_GAIN = 2.0f;

    ConcurrentHashMap<Integer, Widget> mWidgets;
    private int mWidgetHandleIndex = 1;
    AudioEngine mAudioEngine;
    OffscreenDisplay mOffscreenDisplay;
    FrameLayout mWidgetContainer;
    int mLastGesture;
    SwipeRunnable mLastRunnable;
    Handler mHandler = new Handler(Looper.getMainLooper());
    Windows mWindows;
    RootWidget mRootWidget;
    KeyboardWidget mKeyboard;
    NavigationBarWidget mNavigationBar;
    AbstractTabsBar mTabsBar;
    TrayWidget mTray;
    WhatsNewWidget mWhatsNewWidget = null;
    WebXRInterstitialWidget mWebXRInterstitial;
    private MangaLibraryWidget mMangaLibrary;

    /** ADB/automation hook: am broadcast -a com.gzkj.mangahubvr.SYNC */
    private final BroadcastReceiver mMangaSyncReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (mMangaLibrary != null) {
                mMangaLibrary.syncFromExternal();
            }
        }
    };
    private MangaReaderWidget mMangaReader;
    private MangaLibraryWidget.MangaDragBarWidget mMangaDragBar;
    /** Floating 2D->3D panel; a separate quad because the reader surface is
     *  cropped per eye while stereo is on (see Manga3DPanelWidget). */
    private Manga3DPanelWidget mManga3DPanel;
    /** Handle of the manga surface the tray is currently parented to; -1 when
     *  the tray is attached to the browser window. */
    private int mMangaTrayParentHandle = -1;
    private static final int UI_LIBRARY = 0;
    private static final int UI_READER = 1;
    private static final int UI_BROWSER = 2;
    private int mMangaUiMode = UI_LIBRARY;
    private String mMangaPage = "LIBRARY";
    private int mLastNativeKey = 0;
    private long mLastNativeKeyTime = 0L;
    private final Runnable mMangaBrowserBackHandler = this::showMangaLibraryFromBrowser;
    private boolean mMangaBrowserBackHandlerActive;
    /** Back handler for manga UI modes (reader -> bookshelf, bookshelf -> up). */
    private Runnable mMangaBackHandler;
    private int mMangaBackHandlerMode = -1;
    private boolean mMangaMode = true;
    PermissionDelegate mPermissionDelegate;
    LinkedList<UpdateListener> mWidgetUpdateListeners;
    LinkedList<PermissionListener> mPermissionListeners;
    LinkedList<FocusChangeListener> mFocusChangeListeners;
    LinkedList<WorldClickListener> mWorldClickListeners;
    LinkedList<WebXRListener> mWebXRListeners;
    LinkedList<Runnable> mBackHandlers;
    private final MutableLiveData<Boolean> mIsPresentingImmersive = new MutableLiveData<>(false);
    private long mImmersiveStartMs; // For telemetry, the time when immersive mode was entered.
    private Thread mUiThread;
    private LinkedList<Pair<Object, Float>> mBrightnessQueue;
    private Pair<Object, Float> mCurrentBrightness;
    private SearchEngineWrapper mSearchEngineWrapper;
    private SettingsStore mSettings;
    private SharedPreferences mPrefs;
    private boolean mConnectionAvailable = true;
    private Widget mActiveDialog;
    private Set<String> mPoorPerformanceAllowList;
    private float mCurrentCylinderDensity = 0;
    private boolean mHideWebXRIntersitial = false;
    private FragmentController mFragmentController;
    private LinkedHashMap<Integer, WidgetPlacement> mPendingNativeWidgetUpdates = new LinkedHashMap<>();
    private ScheduledThreadPoolExecutor mPendingNativeWidgetUpdatesExecutor = new ScheduledThreadPoolExecutor(1);
    private ScheduledFuture<?> mNativeWidgetUpdatesTask = null;
    private Media mPrevActiveMedia = null;
    private boolean mIsPassthroughEnabled = false;
    private boolean mIsHandTrackingEnabled = true;
    private boolean mIsHandTrackingSupported = false;
    private boolean mAreControllersAvailable = false;
    private long mLastBatteryUpdate = System.nanoTime();
    private int mLastBatteryLevel = -1;
    private PlatformActivityPlugin mPlatformPlugin;
    private int mLastMotionEventWidgetHandle;
    private boolean mIsEyeTrackingSupported;
    private String mImmersiveParentElementXPath;
    private String mImmersiveTargetElementXPath;
    private OptionalInt mMaxCompositionLayers = OptionalInt.empty();
    private LinkedList<CheckCompositionLayersCallback> mCompositionLayersPendingCallbacks;

    private ViewTreeObserver.OnGlobalFocusChangeListener globalFocusListener = new ViewTreeObserver.OnGlobalFocusChangeListener() {
        @Override
        public void onGlobalFocusChanged(View oldFocus, View newFocus) {
            Log.d(LOGTAG, "======> OnGlobalFocusChangeListener: old(" + oldFocus + ") new(" + newFocus + ")");
            // TODO: Which controller should we send the haptic feedback to ?
            triggerHapticFeedback(0);
            for (FocusChangeListener listener: mFocusChangeListeners) {
                listener.onGlobalFocusChanged(oldFocus, newFocus);
            }
        }
    };

    @Override
    protected void attachBaseContext(Context base) {
        Context newContext = LocaleUtils.init(base);
        super.attachBaseContext(newContext);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        if (!(getApplication() instanceof VRBrowserApplication)) {
            recoverFromRestrictedBackupMode();
            return;
        }

        mFragmentController = FragmentController.createController(new FragmentControllerCallbacks(this, new Handler(Looper.getMainLooper()), 0));
        mFragmentController.attachHost(null);
        mFragmentController.dispatchActivityCreated();

        SettingsStore.getInstance(getBaseContext()).setPid(Process.myPid());
        ((VRBrowserApplication)getApplication()).onActivityCreate(this);

        if (!DeviceType.isHVRBuild() && SettingsStore.getInstance(getBaseContext()).isTelemetryEnabled()) {
            TelemetryService.setService(new OpenTelemetry(getApplication()));
        }

        if (DeviceType.isOculusBuild()) {
            workaroundGeckoSigAction();
        }
        mUiThread = Thread.currentThread();

        BitmapCache.getInstance(this).onCreate();

        WRuntime runtime = EngineProvider.INSTANCE.getOrCreateRuntime(this);
        runtime.appendAppNotesToCrashReport("Wolvic " + BuildConfig.VERSION_NAME + "-" + BuildConfig.VERSION_CODE + "-" + BuildConfig.FLAVOR + "-" + BuildConfig.BUILD_TYPE + " (" + BuildConfig.GIT_HASH + ")");

        mLastGesture = NoGesture;
        mWidgetUpdateListeners = new LinkedList<>();
        mPermissionListeners = new LinkedList<>();
        mFocusChangeListeners = new LinkedList<>();
        mWorldClickListeners = new LinkedList<>();
        mWebXRListeners = new LinkedList<>();
        mBackHandlers = new LinkedList<>();
        mBrightnessQueue = new LinkedList<>();
        mCompositionLayersPendingCallbacks = new LinkedList<>();
        mCurrentBrightness = Pair.create(null, 1.0f);
        mWidgets = new ConcurrentHashMap<>();

        mIsPresentingImmersive.observe(this, this::onPresentingImmersiveChange);

        super.onCreate(savedInstanceState);

        mWidgetContainer = new FrameLayout(this);
        runtime.setContainerView(mWidgetContainer);

        mPermissionDelegate = new PermissionDelegate(this, this);

        mAudioEngine = new AudioEngine(this,
                BuildConfig.USE_SOUNDPOOL
                        ? new AndroidMediaPlayerSoundPool(getBaseContext())
                        : new AndroidMediaPlayer(getBaseContext()));
        mAudioEngine.setEnabled(SettingsStore.getInstance(this).isAudioEnabled());
        mAudioEngine.preloadAsync(() -> {
            Log.i(LOGTAG, "AudioEngine sounds preloaded!");
            // mAudioEngine.playSound(AudioEngine.Sound.AMBIENT, true);
        });

        mSettings = SettingsStore.getInstance(this);
        mSettings.initModel(this);

        mPrefs = PreferenceManager.getDefaultSharedPreferences(this);
        mPrefs.registerOnSharedPreferenceChangeListener(this);

        queueRunnable(() -> {
            createOffscreenDisplay();
            createCaptureSurface();
        });
        final String tempPath = getCacheDir().getAbsolutePath();
        queueRunnable(() -> setTemporaryFilePath(tempPath));

        initializeWidgets();

        loadFromIntent(getIntent());

        // Setup the search engine
        mSearchEngineWrapper = SearchEngineWrapper.get(this);
        mSearchEngineWrapper.registerForUpdates();

        getServicesProvider().getConnectivityReceiver().addListener(mConnectivityDelegate);

        GeolocationWrapper.INSTANCE.update(this);

        initializeSpeechRecognizer();

        mPoorPerformanceAllowList = new HashSet<>();

        setLockMode(mSettings.isHeadLockEnabled() ? WidgetManagerDelegate.HEAD_LOCK : WidgetManagerDelegate.NO_LOCK);
        if (mSettings.getPointerMode() == WidgetManagerDelegate.TRACKED_EYE)
            checkEyeTrackingPermissions(aPermissionGranted -> setPointerMode(aPermissionGranted ? WidgetManagerDelegate.TRACKED_EYE : WidgetManagerDelegate.TRACKED_POINTER));
        else
            setPointerMode(mSettings.getPointerMode());

        // Show the launch dialogs, if needed.
        if (!showTermsServiceDialogIfNeeded()) {
            if (!showPrivacyDialogIfNeeded()) {
                showWhatsNewDialogIfNeeded();
            }
        }

        getLifecycleRegistry().setCurrentState(Lifecycle.State.CREATED);
    }

    // Called from onCreate when getApplication() is not a VRBrowserApplication. That happens when Android
    // runs us in Auto Backup restricted mode, where the base android.app.Application is bound to this
    // (reused) process instead of our subclass (see https://developer.android.com/identity/data/autobackup).
    // Our service locator is then unavailable and every cast in onCreate would crash, so we recover by
    // restarting into a fresh, normally-bound process. We loop-protect to avoid a restart storm if a backup
    // is still active (the new process could be restricted again, e.g. if the OS relaunches us to retry the
    // backup it considers interrupted). This method never returns: both branches terminate the process.
    private void recoverFromRestrictedBackupMode() {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(this);
        long now = SystemClock.elapsedRealtime();
        long last = prefs.getLong(KEY_RESTRICTED_MODE_RESTART, 0);
        Log.e(LOGTAG, "Application is " + getApplication().getClass().getName() + " (Auto Backup restricted mode); recovering");
        if (last == 0 || now < last || now - last > RESTRICTED_RESTART_WINDOW_MS) {
            // commit() (NOT apply()): SystemUtils.restart() calls Runtime.exit(0), which bypasses
            // QueuedWork.waitToFinish(); an async apply() could be lost -> lost timestamp -> restart storm.
            prefs.edit().putLong(KEY_RESTRICTED_MODE_RESTART, now).commit();
            SystemUtils.restart(getApplicationContext());
        } else {
            // backup still active: close cleanly instead of storming
            Runtime.getRuntime().exit(0);
        }
    }

    protected void initializeWidgets() {
        UISurfaceTextureRenderer.setRenderActive(true);

        // Empty widget just for handling focus on empty space
        mRootWidget = new RootWidget(this);
        mRootWidget.setClickCallback(() -> {
            for (WorldClickListener listener: mWorldClickListeners) {
                listener.onWorldClick();
            }
        });

        // Create Browser navigation widget
        mNavigationBar = new NavigationBarWidget(this);

        // Create keyboard widget
        mKeyboard = new KeyboardWidget(this);

        // Create the WebXR interstitial
        mWebXRInterstitial = new WebXRInterstitialWidget(this);

        // Windows
        mWindows = new Windows(this);
        mWindows.setDelegate(new Windows.Delegate() {
            @Override
            public void onFocusedWindowChanged(@NonNull WindowWidget aFocusedWindow, @Nullable WindowWidget aPrevFocusedWindow) {
                attachToWindow(aFocusedWindow, aPrevFocusedWindow);
                mTray.setAddWindowVisible(mWindows.canOpenNewWindow());
                mNavigationBar.hideAllNotifications();
            }
            @Override
            public void onWindowBorderChanged(@NonNull WindowWidget aChangeWindow) {
                mKeyboard.proxifyLayerIfNeeded(mWindows.getCurrentWindows());
            }

            @Override
            public void onWindowsMoved() {
                mNavigationBar.hideAllNotifications();
                updateWidget(mTray);
            }

            @Override
            public void onWindowClosed() {
                mTray.setAddWindowVisible(mWindows.canOpenNewWindow());
                mNavigationBar.hideAllNotifications();
                updateWidget(mTray);
            }

            @Override
            public void onWindowVideoAvailabilityChanged(@NonNull WindowWidget aWindow) {
                if (mPlatformPlugin != null) {
                    mPlatformPlugin.onVideoAvailabilityChange();
                }
            }

            @Override
            public void onIsWindowFullscreenChanged(boolean isFullscreen) {
                if (mPlatformPlugin != null) {
                    mPlatformPlugin.onIsFullscreenChange(isFullscreen);
                }
            }
        });

        // Create the tray
        mTray = new TrayWidget(this);
        mTray.addListeners(mWindows);
        mTray.setAddWindowVisible(mWindows.canOpenNewWindow());

        // Create Tabs bar widget
        if (mSettings.getTabsLocation() == SettingsStore.TABS_LOCATION_HORIZONTAL) {
            mTabsBar = new HorizontalTabsBar(this, mWindows);
        } else if (mSettings.getTabsLocation() == SettingsStore.TABS_LOCATION_VERTICAL) {
            mTabsBar = new VerticalTabsBar(this, mWindows);
        } else {
            mTabsBar = null;
        }

        attachToWindow(mWindows.getFocusedWindow(), null);

        addWidgets(Arrays.asList(mRootWidget, mNavigationBar, mKeyboard, mTray, mTabsBar, mWebXRInterstitial));

        // Create the platform plugin after widgets are created to be extra safe.
        mPlatformPlugin = createPlatformPlugin(this);
        if (mPlatformPlugin != null)
            mPlatformPlugin.registerListener(this);

        mWindows.restoreSessions();

        // Manga is a mode of the EXISTING browser, not a separate application.
        // The stock tray stays visible and becomes the manga page/reader control
        // bar; the manga panel is drawn slightly in front of the browser window
        // so the window (and therefore its attached tray) is never removed.
        mMangaUiMode = UI_LIBRARY;
        mMangaMode = true;
        mMangaLibrary = new MangaLibraryWidget(this);
        try {
            IntentFilter syncFilter = new IntentFilter("com.gzkj.mangahubvr.SYNC");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(mMangaSyncReceiver, syncFilter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(mMangaSyncReceiver, syncFilter);
            }
        } catch (Exception e) {
            Log.w("MangaMode", "sync receiver: " + e);
        }
        // The floating grab bar registers itself the first time it is attached.
        mMangaDragBar = new MangaLibraryWidget.MangaDragBarWidget(this);
        // show() performs the initial addWidget once the placement is visible.
        mMangaLibrary.show(UIWidget.REQUEST_FOCUS);
        applyUiMode();
        Log.i("MangaMode", "initializeWidgets uiMode=" + mMangaUiMode);
    }

    private void onPresentingImmersiveChange(boolean presenting) {
        if (mPlatformPlugin != null) {
            mPlatformPlugin.onIsPresentingImmersiveChange(presenting);
        }
    }

    private void attachToWindow(@NonNull WindowWidget aWindow, @Nullable WindowWidget aPrevWindow) {
        mPermissionDelegate.setParentWidgetHandle(aWindow.getHandle());
        mNavigationBar.attachToWindow(aWindow);
        mKeyboard.attachToWindow(aWindow);
        mTray.attachToWindow(aWindow);

        if (mTabsBar != null) {
            mTabsBar.attachToWindow(aWindow);
        }
        mWindows.adjustWindowOffsets();

        if (aPrevWindow != null) {
            updateWidget(mNavigationBar);
            updateWidget(mKeyboard);
            updateWidget(mTray);
            if (mTabsBar != null) {
                updateWidget(mTabsBar);
            }
        }
    }

    WRuntime.CrashReportIntent getCrashReportIntent() {
        return EngineProvider.INSTANCE.getOrCreateRuntime(this).getCrashReportIntent();
    }

    private void initializeSpeechRecognizer() {
        try {
            String speechService = SettingsStore.getInstance(this).getVoiceSearchService();
            SpeechRecognizer speechRecognizer = SpeechServices.getInstance(this, speechService);
            ((VRBrowserApplication) getApplication()).setSpeechRecognizer(speechRecognizer);
        } catch (Exception e) {
            Log.e(LOGTAG, "Exception creating the speech recognizer: " + e);
            ((VRBrowserApplication) getApplication()).setSpeechRecognizer(null);
        }
    }

    // Returns true if the dialog was shown, false otherwise.
    private boolean showTermsServiceDialogIfNeeded() {
        if (SettingsStore.getInstance(this).isTermsServiceAccepted()) {
            return false;
        }

        LegalDocumentDialogWidget termsServiceDialog =
                new LegalDocumentDialogWidget(this, LegalDocumentDialogWidget.LegalDocument.TERMS_OF_SERVICE);

        termsServiceDialog.setDelegate(response -> {
            if (response) {
                SettingsStore.getInstance(this).setTermsServiceAccepted(true);
                if (!showPrivacyDialogIfNeeded()) {
                    showWhatsNewDialogIfNeeded();
                }
            } else {
                // TODO ask for confirmation ("are you really sure that you want to close Wolvic?")
                Log.w(LOGTAG, "The user rejected the privacy policy, closing the app.");
                finish();
            }
        });
        termsServiceDialog.attachToWindow(mWindows.getFocusedWindow());
        termsServiceDialog.show(UIWidget.REQUEST_FOCUS);
        return true;
    }

    // Returns true if the dialog was shown, false otherwise.
    private boolean showPrivacyDialogIfNeeded() {
        if (SettingsStore.getInstance(this).isPrivacyPolicyAccepted()) {
            return false;
        }

        LegalDocumentDialogWidget privacyPolicyDialog
                = new LegalDocumentDialogWidget(this, LegalDocumentDialogWidget.LegalDocument.PRIVACY_POLICY);
        privacyPolicyDialog.setDelegate(response -> {
            if (response) {
                SettingsStore.getInstance(this).setPrivacyPolicyAccepted(true);
                showWhatsNewDialogIfNeeded();
            } else {
                // TODO ask for confirmation ("are you really sure that you want to close Wolvic?")
                Log.w(LOGTAG, "The user rejected the privacy policy, closing the app.");
                finish();
            }
        });
        privacyPolicyDialog.attachToWindow(mWindows.getFocusedWindow());
        privacyPolicyDialog.show(UIWidget.REQUEST_FOCUS);
        return true;
    }

    private void showWhatsNewDialogIfNeeded() {
        if (SettingsStore.getInstance(this).isWhatsNewDisplayed() || mWindows.getFocusedWindow().isKioskMode()
            || BuildConfig.FLAVOR_backend.equals("chromium")) {
            return;
        }

        mWhatsNewWidget = new WhatsNewWidget(this);
        mWhatsNewWidget.setLoginOrigin(Accounts.LoginOrigin.NONE);
        mWhatsNewWidget.getPlacement().parentHandle = mWindows.getFocusedWindow().getHandle();
        mWhatsNewWidget.show(UIWidget.REQUEST_FOCUS);
    }

    @Override
    protected void onStart() {
        SettingsStore.getInstance(getBaseContext()).setPid(Process.myPid());
        super.onStart();
        mFragmentController.dispatchStart();
        getLifecycleRegistry().setCurrentState(Lifecycle.State.STARTED);
        if (mTray == null) {
            Log.e(LOGTAG, "Failed to start Tray clock");
        } else {
            mTray.start(this);
        }
    }

    @Override
    protected void onStop() {
        SettingsStore.getInstance(getBaseContext()).setPid(0);
        super.onStop();
        mFragmentController.dispatchStop();
        TelemetryService.sessionStop();
        if (mTray != null) {
            mTray.stop(this);
        }
    }

    public void flushBackHandlers() {
        int backCount = mBackHandlers.size();
        while (backCount > 0) {
            mBackHandlers.getLast().run();
            int newBackCount = mBackHandlers.size();
            if (newBackCount == backCount) {
                Log.e(LOGTAG, "Back counter is not decreasing,");
                break;
            }
            backCount = newBackCount;
        }
    }

    @Override
    protected void onPause() {
        if (mIsPresentingImmersive.getValue()) {
            // This needs to be sync to ensure that WebVR is correctly paused.
            // Also prevents a deadlock in onDestroy when the BrowserWidget is released.
            exitImmersiveSync();
        }

        mAudioEngine.pauseEngine();
        mFragmentController.dispatchPause();

        mWindows.onPause();

        for (Widget widget: mWidgets.values()) {
            widget.onPause();
        }
        // Reset so the dialog will show again on resume.
        mConnectionAvailable = true;
        // Headset removed / app sent to the background while reading: no close
        // event follows, so flush the mark and sync it from here.
        if (mMangaUiMode == UI_READER && mMangaReader != null) {
            mMangaReader.persistState();
            if (mMangaLibrary != null) {
                mMangaLibrary.onReaderClosed(null);
            }
        }
        if (mOffscreenDisplay != null) {
            mOffscreenDisplay.onPause();
        }
        mWidgetContainer.getViewTreeObserver().removeOnGlobalFocusChangeListener(globalFocusListener);
        super.onPause();
        UISurfaceTextureRenderer.setRenderActive(false);
    }

    @Override
    protected void onResume() {
        UISurfaceTextureRenderer.setRenderActive(true);
        MotionEventGenerator.clearDevices();
        mWidgetContainer.getViewTreeObserver().addOnGlobalFocusChangeListener(globalFocusListener);
        if (mOffscreenDisplay != null) {
            mOffscreenDisplay.onResume();
        }

        mFragmentController.dispatchResume();
        mWindows.onResume();

        mAudioEngine.resumeEngine();
        for (Widget widget: mWidgets.values()) {
            widget.onResume();
        }

        // Visibility updates queued during onCreate can be applied before the
        // native VR layer is ready. Re-assert the unified manga/browser mode.
        applyUiMode();

        // If we're signed-in, poll for any new device events (e.g. received tabs) on activity resume.
        // There's no push support right now, so this helps with the perception of speedy tab delivery.
        ((VRBrowserApplication)getApplicationContext()).getAccounts().refreshDevicesAsync();
        ((VRBrowserApplication)getApplicationContext()).getAccounts().pollForEventsAsync();

        super.onResume();
        ((VRBrowserApplication)getApplication()).setCurrentActivity(this);
        getLifecycleRegistry().setCurrentState(Lifecycle.State.RESUMED);
    }

    @Override
    protected void onDestroy() {
        try {
            unregisterReceiver(mMangaSyncReceiver);
        } catch (Exception ignored) {
        }
        ((VRBrowserApplication)getApplication()).onActivityDestroy();
        SettingsStore.getInstance(getBaseContext()).setPid(0);
        mSearchEngineWrapper.unregisterForUpdates();
        if (mPlatformPlugin != null)
            mPlatformPlugin.unregisterListener(this);

        mFragmentController.dispatchDestroy();

        for (Widget widget: mWidgets.values()) {
            widget.releaseWidget();
        }

        if (mOffscreenDisplay != null) {
            mOffscreenDisplay.release();
        }
        if (mAudioEngine != null) {
            mAudioEngine.release();
        }
        if (mPermissionDelegate != null) {
            mPermissionDelegate.release();
        }

        mTray.removeListeners(mWindows);

        // Remove all widget listeners
        mWindows.onDestroy();

        BitmapCache.getInstance(this).onDestroy();

        SessionStore.get().onDestroy();

        getServicesProvider().getConnectivityReceiver().removeListener(mConnectivityDelegate);

        mPrefs.unregisterOnSharedPreferenceChangeListener(this);

        super.onDestroy();
        getLifecycleRegistry().setCurrentState(Lifecycle.State.DESTROYED);
        mViewModelStore.clear();
        // Always exit to work around https://github.com/MozillaReality/FirefoxReality/issues/3363
        finish();
        killAuxiliaryProcesses();
        System.exit(0);
    }

    // Gecko's crash helper process outlives the main process after System.exit() until the OS reaps
    // it, which makes the package look alive.
    private void killAuxiliaryProcesses() {
        ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null || am.getRunningAppProcesses() == null) {
            return;
        }
        int myPid = Process.myPid();
        for (ActivityManager.RunningAppProcessInfo info : am.getRunningAppProcesses()) {
            if (info.pid != myPid) {
                Process.killProcess(info.pid);
            }
        }
    }

    @Override
    protected void onNewIntent(final Intent intent) {
        Log.d(LOGTAG,"VRBrowserActivity onNewIntent");
        super.onNewIntent(intent);
        setIntent(intent);

        if (getCrashReportIntent().action_crashed.equals(intent.getAction())) {
            Log.e(LOGTAG, "Restarted after a crash");
        } else if (isLaunchImmersive()) {
            // We need to restart the Activity to ensure that the engine settings are initialized.
            finish();
            startActivity(intent);
        } else {
            loadFromIntent(intent);
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        Language language = LocaleUtils.getDisplayLanguage(this);
        newConfig.setLocale(language.getLocale());
        // TODO: Deprecated updateConfiguration(Configuration,DisplayMetrics),
        //  see https://github.com/Igalia/wolvic/issues/797
        getBaseContext().getResources().updateConfiguration(newConfig, getBaseContext().getResources().getDisplayMetrics());

        LocaleUtils.update(this, language);

        SessionStore.get().onConfigurationChanged(newConfig);
        mWidgets.forEach((i, widget) -> widget.onConfigurationChanged(newConfig));
        SendTabDialogWidget.getInstance(this).onConfigurationChanged(newConfig);

        SearchEngineWrapper s = SearchEngineWrapper.get(this);
        s.setupPreferredSearchEngine();
        s.setCurrentSearchEngine(null);

        super.onConfigurationChanged(newConfig);
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String key) {
        if (Objects.equals(key, getString(R.string.settings_key_voice_search_service))) {
            initializeSpeechRecognizer();
        } else if (Objects.equals(key, getString(R.string.settings_key_head_lock))) {
            boolean isHeadLockEnabled = mSettings.isHeadLockEnabled();
            setLockMode(isHeadLockEnabled ? WidgetManagerDelegate.HEAD_LOCK : WidgetManagerDelegate.NO_LOCK);
            if (!isHeadLockEnabled)
                recenterUIYaw(WidgetManagerDelegate.YAW_TARGET_ALL);
        } else if (Objects.equals(key, getString(R.string.settings_key_tabs_location))) {
            // remove the previous widget
            if (mTabsBar != null) {
                removeWidget(mTabsBar);
                mTabsBar.releaseWidget();
            }

            switch (mSettings.getTabsLocation()) {
                case SettingsStore.TABS_LOCATION_HORIZONTAL:
                    mTabsBar = new HorizontalTabsBar(this, mWindows);
                    break;
                case SettingsStore.TABS_LOCATION_VERTICAL:
                    mTabsBar = new VerticalTabsBar(this, mWindows);
                    break;
                case SettingsStore.TABS_LOCATION_TRAY:
                default:
                    mTabsBar = null;
                    mWindows.adjustWindowOffsets();
                    return;
            }
            addWidget(mTabsBar);
            mTabsBar.attachToWindow(mWindows.getFocusedWindow());
            updateWidget(mTabsBar);
            mWindows.adjustWindowOffsets();
        }
    }

    void loadFromIntent(final Intent intent) {
        if (getCrashReportIntent().action_crashed.equals(intent.getAction())) {
            Log.e(LOGTAG,"Loading from crash Intent");
        }

        // FIXME https://github.com/MozillaReality/FirefoxReality/issues/3066
        if (DeviceType.isOculusBuild()) {
            Bundle bundle = intent.getExtras();
            if (bundle != null) {
                String cmd = bundle.getString(EXTRA_INTENT_CMD);
                if ((cmd != null) && (cmd.length() > 0)) {
                    try {
                        JSONObject object = new JSONObject(cmd);
                        JSONObject launch = object.getJSONObject(JSON_OVR_SOCIAL_LAUNCH);
                        String msg = launch.getString(JSON_DEEPLINK_MESSAGE);
                        Log.d(LOGTAG, "deeplink message: " + msg);
                        onAppLink(msg);
                        return;
                    } catch (Exception ex) {
                        Log.e(LOGTAG, "Error parsing deeplink JSON: " + ex.toString());
                    }
                }
            }
        }

        // Diagnostic / convenience hook: open a local manga folder directly.
        // Usage: am start -n <pkg>/.VRBrowserActivity --es manga_open_folder <path>
        String mangaFolder = intent.getStringExtra("manga_open_folder");
        if (mangaFolder != null && !mangaFolder.isEmpty()) {
            File folder = new File(mangaFolder);
            if (folder.isDirectory()) {
                openMangaReader(folder);
                Log.i("MangaMode", "intent open folder=" + mangaFolder);
            } else {
                Log.e("MangaMode", "intent folder missing=" + mangaFolder);
            }
        }

        // Diagnostic: fetch popular page 1 for matching extensions without
        // needing VR clicks. Usage: --es manga_test_source <pkg substring|all>
        String mangaTestSource = intent.getStringExtra("manga_test_source");
        if (mangaTestSource != null && !mangaTestSource.isEmpty()) {
            for (MangaSourceManager.LoadedSource entry : MangaSourceManager.INSTANCE.init(this)) {
                if ("all".equalsIgnoreCase(mangaTestSource)
                        || entry.getPkgName().contains(mangaTestSource)
                        || entry.getSource().getName().contains(mangaTestSource)) {
                    MangaSourceManager.INSTANCE.testFetch(entry);
                }
            }
        }

        boolean openInWindow = false;
        boolean openInBackground = false;
        boolean openInKioskMode = false;

        Uri dataUri = intent.getData();
        Uri targetUri = null;
        Bundle extras;

        if (dataUri != null && dataUri.getScheme().equals(CUSTOM_URI_SCHEME) && dataUri.getHost().equals(CUSTOM_URI_HOST)) {
            Log.d(LOGTAG, "Parsing custom URI from intent: " + dataUri);

            extras = new Bundle();
            Set<String> keys = dataUri.getQueryParameterNames();
            for (String key : keys) {
                String queryParameter = dataUri.getQueryParameter(key);
                if (queryParameter == null)
                    continue;

                // all supported parameters are booleans, except "url"
                String lowerCaseKey = key.toLowerCase();
                if (lowerCaseKey.equals(EXTRA_URL))
                    extras.putString(lowerCaseKey, queryParameter);
                else
                    extras.putBoolean(lowerCaseKey, Boolean.parseBoolean(queryParameter));
            }
        } else {
            targetUri = intent.getData();
            extras = intent.getExtras();
        }

        if (extras != null) {
            // targetUri will be null here if the data URI is empty or contains a custom URI;
            // in that case, we will use the "url" parameter if it exists
            if (targetUri == null && extras.containsKey(EXTRA_URL)) {
                targetUri = Uri.parse(extras.getString(EXTRA_URL));
            }
            // SEND Actions received WebBrowser share dialogs
            if (targetUri == null && extras.containsKey(Intent.EXTRA_TEXT)) {
                String text = extras.getString(Intent.EXTRA_TEXT, "");
                int i = text.indexOf("https://");
                if (i < 0) {
                    i = text.indexOf("http://");
                }
                if (i >= 0) {
                    targetUri = Uri.parse(text.substring(i));
                }
            }

            // Open the tab in background/foreground, if there is no URL provided we just open the homepage
            if (extras.containsKey(EXTRA_OPEN_IN_BACKGROUND)) {
                openInBackground = extras.getBoolean(EXTRA_OPEN_IN_BACKGROUND, false);
                if (targetUri == null) {
                    targetUri = Uri.parse(SettingsStore.getInstance(this).getHomepage());
                }
            }

            // Open the provided URL in a new window, if there is no URL provided we just open the homepage
            if (extras.containsKey(EXTRA_CREATE_NEW_WINDOW)) {
                openInWindow = extras.getBoolean(EXTRA_CREATE_NEW_WINDOW, false);
                if (targetUri == null) {
                    targetUri = Uri.parse(SettingsStore.getInstance(this).getHomepage());
                }
            }

            if (extras.containsKey(EXTRA_HIDE_WEBXR_INTERSTITIAL)) {
                mHideWebXRIntersitial = extras.getBoolean(EXTRA_HIDE_WEBXR_INTERSTITIAL, false);
                if (mHideWebXRIntersitial) {
                    setWebXRIntersitialState(WEBXR_INTERSTITIAL_HIDDEN);
                }
            }

            if (extras.containsKey(EXTRA_HIDE_WHATS_NEW)) {
                boolean hideWhatsNew = extras.getBoolean(EXTRA_HIDE_WHATS_NEW, false);
                if (hideWhatsNew && mWhatsNewWidget != null) {
                    mWhatsNewWidget.hide(REMOVE_WIDGET);
                }
            }

            openInKioskMode = extras.getBoolean(EXTRA_KIOSK, false);

            if (extras.getBoolean(EXTRA_LAUNCH_IMMERSIVE)) {
                mImmersiveParentElementXPath = extras.getString(EXTRA_LAUNCH_IMMERSIVE_PARENT_XPATH);
                mImmersiveTargetElementXPath = extras.getString(EXTRA_LAUNCH_IMMERSIVE_ELEMENT_XPATH);

                // Open in immersive requires specific information to be present
                mLaunchImmersive = targetUri != null && mImmersiveTargetElementXPath != null;
            }
        }

        // If there is a target URI we open it
        if (targetUri != null && !targetUri.toString().isEmpty()) {
            Log.d(LOGTAG, "Loading URI from intent: " + targetUri);

            int location = Windows.OPEN_IN_FOREGROUND;

            if (openInKioskMode) {
                // FIXME this might not work as expected if the app was already running
                mWindows.openInKioskMode(targetUri.toString());
            } if (mLaunchImmersive) {
                mWindows.openInImmersiveMode(targetUri, mImmersiveParentElementXPath, mImmersiveTargetElementXPath);
            } else {
                if (openInWindow) {
                    location = Windows.OPEN_IN_NEW_WINDOW;
                } else if (openInBackground) {
                    location = Windows.OPEN_IN_BACKGROUND;
                }
                if (location == Windows.OPEN_IN_FOREGROUND) {
                    mWindows.findTabAndSelect(targetUri.toString());
                } else {
                    mWindows.openNewTabAfterRestore(targetUri.toString(), location);
                }
            }
        } else if (mWindows.getFocusedWindow().isCurrentUriBlank()) {
            mWindows.getFocusedWindow().loadHome();
        }
    }

    private ConnectivityReceiver.Delegate mConnectivityDelegate = connected -> {
        mConnectionAvailable = connected;
    };

    FrameLayout getWidgetContainer() {
        return mWidgetContainer;
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);

        SessionStore.get().onTrimMemory(level);
    }

    private void showAppExitDialog() {
        mWindows.getFocusedWindow().showConfirmPrompt(
            getString(R.string.app_name),
            getString(R.string.exit_confirm_dialog_body, getString(R.string.app_name)),
                new String[]{
                        getString(R.string.exit_confirm_dialog_button_cancel),
                        getString(R.string.exit_confirm_dialog_button_quit),
                }, (index, isChecked) -> {
                    if (index == PromptDialogWidget.POSITIVE) {
                        VRBrowserActivity.super.onBackPressed();
                        finishAndRemoveTask();
                    }
                });
    }

    @Override
    @Deprecated
    public void onBackPressed() {
        if (mPlatformPlugin != null && mPlatformPlugin.onBackPressed()) {
            return;
        }
        if (mIsPresentingImmersive.getValue()) {
            queueRunnable(this::exitImmersiveNative);
            return;
        }
        if (mBackHandlers.size() > 0) {
            mBackHandlers.getLast().run();
            return;
        }
        if (!mWindows.handleBack()) {
            showAppExitDialog();
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        // Keep the held-key set in sync even when the virtual keyboard eats the
        // event, otherwise a chord can stay "complete" after a key was released.
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            mPressedMangaKeys.add(event.getKeyCode());
        } else {
            mPressedMangaKeys.remove(event.getKeyCode());
        }
        // Capture must win over the virtual keyboard and over focus-based
        // handling, otherwise controller/system keys get swallowed before the
        // keybinding editor ever sees them.
        if (MangaKeyCapture.active && dispatchMangaKey(event)) {
            return true;
        }
        if (mKeyboard.dispatchKeyEvent(event)) {
            return true;
        }
        if (dispatchMangaKey(event)) {
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    /** Keys currently held down, used to resolve chords (multi-key bindings). */
    private final Set<Integer> mPressedMangaKeys = new HashSet<>();
    /** Binding indices that already fired for the current press. */
    private final Set<Integer> mFiredBindings = new HashSet<>();

    /** Routes key events to custom manga bindings (set in the manga settings).
     *  Works regardless of which widget currently holds focus, because this is
     *  the top-level key dispatch. Returns true when the event was consumed. */
    private boolean dispatchMangaKey(KeyEvent event) {
        final int code = event.getKeyCode();
        // The controller's back button must always reach onBackPressed() so the
        // manga back handlers can navigate. Never let a custom page-turn binding
        // swallow KEYCODE_BACK (it is bindable in the settings UI).
        if (code == KeyEvent.KEYCODE_BACK) {
            return false;
        }
        if (MangaKeyCapture.active) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                MangaKeyCapture.feed(code);
            }
            return true;
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            mPressedMangaKeys.add(code);
        } else {
            mPressedMangaKeys.remove(code);
        }

        MangaReaderWidget reader = mMangaReader;
        MangaLibraryWidget library = mMangaLibrary;
        boolean readerVisible = reader != null && reader.isVisible();
        boolean libraryVisible = library != null && library.isVisible();
        if (!readerVisible && !libraryVisible) {
            return false;
        }
        List<MangaSettings.KeyBinding> bindings = MangaSettings.get(this).getBindings();
        boolean consumed = false;
        for (int i = 0; i < bindings.size(); i++) {
            MangaSettings.KeyBinding b = bindings.get(i);
            boolean containsCode = false;
            for (int k : b.keys) {
                if (k == code) {
                    containsCode = true;
                    break;
                }
            }
            if (containsCode) {
                consumed = true;
            }
            if (b.scope == MangaSettings.SCOPE_READER && !readerVisible) {
                continue;
            }
            boolean complete = true;
            for (int k : b.keys) {
                if (!mPressedMangaKeys.contains(k)) {
                    complete = false;
                    break;
                }
            }
            if (!complete) {
                if (mFiredBindings.remove(i)
                        && MangaSettings.ACTION_RESIZE_MOD.equals(b.action)
                        && reader != null) {
                    reader.setResizeModifier(false);
                }
                continue;
            }
            // Fire once per press, when the last key of the chord goes down.
            if (mFiredBindings.contains(i)) {
                continue;
            }
            mFiredBindings.add(i);
            if (MangaSettings.ACTION_RESIZE_MOD.equals(b.action)) {
                if (reader != null) {
                    reader.setResizeModifier(true);
                }
            } else if (reader != null) {
                reader.dispatchMangaAction(b.action);
            }
        }
        return consumed;
    }

    final Object mWaitLock = new Object();

    final Runnable mExitImmersive = new Runnable() {
        @Override
        public void run() {
            exitImmersiveNative();
            synchronized(mWaitLock) {
                mWaitLock.notifyAll();
            }
        }
    };

    private void exitImmersiveSync() {
        synchronized (mWaitLock) {
            queueRunnable(mExitImmersive);
            try {
                mWaitLock.wait();
            } catch (InterruptedException e) {
                Log.e(LOGTAG, "Waiting for exit immersive onPause interrupted");
            }
        }
    }

    @Keep
    @SuppressWarnings("unused")
    void dispatchCreateWidget(final int aHandle, final SurfaceTexture aTexture, final int aWidth, final int aHeight) {
        runOnUiThread(() -> {
            final Widget widget = mWidgets.get(aHandle);
            if (widget == null) {
                Log.e(LOGTAG, "Widget " + aHandle + " not found");
                return;
            }
            if (aTexture == null) {
                Log.d(LOGTAG, "Widget: " + aHandle + " (" + aWidth + "x" + aHeight + ") received a null surface texture.");
            } else {
                Runnable aFirstDrawCallback = () -> {
                    if (!widget.isFirstPaintReady()) {
                        widget.setFirstPaintReady(true);
                        updateWidget(widget);
                    }
                };
                widget.setSurfaceTexture(aTexture, aWidth, aHeight, aFirstDrawCallback);
            }
            // Add widget to a virtual display for invalidation
            View view = (View) widget;
            if (view.getParent() == null) {
                mWidgetContainer.addView(view, new FrameLayout.LayoutParams(widget.getPlacement().viewWidth(), widget.getPlacement().viewHeight()));
            }
        });
    }

    @Keep
    @SuppressWarnings("unused")
    void dispatchCreateWidgetLayer(final int aHandle, final Surface aSurface, final int aWidth, final int aHeight, final long aNativeCallback) {
        runOnUiThread(() -> {
            final Widget widget = mWidgets.get(aHandle);
            if (widget == null) {
                Log.e(LOGTAG, "Widget " + aHandle + " not found");
                return;
            }

            FinalizerRunnable firstDrawCallback = new FinalizerRunnable(() -> {
                if (aNativeCallback != 0) {
                    queueRunnable(() -> runCallbackNative(aNativeCallback));
                }
                if (aSurface != null && !widget.isFirstPaintReady()) {
                    widget.setFirstPaintReady(true);
                    updateWidget(widget);
                }
            },
            () -> {
                if (aNativeCallback != 0) {
                    queueRunnable(() -> deleteCallbackNative(aNativeCallback));
                }
            });

            widget.setSurface(aSurface, aWidth, aHeight, firstDrawCallback);

            UIWidget view = (UIWidget) widget;
            // Add widget to a virtual display for invalidation
            if (aSurface != null && view.getParent() == null) {
                mWidgetContainer.addView(view, new FrameLayout.LayoutParams(widget.getPlacement().viewWidth(), widget.getPlacement().viewHeight()));
            }  else if (aSurface == null && view.getParent() != null) {
                mWidgetContainer.removeView(view);
            }
            view.setResizing(false);
            view.postInvalidate();
        });
    }

    @Keep
    @SuppressWarnings("unused")
    void handleMotionEvent(final int aHandle, final int aDevice, final boolean aFocused, final boolean aPressed, final float aX, final float aY) {
        runOnUiThread(() -> {
            Widget widget = mWidgets.get(aHandle);
            // While capturing a shortcut, a stray trigger press in empty space
            // would be treated as a world click and dismiss the settings dialog,
            // silently ending the capture. Clicks on real widgets still work so
            // the "stop capture" button remains reachable.
            if (MangaKeyCapture.active && widget == null) {
                return;
            }

            if (!isWidgetInputEnabled(widget)) {
                widget = null; // Fallback to mRootWidget in order to allow world clicks to dismiss UI.
            }
            mLastMotionEventWidgetHandle = widget != null ? widget.getHandle() : 0;

            float scale = widget != null ? widget.getPlacement().textureScale : SettingsStore.getInstance(this).getDisplayDpi() / 100.0f;
            // We shouldn't divide the scale factor when we pass the motion event to the web engine
            if (widget instanceof WindowWidget) {
                WindowWidget windowWidget = (WindowWidget) widget;
                if (!windowWidget.isNativeContentVisible()) {
                    scale = 1.0f;
                }
            } else if (widget instanceof OverlayContentWidget) {
                scale = 1.0f;
            }
            final float x = aX / scale;
            final float y = aY / scale;

            // Feed the VR pointer position to the manga reader no matter which
            // child view received the event. Without this the reader's anchor
            // zoom never knew where the pointer was (its own mStage onDown is
            // not reliably called for controller-generated MotionEvents).
            MangaReaderWidget mangaReader = mMangaReader;
            if (mangaReader != null && mangaReader.isVisible()) {
                mangaReader.onPointerPosition(x, y);
            }

            if (widget == null) {
                MotionEventGenerator.dispatch(this, mRootWidget, aDevice, aFocused, aPressed, x, y);

            } else if (widget.getBorderWidth() > 0) {
                final int border = widget.getBorderWidth();
                MotionEventGenerator.dispatch(this, widget, aDevice, aFocused, aPressed, x - border, y - border);

            } else {
                MotionEventGenerator.dispatch(this, widget, aDevice, aFocused, aPressed, x, y);
            }
        });
    }

    @Keep
    @SuppressWarnings("unused")
    void handleScrollEvent(final int aHandle, final int aDevice, final float aX, final float aY) {
        runOnUiThread(() -> {
            // Stick directions are not Android KeyEvents: they arrive here as
            // scroll deltas. While capturing, map them to the virtual stick
            // keys so all four directions can be captured / bound.
            if (MangaKeyCapture.active) {
                MangaKeyCapture.feedStick(aX, aY);
                return;
            }
            // A user-defined stick-direction binding takes precedence over the
            // built-in paging / scrolling, but only when it actually exists -
            // the stock controls stay untouched otherwise.
            final int stick = dominantStickKey(aX, aY);
            MangaReaderWidget reader = mMangaReader;
            if (stick != 0 && reader != null && reader.isVisible()
                    && hasStickBindingCached(stick)) {
                long now = System.currentTimeMillis();
                if (stick != mLastStickKey || now - mLastStickTime > 320L) {
                    mLastStickKey = stick;
                    mLastStickTime = now;
                    dispatchMangaKey(new KeyEvent(KeyEvent.ACTION_DOWN, stick));
                    dispatchMangaKey(new KeyEvent(KeyEvent.ACTION_UP, stick));
                }
                return;
            }
            // Thumbstick axes arrive here as native scroll deltas (the reader
            // widget rarely has focus in VR, so its OnGenericMotionListener
            // never sees them). Route them from this top-level entry point.
            if (reader != null && reader.isVisible()) {
                reader.onControllerScroll(aX, aY);
                return;
            }
            Widget widget = mWidgets.get(aHandle);
            if (!isWidgetInputEnabled(widget)) {
                return;
            }
            if (widget == null) {
                if (getNavigationBar().isInVRVideo()) {
                    widget = getNavigationBar().getMediaControlsWidget();
                } else {
                    Log.e(LOGTAG, "Failed to find widget for scroll event: " + aHandle);
                    return;
                }
            }
            float scrollDirection = mSettings.getScrollDirection() == SettingsStore.SCROLL_DIRECTION_NATURAL ? 1.0f : -1.0f;
            MotionEventGenerator.dispatchScroll(widget, aDevice, true,aX * scrollDirection, aY * scrollDirection);
        });
    }

    private int mLastStickKey = 0;
    private long mLastStickTime = 0L;
    private long mStickCacheTime = 0L;
    private final Set<Integer> mStickBindings = new HashSet<>();

    /** Parsing the JSON binding list on every thumbstick frame would be
     *  wasteful; bindings only change from the settings UI, so a short TTL is
     *  plenty and keeps the reader's scroll path cheap. */
    private boolean hasStickBindingCached(int key) {
        long now = System.currentTimeMillis();
        if (now - mStickCacheTime > 1500L) {
            mStickCacheTime = now;
            mStickBindings.clear();
            for (MangaSettings.KeyBinding b : MangaSettings.get(this).getBindings()) {
                for (int k : b.keys) {
                    if (MangaSettings.isStickKey(k)) {
                        mStickBindings.add(k);
                    }
                }
            }
        }
        return mStickBindings.contains(key);
    }

    /** Dominant axis of a thumbstick sample, as one of the virtual stick keys. */
    private static int dominantStickKey(float dx, float dy) {
        float ax = Math.abs(dx);
        float ay = Math.abs(dy);
        if (Math.max(ax, ay) < 0.35f) {
            return 0;
        }
        return ax >= ay
                ? (dx > 0 ? MangaSettings.KEY_STICK_RIGHT : MangaSettings.KEY_STICK_LEFT)
                : (dy > 0 ? MangaSettings.KEY_STICK_DOWN : MangaSettings.KEY_STICK_UP);
    }

    /** Raw OpenXR controller button transitions. Wolvic normally consumes these
     *  entirely in native code (only Android BACK/B reaches Java), which is why
     *  the keybinding editor could previously capture just one key. Mapping each
     *  button bit to a stable Android keycode makes every controller key
     *  capturable and bindable. */
    @Keep
    @SuppressWarnings("unused")
    void handleControllerButton(final int aController, final int aButton, final boolean aPressed) {
        final int keyCode = controllerButtonToKeyCode(aButton);
        if (keyCode == KeyEvent.KEYCODE_UNKNOWN) {
            return;
        }
        runOnUiThread(() -> {
            Log.d(LOGTAG, "controllerButton=" + aButton + " key=" + keyCode
                    + " pressed=" + aPressed + " capturing=" + MangaKeyCapture.active);
            long now = System.currentTimeMillis();
            if (aPressed && keyCode == mLastNativeKey && now - mLastNativeKeyTime < 120) {
                return;
            }
            mLastNativeKey = keyCode;
            mLastNativeKeyTime = now;
            // dispatchMangaKey handles both capture mode and normal bindings.
            dispatchMangaKey(new KeyEvent(
                    aPressed ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP, keyCode));
        });
    }

    /** Values must match ControllerDelegate.h BUTTON_* bit flags. */
    private static int controllerButtonToKeyCode(int button) {
        switch (button) {
            case 1 << 0: return KeyEvent.KEYCODE_BUTTON_R2;      // trigger
            case 1 << 1: return KeyEvent.KEYCODE_BUTTON_R1;      // grip / squeeze
            case 1 << 2: return KeyEvent.KEYCODE_BUTTON_THUMBL;  // touchpad / stick click
            case 1 << 3: return KeyEvent.KEYCODE_BUTTON_MODE;    // menu / app
            case 1 << 4: return KeyEvent.KEYCODE_BUTTON_A;
            case 1 << 5: return KeyEvent.KEYCODE_BUTTON_B;
            case 1 << 6: return KeyEvent.KEYCODE_BUTTON_X;
            case 1 << 7: return KeyEvent.KEYCODE_BUTTON_Y;
            case 1 << 8: return KeyEvent.KEYCODE_BUTTON_1;
            default: return KeyEvent.KEYCODE_UNKNOWN;
        }
    }

    @Keep
    @SuppressWarnings("unused")
    void handleGesture(final int aType) {
        runOnUiThread(() -> {
            boolean consumed = false;
            if ((aType == GestureSwipeLeft) && (mLastGesture == GestureSwipeLeft)) {
                Log.d(LOGTAG, "Go back!");
                SessionStore.get().getActiveSession().goBack();

                consumed = true;
            } else if ((aType == GestureSwipeRight) && (mLastGesture == GestureSwipeRight)) {
                Log.d(LOGTAG, "Go forward!");
                SessionStore.get().getActiveSession().goForward();
                consumed = true;
            }
            if (mLastRunnable != null) {
                mLastRunnable.mCanceled = true;
                mLastRunnable = null;
            }
            if (consumed) {
                mLastGesture = NoGesture;

            } else {
                mLastGesture = aType;
                mLastRunnable = new SwipeRunnable();
                mHandler.postDelayed(mLastRunnable, SwipeDelay);
            }
        });
    }

    @SuppressWarnings({"UnusedDeclaration"})
    @Keep
    void handleBack() {
        runOnUiThread(() -> {
            dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK));
            dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK));
        });
    }

    @SuppressWarnings({"UnusedDeclaration"})
    @Keep
    void handleAppExit() {
        runOnUiThread(() -> {
            showAppExitDialog();
        });
    }

    @Keep
    @SuppressWarnings("unused")
    void handleResize(final int aHandle, final float aWorldWidth, final float aWorldHeight) {
        runOnUiThread(() -> mWindows.getFocusedWindow().handleResizeEvent(aWorldWidth, aWorldHeight));
    }

    @Keep
    @SuppressWarnings("unused")
    void handleMoveEnd(final int aHandle, final float aDeltaX, final float aDeltaY, final float aDeltaZ, final float aRotation) {
        runOnUiThread(() -> {
            Widget widget = mWidgets.get(aHandle);
            if (widget != null) {
                widget.handleMoveEvent(aDeltaX, aDeltaY, aDeltaZ, aRotation);
            }
        });
    }

    @Keep
    @SuppressWarnings("unused")
    void registerExternalContext(long aContext) {
        EngineProvider.INSTANCE.getOrCreateRuntime(this).setExternalVRContext(aContext);
    }

    final Object mCompositorLock = new Object();

    class PauseCompositorRunnable implements Runnable {
        public boolean done;
        @Override
        public void run() {
            synchronized (mCompositorLock) {
                Log.d(LOGTAG, "About to pause Compositor");
                mWindows.pauseCompositor();
                Log.d(LOGTAG, "Compositor Paused");
                done = true;
                mCompositorLock.notify();
            }
        }
    }

    @Keep
    @SuppressWarnings("unused")
    void onEnterWebXR() {
        if (Thread.currentThread() == mUiThread) {
            return;
        }
        mIsPresentingImmersive.postValue(true);
        runOnUiThread(() -> {
            mWindows.enterImmersiveMode();
            for (WebXRListener listener: mWebXRListeners) {
                listener.onEnterWebXR();
            }
        });
        mImmersiveStartMs = SystemClock.elapsedRealtime();

        PauseCompositorRunnable runnable = new PauseCompositorRunnable();

        synchronized (mCompositorLock) {
            runOnUiThread(runnable);
            while (!runnable.done) {
                try {
                    mCompositorLock.wait();
                } catch (InterruptedException e) {
                    Log.e(LOGTAG, "Waiting for compositor pause interrupted");
                }
            }
        }
    }

    @Keep
    @SuppressWarnings("unused")
    void onExitWebXR(long aCallback) {
        if (Thread.currentThread() == mUiThread) {
            return;
        }
        mIsPresentingImmersive.postValue(false);
        if (mImmersiveStartMs > 0) {
            TelemetryService.immersiveTime(SystemClock.elapsedRealtime() - mImmersiveStartMs);
            mImmersiveStartMs = 0;
        }

        if (mLaunchImmersive) {
            Log.d(LOGTAG, "Launched in immersive mode: exiting WebXR will finish the app");
            finish();
        }

        runOnUiThread(() -> {
            mWindows.exitImmersiveMode();
            for (WebXRListener listener: mWebXRListeners) {
                listener.onExitWebXR();
            }
        });

        // Show the window in front of you when you exit immersive mode.
        recenterUIYaw(WidgetManagerDelegate.YAW_TARGET_ALL);

        Handler handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(() -> {
            if (!mWindows.isPaused()) {
                Log.d(LOGTAG, "Compositor resume begin");
                mWindows.resumeCompositor();
                if (aCallback != 0) {
                    queueRunnable(() -> runCallbackNative(aCallback));
                }
                Log.d(LOGTAG, "Compositor resume end");
            }
        }, 20);
    }
    @Keep
    @SuppressWarnings("unused")
    void onDismissWebXRInterstitial() {
        runOnUiThread(() -> {
            for (WebXRListener listener: mWebXRListeners) {
                listener.onDismissWebXRInterstitial();
            }
        });
    }

    @Keep
    @SuppressWarnings("unused")
    void onWebXRRenderStateChange(boolean aRendering) {
        runOnUiThread(() -> {
            for (WebXRListener listener: mWebXRListeners) {
                listener.onWebXRRenderStateChange(aRendering);
            }
        });
    }

    @Keep
    @SuppressWarnings("unused")
    void renderPointerLayer(final Surface aSurface, int color, final long aNativeCallback) {
        runOnUiThread(() -> {
            try {
                Canvas canvas = aSurface.lockHardwareCanvas();
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);
                Paint paint = new Paint();
                paint.setAntiAlias(true);
                paint.setDither(true);
                paint.setColor(color);
                paint.setStyle(Paint.Style.FILL);
                final float x = canvas.getWidth() * 0.5f;
                final float y = canvas.getHeight() * 0.5f;
                final float radius = canvas.getWidth() * 0.4f;
                canvas.drawCircle(x, y, radius, paint);
                paint.setColor(Color.BLACK);
                paint.setStrokeWidth(4);
                paint.setStyle(Paint.Style.STROKE);
                canvas.drawCircle(x, y, radius, paint);
                aSurface.unlockCanvasAndPost(canvas);
            }
            catch (Exception ex) {
                ex.printStackTrace();
            }
            if (aNativeCallback != 0) {
                queueRunnable(() -> runCallbackNative(aNativeCallback));
            }
        });
    }

    @Keep
    @SuppressWarnings("unused")
    String getStorageAbsolutePath() {
        final File path = getExternalFilesDir(null);
        if (path == null) {
            return "";
        }
        return path.getAbsolutePath();
    }

    @Keep
    @SuppressWarnings("unused")
    public boolean isOverrideEnvPathEnabled() {
        return SettingsStore.getInstance(this).isEnvironmentOverrideEnabled();
    }

    @Keep
    @SuppressWarnings("unused")
    public void checkTogglePassthrough() {
        if (mSettings.isStartWithPassthroughEnabled() && !mIsPassthroughEnabled) {
            runOnUiThread(this::togglePassthrough);
        }
    }

    @Keep
    @SuppressWarnings("unused")
    public void resetWindowsPosition() {
        // Reset the position of the windows when we are not in headlock.
        if (mSettings.isHeadLockEnabled())
            return;
        runOnUiThread(() -> mWindows.resetWindowsPosition());
    }

    @Keep
    @SuppressWarnings("unused")
    public String getActiveEnvironment() {
        return getServicesProvider().getEnvironmentsManager().getOrDownloadEnvironment();
    }

    @Keep
    @SuppressWarnings("unused")
    public int getPointerColor() {
        return SettingsStore.getInstance(this).getPointerColor();
    }

    private void setUseHardwareAcceleration() {
        UISurfaceTextureRenderer.setUseHardwareAcceleration(SettingsStore.getInstance(getBaseContext()).isUIHardwareAccelerationEnabled());
    }

    @Keep
    @SuppressWarnings("unused")
    private void setDeviceType(int aType) {
        DeviceType.setType(aType);
        setUseHardwareAcceleration();
    }

    @Keep
    @SuppressWarnings("unused")
    private void haltActivity(final int aReason) {
        runOnUiThread(() -> {
            if (mConnectionAvailable && mWindows.getFocusedWindow() != null) {
                mWindows.getFocusedWindow().showAlert(
                        getString(R.string.not_entitled_title),
                        getString(R.string.not_entitled_message, getString(R.string.app_name)),
                        (index, isChecked) -> finish());
            }
        });
    }

    @Keep
    @SuppressWarnings("unused")
    private void handlePoorPerformance() {
        runOnUiThread(() -> {
            if (!mSettings.isPerformanceMonitorEnabled()) {
                return;
            }
            // Don't block poorly performing immersive pages.
            if (mIsPresentingImmersive.getValue()) {
                return;
            }
            WindowWidget window = mWindows.getFocusedWindow();
            if (window == null || window.getSession() == null) {
                return;
            }
            final String originalUri = window.getSession().getCurrentUri();
            if (mPoorPerformanceAllowList.contains(originalUri)) {
                return;
            }
            window.getSession().loadHomePage();
            final String[] buttons = {getString(R.string.ok_button), getString(R.string.performance_unblock_page)};
            window.showConfirmPrompt(getString(R.string.performance_title),
                    getString(R.string.performance_message),
                    buttons,
                    (index, isChecked) -> {
                if (index == PromptDialogWidget.NEGATIVE) {
                    mPoorPerformanceAllowList.add(originalUri);
                    window.getSession().loadUri(originalUri);
                }
            });
        });
    }

    @Keep
    @SuppressWarnings("unused")
    private void onAppLink(String aJSON) {
        runOnUiThread(() -> {
            try {
                JSONObject object = new JSONObject(aJSON);
                String uri = object.optString(EXTRA_URL);
                Session session = SessionStore.get().getActiveSession();
                if (!StringUtils.isEmpty(uri) && session != null) {
                    session.loadUri(uri);
                }

            } catch (Exception ex) {
                Log.e(LOGTAG, "Error parsing app link JSON: " + ex.toString());
            }

        });
    }

    @Keep
    @SuppressWarnings("unused")
    private void disableLayers() {
        runOnUiThread(() -> {
            SettingsStore.getInstance(this).setDisableLayers(true);
        });
    }

    @Keep
    @SuppressWarnings("unused")
    private void appendAppNotesToCrashReport(String aNotes) {
        runOnUiThread(() -> EngineProvider.INSTANCE.getOrCreateRuntime(VRBrowserActivity.this).appendAppNotesToCrashReport(aNotes));
    }

    @Keep
    @SuppressWarnings("unused")
    private void updateControllerBatteryLevels(final int leftLevel, final int rightLevel) {
        runOnUiThread(() -> updateBatteryLevels(leftLevel, rightLevel));
    }

    private void updateBatteryLevels(final int leftLevel, final int rightLevel) {
        long currentTime = System.nanoTime();
        if (((currentTime - mLastBatteryUpdate) >= BATTERY_UPDATE_INTERVAL) || mLastBatteryLevel == -1) {
            mLastBatteryUpdate = currentTime;
            BatteryManager bm = (BatteryManager)getSystemService(BATTERY_SERVICE);
            mLastBatteryLevel = bm == null ? 100 : bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
        }

        Intent intent = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            intent = this.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED), Context.RECEIVER_NOT_EXPORTED);
        } else {
            intent = this.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        }
        int plugged = intent == null ? -1 : intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1);
        boolean isCharging = plugged == BatteryManager.BATTERY_PLUGGED_AC || plugged == BatteryManager.BATTERY_PLUGGED_USB || plugged == BatteryManager.BATTERY_PLUGGED_WIRELESS;
        mTray.setBatteryLevels(mLastBatteryLevel, isCharging, leftLevel, rightLevel);
    }

    @Keep
    @SuppressWarnings("unused")
    private void onAppFocusChanged(final boolean aIsFocused) {
        runOnUiThread(() -> {
            Session session = SessionStore.get().getActiveSession();
            if (session.getActiveVideo() == null || !session.getActiveVideo().isActive())
                return;
            if (aIsFocused) {
                if (mPrevActiveMedia != null && mPrevActiveMedia == session.getActiveVideo())
                    mPrevActiveMedia.play();
            } else if (session.getActiveVideo().isPlaying()) {
                mPrevActiveMedia = session.getActiveVideo();
                mPrevActiveMedia.pause();
            }
        });
    }

    @Keep
    @SuppressWarnings("unused")
    private void setEyeTrackingSupported(final boolean isSupported) { mIsEyeTrackingSupported = isSupported; }

    @Keep
    @SuppressWarnings("unused")
    private void setHandTrackingSupported(final boolean isSupported) {
        mIsHandTrackingSupported = isSupported;
    }

    @Keep
    @SuppressWarnings("unused")
    private void onControllersAvailable() {
        mAreControllersAvailable = true;
    }

    private SurfaceTexture createSurfaceTexture() {
        int[] ids = new int[1];
        GLES20.glGenTextures(1, ids, 0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0]);

        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        int error = GLES20.glGetError();
        if (error != GLES20.GL_NO_ERROR) {
            Log.e(LOGTAG, "OpenGL Error creating SurfaceTexture: " + error);
        }

        return new SurfaceTexture(ids[0]);
    }

    void createOffscreenDisplay() {
        final SurfaceTexture texture = createSurfaceTexture();
        runOnUiThread(() -> {
            mOffscreenDisplay = new OffscreenDisplay(VRBrowserActivity.this, texture, 16, 16);
            mOffscreenDisplay.setContentView(mWidgetContainer);
        });
    }

    void createCaptureSurface() {
        final SurfaceTexture texture = createSurfaceTexture();
        runOnUiThread(() -> {
            SettingsStore settings = SettingsStore.getInstance(this);
            texture.setDefaultBufferSize(settings.getWindowWidth(), settings.getWindowHeight());
            BitmapCache.getInstance(this).setCaptureSurface(texture);
        });
    }

    @Override
    public int newWidgetHandle() {
        return mWidgetHandleIndex++;
    }


    public void addWidgets(final Iterable<? extends Widget> aWidgets) {
        for (Widget widget : aWidgets) {
            addWidget(widget);
        }
    }

    private void updateActiveDialog(final Widget aWidget) {
        if (!aWidget.isDialog()) {
            return;
        }

        if (aWidget.isVisible()) {
            mActiveDialog = aWidget;
        } else if (aWidget == mActiveDialog && !aWidget.isVisible()) {
            mActiveDialog = null;
        }
    }

    @SuppressWarnings("BooleanMethodIsAlwaysInverted")
    private boolean isWidgetInputEnabled(Widget aWidget) {
        return mActiveDialog == null || aWidget == null || mActiveDialog == aWidget || aWidget instanceof KeyboardWidget;
    }

    // WidgetManagerDelegate
    @Override
    public void addWidget(Widget aWidget) {
        if (aWidget == null) {
            return;
        }
        mWidgets.put(aWidget.getHandle(), aWidget);
        ((View)aWidget).setVisibility(aWidget.getPlacement().visible ? View.VISIBLE : View.GONE);
        final int handle = aWidget.getHandle();
        final WidgetPlacement clone = aWidget.getPlacement().clone();
        queueRunnable(() -> addWidgetNative(handle, clone));
        updateActiveDialog(aWidget);
    }

    private void enqueueUpdateWidgetNativeCall(int handle, WidgetPlacement placement) {
        mPendingNativeWidgetUpdates.put(handle, placement);

        if (mNativeWidgetUpdatesTask == null || mNativeWidgetUpdatesTask.isDone()) {
            mNativeWidgetUpdatesTask = mPendingNativeWidgetUpdatesExecutor.schedule(() -> {
                for (Map.Entry<Integer, WidgetPlacement> entry : mPendingNativeWidgetUpdates.entrySet()) {
                    queueRunnable(() -> updateWidgetNative(entry.getKey(), entry.getValue()));
                }
                mPendingNativeWidgetUpdates.clear();
            }, UPDATE_NATIVE_WIDGETS_DELAY, TimeUnit.MILLISECONDS);
        }
    }

    @Override
    public void updateWidget(final Widget aWidget) {
        if (aWidget == null) {
            return;
        }
        // Enqueue widget update calls in order to batch updates on the same widget. If a widget
        // updates several times in a short period of time, it's enough to call the native
        // method just once. This effectively reduces the amount of XR layer creation/destruction.
        enqueueUpdateWidgetNativeCall(aWidget.getHandle(), aWidget.getPlacement().clone());

        final int textureWidth = aWidget.getPlacement().textureWidth();
        final int textureHeight = aWidget.getPlacement().textureHeight();
        final int viewWidth = aWidget.getPlacement().viewWidth();
        final int viewHeight = aWidget.getPlacement().viewHeight();

        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams)((View)aWidget).getLayoutParams();
        if (params == null) {
            // Widget not added yet
            return;
        }
        UIWidget view = (UIWidget)aWidget;

        if (params.width != viewWidth || params.height != viewHeight) {
            params.width = viewWidth;
            params.height = viewHeight;
            if (view.isLayer()) {
                // Reuse last frame and do not render while resizing surface with Layers enabled.
                // Fixes resizing glitches.
                view.setResizing(true);
            }
            ((View)aWidget).setLayoutParams(params);
            aWidget.resizeSurface(textureWidth, textureHeight);
        }

        boolean visible = aWidget.getPlacement().visible;

        if (visible != (view.getVisibility() == View.VISIBLE)) {
            view.setVisibility(visible ? View.VISIBLE : View.GONE);
        }

        for (UpdateListener listener: mWidgetUpdateListeners) {
            listener.onWidgetUpdate(aWidget);
        }
        updateActiveDialog(aWidget);
    }

    @Override
    public void removeWidget(final Widget aWidget) {
        if (aWidget == null) {
            return;
        }
        mWidgets.remove(aWidget.getHandle());
        mWidgetContainer.removeView((View) aWidget);
        aWidget.setFirstPaintReady(false);
        queueRunnable(() -> removeWidgetNative(aWidget.getHandle()));
        if (aWidget == mActiveDialog) {
            mActiveDialog = null;
        }
    }

    @Override
    public void updateWidgetsPlacementTranslationZ() {
        for (Widget widget: mWidgets.values()) {
            widget.getPlacement().updateCylinderMapRadius();
            widget.updatePlacementTranslationZ();
            updateWidget(widget);
        }
    }

    @Override
    public void updateVisibleWidgets() {
        queueRunnable(this::updateVisibleWidgetsNative);
    }

    @Override
    public void recreateWidgetSurface(Widget aWidget) {
        queueRunnable(() -> recreateWidgetSurfaceNative(aWidget.getHandle()));
    }

    @Override
    public void setWidgetStereo(@NonNull Widget aWidget, boolean aStereo) {
        queueRunnable(() -> setWidgetStereoNative(aWidget.getHandle(), aStereo));
    }

    @Override
    public void startWidgetResize(final WindowWidget aWidget) {
        if (aWidget == null) {
            return;
        }
        mWindows.enterResizeMode();
        Pair<Float, Float> maxSize = aWidget.getMaxWorldSize();
        Pair<Float, Float> minSize = aWidget.getMinWorldSize();
        queueRunnable(() -> startWidgetResizeNative(aWidget.getHandle(), maxSize.first, maxSize.second, minSize.first, minSize.second));
    }

    @Override
    public void finishWidgetResize(final WindowWidget aWidget) {
        if (aWidget == null) {
            return;
        }
        mWindows.exitResizeMode();
        queueRunnable(() -> finishWidgetResizeNative(aWidget.getHandle()));
    }

    @Override
    public void startWidgetMove(final Widget aWidget, @WidgetMoveBehaviourFlags int aMoveBehaviour) {
        if (aWidget == null) {
            return;
        }
        queueRunnable(() -> startWidgetMoveNative(aWidget.getHandle(), aMoveBehaviour));
    }

    @Override
    public void finishWidgetMove() {
        queueRunnable(this::finishWidgetMoveNative);
    }

    @Override
    public void startWindowMove() {
        SettingsStore.getInstance(this).setHeadLockEnabled(false);
        setLockMode(WidgetManagerDelegate.CONTROLLER_LOCK);
    }

    @Override
    public void finishWindowMove() {
        setLockMode(WidgetManagerDelegate.NO_LOCK);
    }

    @Override
    public void addUpdateListener(@NonNull UpdateListener aUpdateListener) {
        if (!mWidgetUpdateListeners.contains(aUpdateListener)) {
            mWidgetUpdateListeners.add(aUpdateListener);
        }
    }

    @Override
    public void removeUpdateListener(@NonNull UpdateListener aUpdateListener) {
        mWidgetUpdateListeners.remove(aUpdateListener);
    }

    @Override
    public void addPermissionListener(PermissionListener aListener) {
        if (!mPermissionListeners.contains(aListener)) {
            mPermissionListeners.add(aListener);
        }
    }

    @Override
    public void removePermissionListener(PermissionListener aListener) {
        mPermissionListeners.remove(aListener);
    }

    @Override
    public void addFocusChangeListener(@NonNull FocusChangeListener aListener) {
        if (!mFocusChangeListeners.contains(aListener)) {
            mFocusChangeListeners.add(aListener);
        }
    }

    @Override
    public void removeFocusChangeListener(@NonNull FocusChangeListener aListener) {
        mFocusChangeListeners.remove(aListener);
    }


    @Override
    public void addWorldClickListener(WorldClickListener aListener) {
        if (!mWorldClickListeners.contains(aListener)) {
            mWorldClickListeners.add(aListener);
        }
    }

    @Override
    public void removeWorldClickListener(WorldClickListener aListener) {
        mWorldClickListeners.remove(aListener);
    }

    @Override
    public void addWebXRListener(WebXRListener aListener) {
        mWebXRListeners.add(aListener);
    }

    @Override
    public void removeWebXRListener(WebXRListener aListener) {
        mWebXRListeners.remove(aListener);
    }

    @Override
    public void setWebXRIntersitialState(@WebXRInterstitialState int aState) {
        queueRunnable(() -> setWebXRIntersitialStateNative(aState));
    }

    @Override
    public boolean isWebXRIntersitialHidden() {
        return mHideWebXRIntersitial;
    }

    @Override
    public boolean isWebXRPresenting() {
        return mIsPresentingImmersive.getValue();
    }

    @Override
    public boolean isLaunchImmersive() {
        // This method may be called before we have parsed the current Intent.
        return mLaunchImmersive ||
                (getIntent() != null && getIntent().getBooleanExtra(EXTRA_LAUNCH_IMMERSIVE, false)
                        && getIntent().getStringExtra(EXTRA_LAUNCH_IMMERSIVE_ELEMENT_XPATH) != null);
    }

    @Override
    public void pushBackHandler(@NonNull Runnable aRunnable) {
        mBackHandlers.addLast(aRunnable);
    }

    @Override
    public void popBackHandler(@NonNull Runnable aRunnable) {
        mBackHandlers.removeLastOccurrence(aRunnable);
    }

    @Override
    public void pushWorldBrightness(Object aKey, float aBrightness) {
        if (mCurrentBrightness.second != aBrightness) {
            queueRunnable(() -> setWorldBrightnessNative(aBrightness));
        }
        mBrightnessQueue.add(mCurrentBrightness);
        mCurrentBrightness = Pair.create(aKey, aBrightness);
    }

    @Override
    public void setWorldBrightness(Object aKey, final float aBrightness) {
        if (mCurrentBrightness.first == aKey) {
            if (mCurrentBrightness.second != aBrightness) {
                mCurrentBrightness = Pair.create(aKey, aBrightness);
                queueRunnable(() -> setWorldBrightnessNative(aBrightness));
            }
        } else {
            for (int i = mBrightnessQueue.size() - 1; i >= 0; --i) {
                if (mBrightnessQueue.get(i).first == aKey) {
                    mBrightnessQueue.set(i, Pair.create(aKey, aBrightness));
                    break;
                }
            }
        }
    }

    @Override
    public void popWorldBrightness(Object aKey) {
        if (mBrightnessQueue.size() == 0) {
            return;
        }
        if (mCurrentBrightness.first == aKey) {
            float brightness = mCurrentBrightness.second;
            mCurrentBrightness = mBrightnessQueue.removeLast();
            if (mCurrentBrightness.second != brightness) {
                queueRunnable(() -> setWorldBrightnessNative(mCurrentBrightness.second));
            }

            return;
        }
        for (int i = mBrightnessQueue.size() - 1; i >= 0; --i) {
            if (mBrightnessQueue.get(i).first == aKey) {
                mBrightnessQueue.remove(i);
                break;
            }
        }
    }

    @Override
    public void triggerHapticFeedback(int controllerId) {
        SettingsStore settings = SettingsStore.getInstance(this);
        if (settings.isHapticFeedbackEnabled()) {
            queueRunnable(() -> triggerHapticFeedbackNative(settings.getHapticPulseDuration(), settings.getHapticPulseIntensity(), controllerId));
        }
    }

    @Override
    public void setControllersVisible(final boolean aVisible) {
        queueRunnable(() -> setControllersVisibleNative(aVisible));
    }

    @Override
    public void keyboardDismissed() {
        mNavigationBar.showVoiceSearch();
    }

    @Override
    public void updateEnvironment() {
        queueRunnable(this::updateEnvironmentNative);
    }

    @Override
    public void updateKeyboardDictionary() {
        mKeyboard.updateDictionary();
    }

    @Override
    public void updatePointerColor() {
        queueRunnable(this::updatePointerColorNative);
    }

    @Override
    public boolean isPermissionGranted(@NonNull String permission) {
        return mPermissionDelegate.isPermissionGranted(permission);
    }

    @Override
    public void requestPermission(String originator, @NonNull String permission, OriginatorType originatorType, WSession.PermissionDelegate.Callback aCallback) {
        Session session = SessionStore.get().getActiveSession();
        if (originatorType == OriginatorType.WEBSITE) {
            mPermissionDelegate.onWebsitePermissionRequest(session.getWSession(), originator, permission, aCallback);
        } else {
            mPermissionDelegate.onAndroidPermissionsRequest(session.getWSession(), new String[]{permission}, aCallback);
        }
    }

    @Override
    @Deprecated
    public void onRequestPermissionsResult(int requestCode, @NonNull  String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);

        runOnUiThread(() -> {
            for (PermissionListener listener : mPermissionListeners) {
                listener.onRequestPermissionsResult(requestCode, permissions, grantResults);
            }
        });
    }

    @Override
    public void showVRVideo(final int aWindowHandle, final @VideoProjectionMenuWidget.VideoProjectionFlags int aVideoProjection) {
        if (mSettings.isHeadLockEnabled()) {
            mSettings.setHeadLockEnabled(false);
            shouldRestoreHeadLockOnVRVideoExit = true;
        }
        queueRunnable(() -> showVRVideoNative(aWindowHandle, aVideoProjection));
    }

    @Override
    public void hideVRVideo() {
        queueRunnable(this::hideVRVideoNative);

        if (shouldRestoreHeadLockOnVRVideoExit) {
            mSettings.setHeadLockEnabled(true);
        }
    }

    @Override
    public void togglePassthrough() {
        mIsPassthroughEnabled = !mIsPassthroughEnabled;
        queueRunnable(() -> togglePassthroughNative());
    }

    @Override
    public boolean isPassthroughEnabled() {
        return mIsPassthroughEnabled;
    }
    @Override
    public boolean isPassthroughSupported() {
        return DeviceType.isOculusBuild() || DeviceType.isLynx() || DeviceType.isSnapdragonSpaces() || DeviceType.isPicoXR();
    }
    @Override
    public boolean areControllersAvailable() {
        return mAreControllersAvailable;
    }

    @Override
    public void setLockMode(@LockMode int lockMode) {
        queueRunnable(() -> setLockEnabledNative(lockMode));
    }

    @Override
    public void recenterUIYaw(@YawTarget int aTarget) {
        queueRunnable(() -> recenterUIYawNative(aTarget));
    }

    @Override
    public void setCylinderDensity(final float aDensity) {
        if (mWindows != null && aDensity == 0.0f && mWindows.getWindowsCount() > 1) {
            return;
        }
        setCylinderDensityForce(aDensity);
    }

    @Override
    public void setCylinderDensityForce(final float aDensity) {
        mCurrentCylinderDensity = aDensity;
        queueRunnable(() -> setCylinderDensityNative(aDensity));
        if (mWindows != null) {
            mWindows.updateCurvedMode(false);
        }
    }

    @Override
    public void setCenterWindows(boolean isCenterWindows) {
        if (mWindows != null) {
            mWindows.setCenterWindows(isCenterWindows);
            updateVisibleWidgets();
        }
    }

    @Override
    public float getCylinderDensity() {
        return mCurrentCylinderDensity;
    }

    @Override
    public boolean canOpenNewWindow() {
        return mWindows.canOpenNewWindow();
    }

    @Override
    public void openNewWindow(String uri) {
        WindowWidget newWindow = mWindows.addWindow();
        if ((newWindow != null) && (newWindow.getSession() != null)) {
            newWindow.getSession().loadUri(uri);
        }
    }

    @Override
    public void openNewTab(@NonNull String uri) {
        mWindows.addBackgroundTab(mWindows.getFocusedWindow(), uri);
    }

    @Override
    public void openNewTabForeground(@NonNull String uri) {
        mWindows.addTab(mWindows.getFocusedWindow(), uri);
    }

    private boolean openNewTabNoInterrupt(@NonNull WindowWidget window, @NonNull String uri) {
        if (window.getSession() == null || window.getSession().getActiveVideo() != null) {
            return false;
        }

        mWindows.addTab(window, uri);
        mWindows.focusWindow(window);
        return true;
    }
    @Override
    public void openNewPageNoInterrupt(@NonNull String uri) {
        if (openNewTabNoInterrupt(mWindows.getFocusedWindow(), uri)) { return; }

        // If we have video playing in current window, ensure we don't open a new tab
        // in a window that has active video
        if (mWindows.getWindowsCount() > 1) {
            for (WindowWidget window : mWindows.getCurrentWindows()) {
                if (openNewTabNoInterrupt(window, uri)) { return; }
            }
        }
        // All the current opened Windows have video playing, so we have to open uri in a new window.
        // If we have maximum window number, then open the uri as a new tab in current window.
        if (canOpenNewWindow()) {
            openNewWindow(uri);
        } else {
            openNewTabForeground(uri);
        }
    }

    @Override
    public WindowWidget getFocusedWindow() {
        return mWindows.getFocusedWindow();
    }

    @Override
    public TrayWidget getTray() {
        return mTray;
    }

    @Override
    public NavigationBarWidget getNavigationBar() {
        return mNavigationBar;
    }

    @Override
    public Windows getWindows() {
        return mWindows;
    }

    public MangaLibraryWidget getMangaLibrary() {
        return mMangaLibrary;
    }

    public MangaReaderWidget getMangaReader() {
        return mMangaReader;
    }

    /**
     * One UI, three modes. The stock browser window is never hidden (the native
     * tray is its child), so switching between browser and manga is always
     * reversible. Manga panels are placed slightly in front of that window.
     */
    /** Re-applies the current manga/browser UI mode. Used by TrayWidget to restore
     *  the manga state after a settings dialog (opened while the browser window was
     *  hidden) closes. */
    public void syncMangaUiMode() {
        applyUiMode();
    }

    private void applyUiMode() {
        if (mTray == null || mWindows == null) {
            return;
        }
        boolean browserMode = (mMangaUiMode == UI_BROWSER);
        // The settings dialog lives on the browser window. Manga panels are
        // separate floating widgets placed *in front* of that window, so while
        // the dialog is open they must step aside and the window must stay
        // visible - otherwise the dialog is covered by the manga UI.
        boolean dialogOpen = mTray.isSettingsWidgetVisible();
        WindowWidget focused = mWindows.getFocusedWindow();
        if (focused != null) {
            focused.setVisible(browserMode || dialogOpen);
        }
        if (mNavigationBar != null) {
            mNavigationBar.setVisible(browserMode && !dialogOpen);
        }
        if (mTray != null) {
            // The tray is a child of the manga surface in manga / reader mode,
            // so the native WidgetMover moves the page UI, the floating grab
            // bar and the control bar together - exactly like a browser window.
            // Re-parent only when the target changes: the stored offset is
            // relative and must not be recomputed after the user has dragged.
            UIWidget mangaSurface = (browserMode || dialogOpen) ? null
                    : (mMangaUiMode == UI_READER ? mMangaReader : mMangaLibrary);
            int wantedParent = mangaSurface != null ? mangaSurface.getHandle() : -1;
            if (mangaSurface == null) {
                // Restore unconditionally. Previously this was gated on a
                // remembered parent handle, which could be stale (-1) and left
                // the tray parented to a hidden manga widget -> the control bar
                // vanished after switching to the browser and there was no way
                // back. setMangaParent/setMangaDetached are both idempotent.
                mTray.setMangaParent(null);
                mTray.setMangaDetached(false);
                if (mMangaDragBar != null) {
                    mMangaDragBar.detach();
                }
                mMangaTrayParentHandle = -1;
            } else if (mMangaTrayParentHandle != wantedParent) {
                mTray.setMangaDetached(true);
                mTray.setMangaParent(mangaSurface);
                if (mMangaDragBar != null) {
                    mMangaDragBar.attachTo(mangaSurface);
                }
                mMangaTrayParentHandle = wantedParent;
            }
            mTray.setVisible(true);
            // setVisible(true) is a no-op when the flag is already true, so it
            // may not push the freshly restored parentHandle to the native
            // widget tree. Force one placement sync to guarantee the control
            // bar really comes back after a hide/show cycle.
            mTray.updateWidget();
            // Always keep the manga control bar (MODE_MANGA) so the user can move
            // between browser / shelf / reader at any time. Only the reader shows
            // the reader-specific bar. This guarantees the control bar is never
            // lost after switching to the browser.
            mTray.setMangaMode(mMangaUiMode == UI_READER && !dialogOpen
                    ? TrayWidget.MODE_READER : TrayWidget.MODE_MANGA);
            mTray.setMangaPage(mMangaPage);
        }
        if (mMangaLibrary != null) {
            // The shelf is only shown in library mode; it must stay hidden while a
            // page is open so only the image and the control bar remain.
            mMangaLibrary.setVisible(mMangaUiMode == UI_LIBRARY && !dialogOpen);
        }
        if (mMangaReader != null) {
            mMangaReader.setVisible(mMangaUiMode == UI_READER && !dialogOpen);
        }
        if (mManga3DPanel != null
                && (mMangaUiMode != UI_READER || dialogOpen)) {
            // The panel is parented to the reader; it may not outlive it.
            mManga3DPanel.close();
        }
        Log.i("MangaMode", "mode=" + mMangaUiMode + " page=" + mMangaPage
                + " browserVisible=" + browserMode + " dialog=" + dialogOpen);
    }

    /** Called by TrayWidget when the merged settings dialog opens or closes.
     *  applyUiMode() reads the dialog's LIVE visibility, so the result is
     *  correct regardless of when the widget's own listener fires. */
    public void onMangaSettingsVisibilityChanged(boolean visible) {
        applyUiMode();
    }

    /** Keeps the tray and the floating grab bar at a fixed world position and
     *  size when a canvas zoom grows the manga surface upwards. */
    public void onMangaCanvasResized(float deltaParentY, float deltaParentZ) {
        // Only compensate while the tray/bar really are children of the manga
        // surface. In browser mode they are attached to the window and must
        // stay where they are. TrayWidget itself checks its own parent flag,
        // so a stale dialog state can never suppress the re-pin.
        if (mMangaUiMode == UI_BROWSER || mTray == null) {
            return;
        }
        mTray.onMangaParentResized(deltaParentY, deltaParentZ);
        if (mMangaDragBar != null) {
            mMangaDragBar.onMangaParentResized(deltaParentY, deltaParentZ);
        }
        if (mManga3DPanel != null && mManga3DPanel.isOpen() && mMangaReader != null) {
            // Keep it where it was relative to the page: the canvas grew but
            // the panel must not scale with it.
            mManga3DPanel.reposition();
        }
    }

    /** Applies a newly chosen continuous-mode aspect ratio immediately. */
    public void refreshMangaCanvasSize() {
        if (mMangaReader != null) {
            mMangaReader.reapplyCanvasSize();
        }
    }

    private void setUiMode(int mode) {
        mMangaUiMode = mode;
        mMangaMode = mode != UI_BROWSER;
        applyUiMode();
        if (mode == UI_BROWSER && !mMangaBrowserBackHandlerActive) {
            pushBackHandler(mMangaBrowserBackHandler);
            mMangaBrowserBackHandlerActive = true;
        } else if (mode != UI_BROWSER && mMangaBrowserBackHandlerActive) {
            popBackHandler(mMangaBrowserBackHandler);
            mMangaBrowserBackHandlerActive = false;
        }
        // Controller back button: reading -> bookshelf, bookshelf -> parent.
        // Swap the handler whenever the manga UI mode changes so handlers do
        // not stack up. UI_BROWSER is handled above (browser -> bookshelf).
        Runnable handler = null;
        if (mode == UI_READER) {
            handler = this::handleMangaReaderBack;
        } else if (mode == UI_LIBRARY) {
            handler = this::handleMangaLibraryBack;
        }
        if (mMangaBackHandlerMode != mode) {
            if (mMangaBackHandler != null) {
                popBackHandler(mMangaBackHandler);
            }
            if (handler != null) {
                pushBackHandler(handler);
            }
            mMangaBackHandler = handler;
            mMangaBackHandlerMode = mode;
        }
    }

    /** Bookshelf back: step up a folder / leave a source sub-page. If already
     *  at the bookshelf root, remove this handler and fall through to Wolvic's
     *  default back (browser / exit confirmation). */
    private void handleMangaLibraryBack() {
        if (mMangaLibrary != null && mMangaLibrary.goBack()) {
            return;
        }
        if (mMangaBackHandler != null) {
            popBackHandler(mMangaBackHandler);
            mMangaBackHandler = null;
            mMangaBackHandlerMode = -1;
        }
        // Fall back to the browser.
        showBrowserFromManga();
    }

    /** Opens the merged settings dialog directly on the manga tab. */
    public void showMangaSettingsTab() {
        if (mTray != null) {
            mTray.showSettingsDialog(SettingsView.SettingViewType.MANGA);
        }
    }

    /** Opens one of the manga settings sub pages from the manga tab. */
    public void showMangaSettingsSubPage(String key) {
        if (mTray == null || key == null) {
            return;
        }
        final SettingsView.SettingViewType type;
        switch (key) {
            case "READER":
                type = SettingsView.SettingViewType.MANGA_READER;
                break;
            case "SOURCES":
                type = SettingsView.SettingViewType.MANGA_SOURCES;
                break;
            case "DOWNLOADS":
                type = SettingsView.SettingViewType.MANGA_DOWNLOADS;
                break;
            case "BACKUP":
                type = SettingsView.SettingViewType.MANGA_BACKUP;
                break;
            case "ADVANCED":
                type = SettingsView.SettingViewType.MANGA_ADVANCED;
                break;
            default:
                return;
        }
        android.util.Log.i("MangaSettingsPanel", "activity showMangaSettingsSubPage " + type);
        mTray.showMangaSettingsView(type);
    }

    /** Single entry point for all manga actions coming from Wolvic's tray. */
    public void onMangaTrayAction(String action) {
        if (action == null) {
            return;
        }
        Log.i("MangaTray", "action=" + action + " mode=" + mMangaUiMode);
        switch (action) {
            case "MANGA":
            case "LIBRARY":
            case "HISTORY":
            case "LOCAL":
            case "SMB":
            case "WEBDAV":
            case "EXTENSIONS": {
                String page = "MANGA".equals(action) ? mMangaPage : action;
                // Leaving the reader from the control bar must take the same
                // exit path as 返回 (persist + sync); previously it just swapped
                // the UI mode, so the session's page was never written.
                if (mMangaUiMode == UI_READER) {
                    closeMangaReader();
                }
                mMangaPage = page;
                setUiMode(UI_LIBRARY);
                if (mMangaLibrary != null) {
                    mMangaLibrary.showPage(page);
                }
                if (mTray != null) {
                    mTray.setMangaPage(page);
                }
                break;
            }
            case "BROWSER":
                // Toggle between the browser and the manga shelf so the control
                // bar's browser button always offers a way back.
                if (mMangaUiMode == UI_READER) {
                    // Same reason as above: the reader has to be closed through
                    // its own path so the mark is saved and pushed.
                    closeMangaReader();
                    setUiMode(UI_BROWSER);
                    break;
                }
                setUiMode(mMangaUiMode == UI_BROWSER ? UI_LIBRARY : UI_BROWSER);
                break;
            case "SETTINGS":
            case "SYSTEM_SETTINGS":
                // One merged settings surface: the stock dialog with a browser
                // tab (default) and a manga tab. No second-level manga page.
                if (mTray != null) {
                    mTray.showSettingsDialog(SettingsView.SettingViewType.MAIN);
                }
                break;
            case "READER_BACK":
                closeMangaReader();
                break;
            case "READER_PREV":
                if (mMangaReader != null) {
                    mMangaReader.pageDelta(-1);
                }
                break;
            case "READER_NEXT":
                if (mMangaReader != null) {
                    mMangaReader.pageDelta(1);
                }
                break;
            case "READER_GOTO":
                if (mMangaReader != null) {
                    mMangaReader.openGotoDialog();
                }
                break;
            case "READER_SCALE":
                if (mMangaReader != null) {
                    mMangaReader.cycleScale();
                }
                break;
            case "READER_DIRECTION":
                if (mMangaReader != null) {
                    mMangaReader.cycleDirection();
                }
                break;
            case "READER_3D":
                // The control bar owns a single 3D entry point: a panel with
                // the on/off switch, the quality pair and the parallax
                // percentage, so none of it needs a trip to Settings.
                if (mMangaReader != null) {
                    if (mManga3DPanel == null) {
                        mManga3DPanel = new Manga3DPanelWidget(this);
                    }
                    mManga3DPanel.toggle(mMangaReader);
                }
                break;
            case "READER_AUTO":
                if (mMangaReader != null) {
                    mMangaReader.toggleAutoAdvance();
                }
                break;
            case "READER_DELETE":
                if (mMangaReader != null) {
                    mMangaReader.requestDeleteChapter();
                }
                break;
            case "READER_DOUBLE":
                if (mMangaReader != null) {
                    mMangaReader.toggleDoublePage();
                }
                break;
            default:
                break;
        }
    }

    /** Opens the reader as an independent floating window in front of the shelf. */
    public void openMangaReader(File folder) {
        openMangaReader(folder, -1);
    }

    /** Opens the reader directly at a chosen page (thumbnail view / continue). */
    public void openMangaReader(File folder, int startIndex) {
        if (folder == null) {
            return;
        }
        if (mMangaReader == null) {
            mMangaReader = new MangaReaderWidget(this);
            mMangaReader.show(UIWidget.REQUEST_FOCUS);
        }
        mMangaReader.setFolder(folder, startIndex);
        MangaSettings.get(this).setLastReadFolder(folder.getAbsolutePath());
        setUiMode(UI_READER);
        // Re-apply the persisted canvas size every time the reader opens, so a
        // restored preference can never be lost to an early layout pass.
        mMangaReader.reapplyCanvasSize();
        Log.i("MangaMode", "openReader " + folder.getAbsolutePath() + " at=" + startIndex);
    }

    /** Opens a folder at the page containing a specific file (thumbnail view). */
    public void openMangaReader(File folder, String startFilePath) {
        if (folder == null) {
            return;
        }
        if (mMangaReader == null) {
            mMangaReader = new MangaReaderWidget(this);
            mMangaReader.show(UIWidget.REQUEST_FOCUS);
        }
        mMangaReader.setFolder(folder, startFilePath);
        MangaSettings.get(this).setLastReadFolder(folder.getAbsolutePath());
        setUiMode(UI_READER);
        mMangaReader.reapplyCanvasSize();
        Log.i("MangaMode", "openReader " + folder.getAbsolutePath()
                + " file=" + startFilePath);
    }

    /** Back in the reader: the floating 3D panel is a separate widget, so it
     *  has to be dismissed first - otherwise Back closed the book while the
     *  panel stayed on screen. */
    private void handleMangaReaderBack() {
        if (mManga3DPanel != null && mManga3DPanel.isOpen()) {
            mManga3DPanel.close();
            return;
        }
        closeMangaReader();
    }

    public void closeMangaReader() {
        String chapterKey = null;
        if (mMangaReader != null) {
            // 换章后退出：把文件管理器带到当前章节目录，而不是进来时的目录，
            // so the user can manage progress where they actually stopped.
            if (mMangaReader.chapterChangedSinceEntry()) {
                chapterKey = mMangaReader.currentChapterKey();
            }
            mMangaReader.persistState();
        }
        setUiMode(UI_LIBRARY);
        if (mMangaLibrary != null) {
            // Notify even without a chapter change: persistState() above wrote
            // this session's mark and the shelf uses the callback as its sync
            // point. A null key means "nothing to park the browser on".
            mMangaLibrary.onReaderClosed(chapterKey);
        }
    }

    /** Closes the reader and parks the file browser on [chapterKey] (used after
     *  the current chapter was deleted, so we land on its parent folder). */
    public void closeMangaReaderToChapter(String chapterKey) {
        if (mMangaReader != null) {
            mMangaReader.persistState();
        }
        setUiMode(UI_LIBRARY);
        if (chapterKey != null && mMangaLibrary != null) {
            mMangaLibrary.onReaderClosed(chapterKey);
        }
    }

    /** Opens the reader on a chapter playlist (local sub-folders or online
     *  source chapters) with cross-chapter page turns and progress restore. */
    public void openMangaReaderSession(MangaChapterSession session) {
        if (session == null || session.dirs.isEmpty()) {
            return;
        }
        if (mMangaReader == null) {
            mMangaReader = new MangaReaderWidget(this);
            mMangaReader.show(UIWidget.REQUEST_FOCUS);
        }
        // Make the reader widget VISIBLE and sized BEFORE loading/decoding.
        // Wolvic does not repaint a hidden or unsized widget's offscreen
        // surface: decoding while hidden left the previous manga's frame on
        // screen ("shows the old manga"), and decoding before the first layout
        // made applyImageTransform() bail out on vw/vh==0 so the new page never
        // appeared (only the hint text) until the user toggled in/out a few
        // times and a late layout finally applied the matrix.
        setUiMode(UI_READER);
        int index = Math.max(0, Math.min(session.index, session.dirs.size() - 1));
        MangaSettings.get(this).setLastReadFolder(session.dirs.get(index).getAbsolutePath());
        mMangaReader.reapplyCanvasSize();
        mMangaReader.setChapters(session);
        Log.i("MangaMode", "openReaderSession chapters=" + session.dirs.size()
                + " index=" + session.index + " page=" + session.page);
    }

    /** Restore the stock browser UI from manga mode. */
    public void showBrowserFromManga() {
        setUiMode(UI_BROWSER);
    }

    /** Returns from the browser to the manga bookshelf. */
    public void showMangaLibraryFromBrowser() {
        setUiMode(UI_LIBRARY);
    }

    @Override
    public void saveState() {
        mWindows.saveState();
    }

    @Override
    public void updateLocale(@NonNull Context context) {
        onConfigurationChanged(context.getResources().getConfiguration());
        getApplication().onConfigurationChanged(context.getResources().getConfiguration());
    }

    @Override
    public void setPointerMode(@PointerMode int mode) {
        queueRunnable(() -> setPointerModeNative(mode));
    }

    @Override
    public void setHandTrackingEnabled(boolean value) {
        mIsHandTrackingEnabled = value;
        queueRunnable(() -> setHandTrackingEnabledNative(value));
    }

    @Override
    public boolean isHandTrackingEnabled() {
        return mIsHandTrackingEnabled;
    }

    @Override
    public boolean isHandTrackingSupported() {
        return mIsHandTrackingSupported;
    }

    @Override
    @NonNull
    public AppServicesProvider getServicesProvider() {
        return (AppServicesProvider)getApplication();
    }

    @Override
    public KeyboardWidget getKeyboard() { return mKeyboard; }

    @Override
    public void onPlatformScrollEvent(float distanceX, float distanceY) {
        float SCROLL_SCALE = 32;
        handleScrollEvent(mLastMotionEventWidgetHandle, 0, distanceX / SCROLL_SCALE, distanceY / SCROLL_SCALE);
    }

    @Override
    public void checkEyeTrackingPermissions(@NonNull EyeTrackingCallback callback) {
        if (isPermissionGranted(getEyeTrackingPermissionString())) {
            callback.onEyeTrackingPermissionRequest(true);
            return;
        }

        PromptDialogWidget dialog = new PromptDialogWidget(this);
        dialog.setTitle(R.string.eye_tracking_permission_title);
        dialog.setDescription(R.string.eye_tracking_permission_message);
        dialog.setButtons(new int[] {R.string.ok_button});
        dialog.setCheckboxVisible(false);
        dialog.setIcon(R.drawable.mozac_ic_warning_fill_24);
        dialog.setButtonsDelegate((index, isChecked) -> {
            dialog.hide(UIWidget.REMOVE_WIDGET);
            dialog.releaseWidget();
            requestPermission(null, getEyeTrackingPermissionString(), OriginatorType.APPLICATION, new WSession.PermissionDelegate.Callback() {
                @Override
                public void grant() {
                    callback.onEyeTrackingPermissionRequest(true);
                }

                @Override
                public void reject() {
                    callback.onEyeTrackingPermissionRequest(false);
                }
            });
        });
        dialog.show(UIWidget.REQUEST_FOCUS);
    }

    @Override
    public boolean isEyeTrackingSupported() { return mIsEyeTrackingSupported; }

    @Keep
    @SuppressWarnings("unused")
    private void moveWindowDistance(float aMeters) {
        // Accumulated rather than applied from the distance the grab started at, so
        // that the clamping below cannot wind up: an absolute value keeps growing past
        // the end of the range and then has to be unwound before the window moves
        // again. Reversing is still exact, as the increments telescope.
        float range = Math.abs(WidgetPlacement.floatDimension(this, R.dimen.window_world_z_max)
                - WidgetPlacement.floatDimension(this, R.dimen.window_world_z_min));
        if (range <= 0)
            return;
        float distance = mSettings.getWindowDistance() + (aMeters * WINDOW_MOVE_GAIN) / range;
        mSettings.setWindowDistance(Math.max(0.0f, Math.min(distance, 1.0f)));
    }

    private boolean supportsCompositionLayers() {
        assert(mMaxCompositionLayers.isPresent());
        return mMaxCompositionLayers.getAsInt() > 1;
    }

    @Keep
    @SuppressWarnings("unused")
    private void onMaxCompositionLayersAvailable(int aNumLayers) {
        assert(!mMaxCompositionLayers.isPresent());
        mMaxCompositionLayers = OptionalInt.of(aNumLayers);
        boolean supportsLayers = supportsCompositionLayers();
        Log.i(LOGTAG, "Max composition layers: " + aNumLayers + " so " + (supportsLayers ? "enabling" : "disabling") + " layers support");
        runOnUiThread(() -> {
            for (CheckCompositionLayersCallback callback : mCompositionLayersPendingCallbacks) {
                callback.onCompositionLayersSupport(supportsLayers);
            }
            mCompositionLayersPendingCallbacks.clear();
        });
    }

    @Override
    public void checkCompositionLayersSupported(@NonNull CheckCompositionLayersCallback callback) {
        if (!mMaxCompositionLayers.isPresent()) {
            mCompositionLayersPendingCallbacks.add(callback);
            return;
        }
        callback.onCompositionLayersSupport(supportsCompositionLayers());
    }

    private native void addWidgetNative(int aHandle, WidgetPlacement aPlacement);
    private native void updateWidgetNative(int aHandle, WidgetPlacement aPlacement);
    private native void updateVisibleWidgetsNative();
    private native void removeWidgetNative(int aHandle);
    private native void recreateWidgetSurfaceNative(int aHandle);
    private native void setWidgetStereoNative(int aHandle, boolean aStereo);
    private native float[] getHeadPoseNative();
    private native float[] getHeadPoseInWidgetNative(int aHandle);

    /**
     * Head pose in world space: position, then the head's right, up and forward
     * axes. {@code null} when the native side cannot answer.
     *
     * <p>Widgets that reproject their content from the real eye positions (the
     * reader's spatial 3D mode) poll this; it is the one piece of view state
     * Java has no other way to reach.
     */
    @Nullable
    public float[] getHeadPose() {
        try {
            return getHeadPoseNative();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Head pose in a widget's own frame (x right, y up, z out of the panel),
     * metres, with the widget's world width appended: 13 floats.
     */
    @Nullable
    public float[] getHeadPoseInWidget(int aHandle) {
        try {
            return getHeadPoseInWidgetNative(aHandle);
        } catch (Throwable t) {
            return null;
        }
    }
    private native void startWidgetResizeNative(int aHandle, float maxWidth, float maxHeight, float minWidth, float minHeight);
    private native void finishWidgetResizeNative(int aHandle);
    private native void startWidgetMoveNative(int aHandle, int aMoveBehaviour);
    private native void finishWidgetMoveNative();
    private native void setWorldBrightnessNative(float aBrightness);
    private native void triggerHapticFeedbackNative(float aPulseDuration, float aPulseIntensity, int aControllerId);
    private native void setTemporaryFilePath(String aPath);
    private native void exitImmersiveNative();
    private native void workaroundGeckoSigAction();
    private native void updateEnvironmentNative();
    private native void updatePointerColorNative();
    private native void showVRVideoNative(int aWindowHandler, int aVideoProjection);
    private native void hideVRVideoNative();
    private native void togglePassthroughNative();
    private native void setLockEnabledNative(@LockMode int aLockMode);
    private native void recenterUIYawNative(@YawTarget int aTarget);
    private native void setControllersVisibleNative(boolean aVisible);
    private native void runCallbackNative(long aCallback);
    private native void deleteCallbackNative(long aCallback);
    private native void setCylinderDensityNative(float aDensity);
    private native void setWebXRIntersitialStateNative(@WebXRInterstitialState int aState);
    private native void setIsServo(boolean aIsServo);
    private native void setPointerModeNative(@PointerMode int aMode);
    private native void setHandTrackingEnabledNative(boolean value);

}
