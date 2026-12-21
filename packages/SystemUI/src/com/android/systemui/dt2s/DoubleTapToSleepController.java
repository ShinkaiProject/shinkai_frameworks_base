package com.android.systemui.dt2s;

import android.app.ActivityManager;
import android.app.ActivityTaskManager;
import android.app.TaskInfo;
import android.app.WindowConfiguration;
import android.content.Context;
import android.database.ContentObserver;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.inputmethodservice.InputMethodService;
import android.os.Handler;
import android.os.PowerManager;
import android.os.RemoteException;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Choreographer;
import android.view.Display;
import android.view.GestureDetector;
import android.view.InputEvent;
import android.view.MotionEvent;
import android.window.WindowInfosListenerForTest;
import android.window.WindowInfosListenerForTest.DisplayInfo;
import android.window.WindowInfosListenerForTest.WindowInfo;

import com.android.systemui.CoreStartable;
import com.android.systemui.LauncherProxyService;
import com.android.systemui.dagger.SysUISingleton;
import com.android.systemui.dagger.qualifiers.Background;
import com.android.systemui.dagger.qualifiers.Main;
import com.android.systemui.keyguard.KeyguardUnlockAnimationController;
import com.android.systemui.keyguard.KeyguardWmStateRefactor;
import com.android.systemui.keyguard.data.repository.InWindowLauncherUnlockAnimationRepository;
import com.android.systemui.plugins.FalsingManager;
import com.android.systemui.plugins.statusbar.StatusBarStateController;
import com.android.systemui.shared.system.InputChannelCompat;
import com.android.systemui.shared.system.InputMonitorCompat;
import com.android.systemui.shared.system.TaskStackChangeListener;
import com.android.systemui.shared.system.TaskStackChangeListeners;
import com.android.systemui.shared.system.smartspace.SmartspaceState;
import com.android.systemui.statusbar.CommandQueue;
import com.android.systemui.statusbar.StatusBarState;
import com.android.wm.shell.shared.FocusTransitionListener;
import com.android.wm.shell.shared.ShellTransitions;

import java.io.PrintWriter;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import javax.inject.Inject;

import dagger.Lazy;

/**
 * Double tap to sleep for the Pixel Launcher home screen.
 *
 * The input monitor is only registered while every condition in
 * {@link #canHandleGesture()} holds, so it costs nothing in other apps, in recents, while the
 * keyboard is up or while anything else (an app window, an expanded bubble) has focus. Taps on
 * the launcher's At a Glance widget, search bar and dock are ignored as well: the At a Glance
 * area is taken from the bounds the launcher reports to SystemUI, with a fixed band as
 * fallback, and the search bar and dock use a fixed band at the bottom. Touches that land on
 * another window above the launcher, such as Messenger chat heads, which are overlay windows
 * and not tasks, are ignored too.
 */
@SysUISingleton
public final class DoubleTapToSleepController implements CoreStartable {

    private static final String TAG = "DT2SController";
    private static final String LAUNCHER_PKG = "com.google.android.apps.nexuslauncher";
    private static final String MONITOR_NAME = "dt2s-monitor";
    private static final String DOUBLE_TAP_SLEEP_GESTURE =
            Settings.System.DOUBLE_TAP_SLEEP_GESTURE;

    // Regions of the home screen where a double tap is ignored: status bar + At a Glance at the
    // top, search bar + dock at the bottom. Capped as a fraction of the screen for landscape.
    // The top band is only a fallback for when the launcher hasn't reported its At a Glance bounds.
    private static final float TOP_EXCLUDED_DP = 160f;
    private static final float BOTTOM_EXCLUDED_DP = 200f;
    private static final float TOP_EXCLUDED_MAX_FRACTION = 0.20f;
    private static final float BOTTOM_EXCLUDED_MAX_FRACTION = 0.25f;
    // Extra room kept below the reported At a Glance bounds, and the lowest those bounds may end
    // (as a fraction of the screen height) to still be trusted.
    private static final float SMARTSPACE_MARGIN_DP = 8f;
    private static final float SMARTSPACE_MAX_BOTTOM_FRACTION = 0.5f;
    // The tap that completes a double tap on an app icon also opens the app. Sleep waits for that
    // task change, which stops monitoring and cancels it; in a bug report it came 67 ms after
    // the tap.
    private static final long SLEEP_DELAY_MS = 150;

    private final Context mContext;
    private final PowerManager mPowerManager;
    private final FalsingManager mFalsingManager;
    private final StatusBarStateController mStatusBarStateController;
    private final Handler mMainHandler;
    private final Executor mBackgroundExecutor;
    private final CommandQueue mCommandQueue;
    private final ShellTransitions mShellTransitions;
    private final LauncherProxyService mLauncherProxyService;
    private final Lazy<KeyguardUnlockAnimationController> mKeyguardUnlockAnimationController;
    private final Lazy<InWindowLauncherUnlockAnimationRepository> mInWindowLauncherRepository;

    private InputMonitorCompat mInputMonitorCompat;
    private InputChannelCompat.InputEventReceiver mInputEventReceiver;

    private final ContentObserver mDoubleTapToSleepObserver = new ContentObserver(null) {
        @Override
        public void onChange(boolean selfChange) {
            updateEnabledFromSetting();
        }
    };

    private GestureDetector mGestureDetector;

    // Window list from SurfaceFlinger, only kept while the input monitor is registered.
    private final WindowInfosListenerForTest mWindowInfosListener =
            new WindowInfosListenerForTest();
    private final BiConsumer<List<WindowInfo>, List<DisplayInfo>> mWindowInfosConsumer =
            this::onWindowInfosChanged;
    private volatile List<WindowInfo> mWindowInfos = Collections.emptyList();
    private volatile Matrix mDisplayTransform = null;

    private final AtomicBoolean mEnabled = new AtomicBoolean(false);

    // All of the following are only touched on the main thread.
    // True only while the launcher home is the globally focused task, not just the latest one.
    private boolean mLauncherHomeForeground = false;
    private boolean mBubbleExpanded = false;
    private boolean mOverviewShown = false;
    private boolean mImeVisible = false;

    private boolean mMonitoringActive = false;
    // True while the current touch started inside the allowed region and should reach the detector.
    private boolean mTrackingTouch = false;
    private String mLastBlockedReason = null;
    private final Runnable mSleepRunnable = this::triggerSleep;

    private final StatusBarStateController.StateListener mStatusBarStateListener =
            new StatusBarStateController.StateListener() {
                @Override
                public void onDozingChanged(boolean isDozing) {
                    mMainHandler.post(() -> {
                        if (!isDozing) {
                            refreshForegroundState();
                        } else {
                            updateMonitoring();
                        }
                    });
                }

                @Override
                public void onStateChanged(int newState) {
                    mMainHandler.post(() -> {
                        if (newState == StatusBarState.SHADE) {
                            refreshForegroundState();
                        } else {
                            updateMonitoring();
                        }
                    });
                }
            };

    @Inject
    public DoubleTapToSleepController(
            Context context,
            PowerManager powerManager,
            FalsingManager falsingManager,
            StatusBarStateController statusBarStateController,
            CommandQueue commandQueue,
            @Main Handler mainHandler,
            @Background Executor backgroundExecutor,
            ShellTransitions shellTransitions,
            LauncherProxyService launcherProxyService,
            Lazy<KeyguardUnlockAnimationController> keyguardUnlockAnimationController,
            Lazy<InWindowLauncherUnlockAnimationRepository> inWindowLauncherRepository) {
        mContext = context;
        mPowerManager = powerManager;
        mFalsingManager = falsingManager;
        mStatusBarStateController = statusBarStateController;
        mCommandQueue = commandQueue;
        mMainHandler = mainHandler;
        mBackgroundExecutor = backgroundExecutor;
        mShellTransitions = shellTransitions;
        mLauncherProxyService = launcherProxyService;
        mKeyguardUnlockAnimationController = keyguardUnlockAnimationController;
        mInWindowLauncherRepository = inWindowLauncherRepository;
    }

    @Override
    public void start() {
        mContext.getContentResolver().registerContentObserver(
                Settings.System.getUriFor(DOUBLE_TAP_SLEEP_GESTURE),
                false, mDoubleTapToSleepObserver);
        updateEnabledFromSetting();

        TaskStackChangeListeners.getInstance().registerTaskStackListener(
                new TaskStackChangeListener() {
                    @Override
                    public void onTaskStackChanged() {
                        refreshForegroundState();
                    }

                    @Override
                    public void onTaskMovedToFront(ActivityManager.RunningTaskInfo taskInfo) {
                        refreshForegroundState();
                    }
                });
        // Focus can move to a bubble or another window without any task stack change.
        mShellTransitions.setFocusTransitionListener(new FocusTransitionListener() {
            @Override
            public void onFocusedTaskChanged(ActivityManager.RunningTaskInfo taskInfo,
                    boolean isFocusedOnDisplay, boolean isFocusedGlobally) {
                if (isFocusedGlobally) refreshForegroundState();
            }

            @Override
            public void onFocusedDisplayChanged(int displayId) {
                refreshForegroundState();
            }
        }, mBackgroundExecutor);
        refreshForegroundState();

        mLauncherProxyService.addCallback(new LauncherProxyService.LauncherProxyListener() {
            @Override
            public void onConnectionChanged(boolean isConnected) {
                // The launcher process went away (or just came back): overview can't be open.
                if (!isConnected) setOverviewShown(false);
            }

            @Override
            public void onOverviewVisibilityChanged(boolean visible) {
                setOverviewShown(visible);
            }
        });

        mStatusBarStateController.addCallback(mStatusBarStateListener);

        mCommandQueue.addCallback(new CommandQueue.Callbacks() {
            @Override
            public void setImeWindowStatus(int displayId, int vis, int backDisposition,
                    boolean showImeSwitcher) {
                if (displayId != Display.DEFAULT_DISPLAY) return;
                final boolean visible = (vis & InputMethodService.IME_VISIBLE) != 0;
                mMainHandler.post(() -> {
                    if (visible == mImeVisible) return;
                    mImeVisible = visible;
                    Log.d(TAG, "IME visible=" + visible);
                    updateMonitoring();
                });
            }
        });
    }

    /**
     * Single place that decides whether a double tap may put the device to sleep: the Pixel
     * Launcher home screen has focus, with no overview, soft keyboard or expanded bubble on top
     * of it. The lockscreen, shade and QS panel have their own handlers on the same toggle and
     * are left alone.
     */
    private boolean canHandleGesture() {
        return getBlockedReason() == null;
    }

    private String getBlockedReason() {
        if (!mEnabled.get()) return "disabled";
        if (!mLauncherHomeForeground) return "not_home";
        if (mStatusBarStateController.isDozing()) return "dozing";
        if (mStatusBarStateController.getState() != StatusBarState.SHADE) {
            return "status_bar_state=" + mStatusBarStateController.getState();
        }
        if (mOverviewShown) return "overview";
        if (mImeVisible) return "ime";
        if (mBubbleExpanded) return "bubble";
        return null;
    }

    private void refreshForegroundState() {
        mBackgroundExecutor.execute(() -> {
            final boolean home = isLauncherHome(getFocusedTask());
            mMainHandler.post(() -> {
                mLauncherHomeForeground = home;
                // Overview lives inside the launcher; once something else is on top it is gone.
                if (!home) mOverviewShown = false;
                updateMonitoring();
            });
        });
    }

    /**
     * The globally focused root task. The latest running task is not enough: an expanded bubble
     * or another window can be above the launcher while it is still the latest home task.
     */
    private static TaskInfo getFocusedTask() {
        try {
            return ActivityTaskManager.getService().getFocusedRootTaskInfo();
        } catch (RemoteException e) {
            Log.w(TAG, "Failed to get focused task: " + e.getMessage());
            return null;
        }
    }

    private static boolean isLauncherHome(TaskInfo task) {
        return task != null
                && task.topActivity != null
                && LAUNCHER_PKG.equals(task.topActivity.getPackageName())
                && task.getActivityType() == WindowConfiguration.ACTIVITY_TYPE_HOME;
    }

    private void setOverviewShown(boolean shown) {
        mMainHandler.post(() -> {
            if (mOverviewShown == shown) return;
            mOverviewShown = shown;
            Log.d(TAG, "Overview shown=" + shown);
            updateMonitoring();
        });
    }

    /** Called when the bubble stack expands or collapses. */
    public void onBubbleExpandChanged(boolean expanded) {
        mMainHandler.post(() -> {
            if (mBubbleExpanded == expanded) return;
            mBubbleExpanded = expanded;
            Log.d(TAG, "Bubble expanded=" + expanded);
            updateMonitoring();
        });
    }

    private void updateEnabledFromSetting() {
        final boolean enabled = Settings.System.getInt(mContext.getContentResolver(),
                DOUBLE_TAP_SLEEP_GESTURE,
                mContext.getResources().getBoolean(
                        com.android.internal.R.bool.config_dt2sGestureEnabledByDefault)
                                ? 1 : 0) != 0;
        mMainHandler.post(() -> {
            if (mEnabled.getAndSet(enabled) == enabled) return;
            Log.d(TAG, "DT2S " + (enabled ? "enabled" : "disabled"));
            updateMonitoring();
        });
    }

    /** Registers the input monitor only while the gesture is allowed, and drops it otherwise. */
    private void updateMonitoring() {
        final String blockedReason = getBlockedReason();
        if (blockedReason == null) {
            mLastBlockedReason = null;
            startInputMonitoring();
        } else {
            if (mEnabled.get() && mLauncherHomeForeground
                    && !blockedReason.equals(mLastBlockedReason)) {
                Log.d(TAG, "Input monitoring blocked: " + blockedReason);
            }
            mLastBlockedReason = blockedReason;
            stopInputMonitoring();
        }
    }

    private GestureDetector createGestureDetector() {
        final GestureDetector detector = new GestureDetector(mContext,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onDoubleTapEvent(MotionEvent e) {
                        if (e.getActionMasked() != MotionEvent.ACTION_UP) return false;
                        if (!canHandleGesture()) return false;
                        if (e.getPointerCount() > 1) return false;
                        if (mFalsingManager.isFalseDoubleTap()) return false;

                        scheduleSleep();
                        return true;
                    }
                });
        detector.setIsLongpressEnabled(false);
        return detector;
    }

    private void startInputMonitoring() {
        if (mMonitoringActive) return;
        try {
            // Fresh detector so a tap from a previous session can't pair with a new one.
            mGestureDetector = createGestureDetector();
            mTrackingTouch = false;

            mInputMonitorCompat = new InputMonitorCompat(
                    MONITOR_NAME, Display.DEFAULT_DISPLAY);

            mInputEventReceiver = mInputMonitorCompat.getInputReceiver(
                    mMainHandler.getLooper(),
                    Choreographer.getInstance(),
                    this::onInputEvent);

            mMonitoringActive = true;
            registerWindowInfosListener();
            Log.d(TAG, "Input monitoring started");
        } catch (Exception e) {
            Log.e(TAG, "Failed to start input monitoring: " + e.getMessage());
            mInputMonitorCompat = null;
            mInputEventReceiver = null;
            mMonitoringActive = false;
        }
    }

    private void stopInputMonitoring() {
        if (!mMonitoringActive) return;
        cancelPendingSleep();
        unregisterWindowInfosListener();
        if (mInputEventReceiver != null) {
            mInputEventReceiver.dispose();
            mInputEventReceiver = null;
        }
        if (mInputMonitorCompat != null) {
            mInputMonitorCompat.dispose();
            mInputMonitorCompat = null;
        }
        mGestureDetector = null;
        mTrackingTouch = false;
        mMonitoringActive = false;
        Log.d(TAG, "Input monitoring stopped");
    }

    private void onInputEvent(InputEvent event) {
        if (!(event instanceof MotionEvent) || mGestureDetector == null) return;
        if (!canHandleGesture()) return;

        final MotionEvent me = (MotionEvent) event;
        final int action = me.getActionMasked();

        if (action == MotionEvent.ACTION_DOWN) {
            mTrackingTouch = me.getPointerCount() == 1 && isInAllowedRegion(me)
                    && isLauncherWindowAt(me);
            if (!mTrackingTouch) {
                // A tap on the search bar, widget area, dock or a window over the launcher must
                // not pair with another tap.
                mGestureDetector = createGestureDetector();
            }
        }
        if (!mTrackingTouch) return;

        if (me.getPointerCount() == 1) {
            mGestureDetector.onTouchEvent(me);
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            mTrackingTouch = false;
        }
    }

    private void registerWindowInfosListener() {
        try {
            mWindowInfosListener.addWindowInfosListener(mWindowInfosConsumer);
        } catch (Exception e) {
            Log.w(TAG, "Failed to register window infos listener: " + e.getMessage());
        }
    }

    private void unregisterWindowInfosListener() {
        mWindowInfosListener.removeWindowInfosListener(mWindowInfosConsumer);
        mWindowInfos = Collections.emptyList();
        mDisplayTransform = null;
    }

    private void onWindowInfosChanged(List<WindowInfo> windows, List<DisplayInfo> displays) {
        Matrix transform = null;
        for (DisplayInfo display : displays) {
            if (display.displayId == Display.DEFAULT_DISPLAY) {
                transform = display.transform;
                break;
            }
        }
        mDisplayTransform = transform;
        mWindowInfos = windows;
    }

    /**
     * Whether the topmost touchable window under the touch is the launcher's. The task checks
     * can't see overlay windows, such as Messenger chat heads, which sit above the launcher
     * without being a task. True when the window list isn't available.
     */
    private boolean isLauncherWindowAt(MotionEvent me) {
        final List<WindowInfo> windows = mWindowInfos;
        final Matrix displayTransform = mDisplayTransform;
        if (windows.isEmpty() || displayTransform == null) return true;

        // Window regions are in physical display space, touches in logical display space.
        final Matrix toPhysical = new Matrix();
        if (!displayTransform.invert(toPhysical)) return true;
        final float[] point = {me.getRawX(), me.getRawY()};
        toPhysical.mapPoints(point);
        final int x = Math.round(point[0]);
        final int y = Math.round(point[1]);

        // The list is ordered from the topmost window down. Trusted overlays are system windows
        // such as input monitors, which are not what the user is touching.
        for (WindowInfo window : windows) {
            if (window.displayId != Display.DEFAULT_DISPLAY) continue;
            if (!window.isVisible || !window.isTouchable || window.isTrustedOverlay) continue;
            if (!window.touchableRegion.contains(x, y)) continue;

            final boolean launcher = window.name.contains(LAUNCHER_PKG);
            if (!launcher) Log.d(TAG, "Touch is on " + window.name);
            return launcher;
        }
        return true;
    }

    private boolean isInAllowedRegion(MotionEvent me) {
        final DisplayMetrics dm = mContext.getResources().getDisplayMetrics();
        final float top = getTopExcludedPx(dm);
        final float bottom = dm.heightPixels - Math.min(BOTTOM_EXCLUDED_DP * dm.density,
                BOTTOM_EXCLUDED_MAX_FRACTION * dm.heightPixels);
        final float y = me.getRawY();
        return y > top && y < bottom;
    }

    /**
     * Bottom edge of the area at the top of the screen where taps are ignored. Uses the At a
     * Glance bounds the launcher reports, and falls back to a fixed band when there are none.
     */
    private float getTopExcludedPx(DisplayMetrics dm) {
        final Rect bounds = getLauncherSmartspaceBounds();
        if (bounds != null && !bounds.isEmpty()
                && bounds.bottom <= SMARTSPACE_MAX_BOTTOM_FRACTION * dm.heightPixels) {
            return bounds.bottom + SMARTSPACE_MARGIN_DP * dm.density;
        }
        return Math.min(TOP_EXCLUDED_DP * dm.density,
                TOP_EXCLUDED_MAX_FRACTION * dm.heightPixels);
    }

    /** The launcher's At a Glance bounds on screen, or null if it isn't reporting any. */
    private Rect getLauncherSmartspaceBounds() {
        try {
            final SmartspaceState state = KeyguardWmStateRefactor.isEnabled()
                    ? mInWindowLauncherRepository.get().getLauncherSmartspaceState().getValue()
                    : mKeyguardUnlockAnimationController.get().getLauncherSmartspaceState();
            if (state == null || !state.getVisibleOnScreen()) return null;
            return state.getBoundsOnScreen();
        } catch (Exception e) {
            Log.w(TAG, "Failed to read launcher smartspace state: " + e.getMessage());
            return null;
        }
    }

    private void scheduleSleep() {
        mMainHandler.removeCallbacks(mSleepRunnable);
        mMainHandler.postDelayed(mSleepRunnable, SLEEP_DELAY_MS);
    }

    private void cancelPendingSleep() {
        if (!mMainHandler.hasCallbacks(mSleepRunnable)) return;
        mMainHandler.removeCallbacks(mSleepRunnable);
        Log.d(TAG, "Pending sleep cancelled");
    }

    private void triggerSleep() {
        Log.d(TAG, "DT2S: goToSleep");
        try {
            mPowerManager.goToSleep(SystemClock.uptimeMillis());
        } catch (SecurityException e) {
            Log.e(TAG, "goToSleep denied — check DEVICE_POWER in privapp-permissions: "
                    + e.getMessage());
        }
    }

    @Override
    public void dump(PrintWriter pw, String[] args) {
        pw.println("enabled=" + mEnabled.get());
        pw.println("launcherHomeForeground=" + mLauncherHomeForeground);
        pw.println("dozing=" + mStatusBarStateController.isDozing());
        pw.println("statusBarState=" + mStatusBarStateController.getState());
        pw.println("overviewShown=" + mOverviewShown);
        pw.println("imeVisible=" + mImeVisible);
        pw.println("bubbleExpanded=" + mBubbleExpanded);
        pw.println("monitoringActive=" + mMonitoringActive);
        pw.println("blockedReason=" + getBlockedReason());
    }
}
