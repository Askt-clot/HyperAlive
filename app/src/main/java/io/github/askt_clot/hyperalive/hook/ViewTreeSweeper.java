package io.github.askt_clot.hyperalive.hook;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.widget.TextView;

import io.github.askt_clot.hyperalive.ClockSettings;
import io.github.askt_clot.hyperalive.FlymeClockView;
import io.github.askt_clot.hyperalive.SceneWidgetView;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.DoubleUnaryOperator;

/** Clock ownership is exclusive. Native AOD takes over only after its first visible draw. */
public final class ViewTreeSweeper {
    private static final String TAG_LOCK = "qihang_flyme_clock_lock";
    private static final String TAG_AOD = "qihang_flyme_clock_aod";
    private static final String TAG_BRIDGE = "qihang_flyme_clock_bridge";
    private static final long WAKE_NOTIFICATION_LAYOUT_MS = 120L;
    private static final long WAKE_MAX_FRAME_ADVANCE_MS = 16L;
    private static final long WIDGET_WAKE_FADE_OUT_MS = 140L;
    private static final long WIDGET_WAKE_FADE_IN_MS = 160L;
    private static final WeakHashMap<View, RootState> ROOTS = new WeakHashMap<>();
    private static final WeakHashMap<View, Float> LOCK_NOTIFICATION_TOPS = new WeakHashMap<>();
    private static Runnable sSweep;
    private static boolean sApplying;

    private static final class Saved {
        float transitionAlpha;
        Saved(View v) { transitionAlpha = v.getTransitionAlpha(); }
    }
    private static final class RootState {
        final ArrayList<WeakReference<View>> lockNodes = new ArrayList<>();
        final ArrayList<WeakReference<View>> aodNodes = new ArrayList<>();
        final ArrayList<WeakReference<View>> aodHosts = new ArrayList<>();
        final ArrayList<WeakReference<View>> aodNotifications = new ArrayList<>();
        final ArrayList<WeakReference<View>> aodIconRows = new ArrayList<>();
        final ArrayList<WeakReference<View>> aodFocusRows = new ArrayList<>();
        final AodNotificationPlacement aodNotificationPlacement = new AodNotificationPlacement();
        final ArrayList<WeakReference<View>> aodSuppression = new ArrayList<>();
        final ClockNotificationAvoidance placement = new ClockNotificationAvoidance();
        final RectF clockBounds = new RectF();
        final RectF infoBounds = new RectF();
        final Rect faceBounds = new Rect();
        WeakReference<View> keyguardFaceView;
        boolean aodRescanPending;
        FlymeClockView placedClock;
        FlymeClockView aodHandoffClock;
        float aodHandoffTop = Float.NaN;
        float aodHandoffScale = 1f;
        float wakeAodTop = Float.NaN;
        float wakeFromTop;
        float wakeFromScale;
        long wakeEnteredAt;
        long wakeMotionFrameAt;
        long wakeMotionElapsed;
        float handoffTravelDp;
        boolean wakeCappedByNotification;
        float lastLockClockTop = Float.NaN;
        float lastLockClockScale = 1f;
        long aodEnteredAt = -1L;
        long aodClockFrameAt;
        long aodClockElapsed;
        long nativeFadeAt = -1L;
        long nativeFadeEpoch;
        long nativeFadeDelay;
        long nativeFadeDuration;
        DoubleUnaryOperator nativeFadeCurve;
        boolean desktopEntrance;
        float departingClockTop = Float.NaN;
        float departingClockScale = 1f;
        float aodContentOffset;
        FlymeClockView aodEntranceClock;
        boolean placementActive;
        int widgetCoverage;
        int hostScanBudget = 8;
        final WeakHashMap<View, Saved> hidden = new WeakHashMap<>();
        WeakReference<View> drawnAod;
        long drawnSleepAt;
        long nativeRevealCycle;
        long nativeRevealUntil;
        boolean nativeRevealActive;
        boolean nativeDiagnosticLogged;
        final ArrayList<WeakReference<View>> nativeDigits = new ArrayList<>();
        final ArrayList<WeakReference<TextView>> nativeClockTexts = new ArrayList<>();
        final ArrayList<WeakReference<TextView>> nativeMagazineHours = new ArrayList<>();
        final ArrayList<WeakReference<TextView>> nativeMagazineMinutes = new ArrayList<>();
        FlymeClockView lockClock;
        FlymeClockView aodClock;
        FlymeClockView bridgeClock;
        SceneWidgetView widgets;
        SceneWidgetView aodWidgets;
        SceneWidgetView lockWidgets;
        long widgetWakeAt = -1L;
        float widgetWakeAlpha;
        WeakReference<View> lockWidgetHost;
        WeakReference<View> aodWidgetHost;
        boolean customAod;
        boolean customLock;
        boolean lockClockHidden;
        boolean aodClockHidden;
        boolean nativeKeyguard;
        ClockSettings.Config aodConfig;
        ClockSettings.Config lockConfig;
        String lastPolicy;
        long bridgeSleepEpoch;
        boolean bridgeSleepPending;
        boolean bridgeLockPending;
        boolean lastSleeping;
        boolean lastLockScene;
        boolean transitionInitialized;
        int lastBridgeMode = -1;
        ViewTreeObserver.OnPreDrawListener preDrawListener;
        boolean preDrawRegistered;
    }

    private ViewTreeSweeper() {}

    /** Sleep properties cover the power event; display state covers wake/sleep callback gaps. */
    public static boolean isClockSleeping(Context ctx) {
        if (StateCoordinator.isSleepingActive()) return true;
        long wake = StateCoordinator.propGetLong(StateCoordinator.PROP_WAKE_AT, 0);
        if (wake > 0 && SystemClock.uptimeMillis() - wake < 1200L) return false;
        return StateCoordinator.isDozeLike(ctx);
    }

    private static boolean isLockScene(Context ctx) {
        if (isClockSleeping(ctx)) return false;
        String state = StateCoordinator.sStateName;
        if ("KEYGUARD".equals(state)) return true;
        if (state != null && !("AOD".equals(state) || "PULSING".equals(state))) return false;
        try {
            android.app.KeyguardManager km = (android.app.KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked();
        } catch (Throwable ignored) { return false; }
    }

    /** 当 HyperAlive 未占用系统壁纸时清理已注入的自定义时钟与隐藏状态，确保原生时钟与树不受任何干扰。 */
    public static void clearWhenNotOwned(View root) {
        stopSweep();
        AodHostBackgroundTracker.restoreAll("not_owned");
        NativeClockHandoff.clear(root == null ? null : root.getRootView());
        if (root == null) return;
        RootState s = ROOTS.get(root.getRootView());
        if (s == null) return;
        if (sApplying) return;
        sApplying = true;
        try {
            updateClock(s.aodClock, false, 0);
            updateClock(s.lockClock, false, 1);
            updateBridgeClock(s, s.bridgeClock, false, 0);
            clearSceneWidgets(s);
            s.aodNotificationPlacement.restore();
            clearAodEntrance(s);
            resetNotificationPlacement(s);
            if (!s.hidden.isEmpty()) {
                for (View node : new ArrayList<>(s.hidden.keySet())) {
                    if (isNativeLockContainer(node)) {
                        restoreResidualLockAlpha(s, node);
                    } else {
                        setHidden(s, node, false);
                    }
                    if (node != null) invalidateClockDigits(node);
                }
            }
            s.aodClockHidden = false;
            s.lockClockHidden = false;
            s.bridgeSleepPending = false;
            s.bridgeLockPending = false;
            s.nativeRevealActive = false;
            s.lastPolicy = "";
        } finally {
            sApplying = false;
        }
    }

    public static void sweep(final View root) {
        if (root == null) return;
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            StateCoordinator.mainHandler().post(new Runnable() { public void run() { sweep(root); } });
            return;
        }
        final View top = root.getRootView();
        AodHostBackgroundTracker.restoreForOtherRoots(top);
        Context ctx = top.getContext();
        StateCoordinator.ensureClockReceiver(ctx);
        if (!StateCoordinator.isLockWallpaperActiveFast()) {
            if (!StateCoordinator.shouldDeferNotOwnedCleanupNow(ctx)) {
                clearWhenNotOwned(top);
            }
            return;
        }
        RootState state = ensureRootState(top);
        ClockSettings.Config aodConfig = ClockSettings.get(ctx, 0);
        ClockSettings.Config lockConfig = ClockSettings.get(ctx, 1);
        boolean configChanged = state.aodConfig == null || !state.aodConfig.isSameStyle(aodConfig)
                || state.lockConfig == null || !state.lockConfig.isSameStyle(lockConfig);
        state.aodConfig = aodConfig.copy();
        state.lockConfig = lockConfig.copy();
        state.customAod = aodConfig.enabled;
        state.customLock = lockConfig.enabled;
        if (configChanged) state.transitionInitialized = false;
        boolean revealNative = isClockSleeping(ctx) && StateCoordinator.isAodEnabled(ctx)
                && !StateCoordinator.isFullScreenAod(ctx) && !state.customAod;
        if (revealNative && !state.nativeRevealActive) {
            state.nativeRevealCycle = SystemClock.uptimeMillis();
            state.nativeRevealUntil = state.nativeRevealCycle + 2500L;
            state.nativeDiagnosticLogged = false;
        }
        state.nativeRevealActive = revealNative;
        state.lockNodes.clear();
        state.aodNodes.clear();
        state.aodHosts.clear();
        state.aodNotifications.clear();
        state.aodIconRows.clear();
        state.aodFocusRows.clear();
        state.keyguardFaceView = null;
        state.hostScanBudget = 8;
        state.nativeDigits.clear();
        state.nativeClockTexts.clear();
        state.nativeMagazineHours.clear();
        state.nativeMagazineMinutes.clear();
        collect(top, state, false, false, StateCoordinator.isAodEnabled(ctx));
        View aod = findHost(top, true);
        View lock = findHost(top, false);
        updateAodSuppression(top, state);
        state.lockWidgetHost = lockConfig.widgets != 0 && lock != null ? new WeakReference<>(lock) : null;
        state.aodWidgetHost = aodConfig.widgets != 0 && aod != null ? new WeakReference<>(aod) : null;
        boolean aodClockChanged = false;
        if (state.customAod && aod instanceof ViewGroup) {
            // The dynamically loaded AOD host can read stale MIUI AOD preferences.
            // Use the same settings context as the clock ownership policy.
            FlymeClockView next = ensure((ViewGroup) aod, ctx, TAG_AOD, 0);
            aodClockChanged = state.aodClock != next;
            if (aodClockChanged && state.aodClock != null) state.aodClock.setVisibility(View.GONE);
            state.aodClock = next;
        }
        if (state.customLock && lock instanceof ViewGroup) {
            FlymeClockView next = ensure((ViewGroup) lock, lock.getContext(), TAG_LOCK, 1);
            if (state.lockClock != null && state.lockClock != next) state.lockClock.setVisibility(View.GONE);
            state.lockClock = next;
        }
        if ((state.customAod || state.customLock) && top instanceof ViewGroup) {
            state.bridgeClock = ensureBridge((ViewGroup) top, ctx);
        }
        // A reused AOD view may have been detached when the settings broadcast arrived.
        if ((configChanged || aodClockChanged) && state.aodClock != null) state.aodClock.reloadConfig();
        if (configChanged && state.lockClock != null) state.lockClock.reloadConfig();
        if (configChanged && state.bridgeClock != null) state.bridgeClock.reloadConfig();
        applyPolicy(top, state);
    }

    private static void collect(View v, RootState state, boolean inAod, boolean inLock, boolean aodEnabled) {
        if (v instanceof SceneWidgetView) return;
        if (v instanceof FlymeClockView) {
            // Remove overlays from old releases; only explicitly owned hosts remain.
            Object tag = v.getTag();
            if ((!TAG_AOD.equals(tag) && !TAG_LOCK.equals(tag) && !TAG_BRIDGE.equals(tag))
                    || (TAG_AOD.equals(tag) && v != state.aodClock)
                    || (TAG_LOCK.equals(tag) && v != state.lockClock)
                    || (TAG_BRIDGE.equals(tag) && v != state.bridgeClock)) v.setVisibility(View.GONE);
            return;
        }
        String id = StateCoordinator.idNameOf(v);
        String cls = v.getClass().getSimpleName();
        if ("TimeView".equals(cls)) {
            // MIUI dynamically loads AOD code into SystemUI with its own loader.
            // Package callbacks alone do not necessarily see this copy of TimeView.
            SystemUiHook.installClockDrawGate(v.getClass().getClassLoader());
        }
        boolean aodRoot = "AODView".equals(cls) || "AodView".equals(cls) || "aod_root_view".equals(id);
        inAod |= aodRoot;
        if (!inAod && "miui_keyguard_face_unlock_view_keygurd".equals(id)) {
            state.keyguardFaceView = new WeakReference<>(v);
        }
        if (inAod && ("fn_container".equals(id) || "icons".equals(id) || "icons_container".equals(id))) {
            state.aodNotifications.add(new WeakReference<>(v));
            if ("fn_container".equals(id)) {
                state.aodFocusRows.add(new WeakReference<>(v));
            } else {
                View row = "icons".equals(id) ? v : StateCoordinator.findByIdName(v, "icons");
                state.aodIconRows.add(new WeakReference<>(row == null ? v : row));
            }
            return;
        }
        if ("AODView".equals(cls) || "AodContainerView".equals(cls) || cls.contains("LinkageStyleClockView")) {
            AodHook.ensureNativeAodVisible(v, state.nativeRevealActive, state.nativeRevealCycle);
        }
        if (inAod && "TimeView".equals(cls)) state.nativeDigits.add(new WeakReference<>(v));
        if (inAod && !inLock && isNativeClockTextView(v, id)) {
            state.nativeClockTexts.add(new WeakReference<>((TextView) v));
        }
        if (inAod && !inLock && v instanceof TextView) {
            if ("current_time_hour_style1".equals(id)) {
                state.nativeMagazineHours.add(new WeakReference<>((TextView) v));
            } else if ("current_time_minute".equals(id)) {
                state.nativeMagazineMinutes.add(new WeakReference<>((TextView) v));
            }
        }
        if (AodHostBackgroundTracker.isHostViewDescriptor(v)) {
            addWeakUniqueHost(state.aodHosts, v);
        }
        boolean shell = "miui_keyguard_clock_container".equals(id)
                || "miui_keyguard_foreground_clock_container".equals(id)
                || "KeyguardClockContainer".equals(cls) || "KeyguardClockView".equals(cls);
        if (shell && !inAod) { state.lockNodes.add(new WeakReference<>(v)); inLock = true; }
        // Never hide keyguard_panel_view, AODView, or clock_animation_container: they host shared content.
        if (inAod && !inLock && !aodRoot && isAodClock(cls, id)) state.aodNodes.add(new WeakReference<>(v));
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collect(g.getChildAt(i), state, inAod, inLock, aodEnabled);
        }
    }

    private static void applyPolicy(View root, RootState s) {
        if (sApplying) return;
        Context checkCtx = root != null ? root.getContext() : null;
        if (!StateCoordinator.isLockWallpaperActiveFast()) {
            if (!StateCoordinator.shouldDeferNotOwnedCleanupNow(checkCtx)) {
                clearWhenNotOwned(root);
            }
            return;
        }
        sApplying = true;
        try {
            Context ctx = root.getContext();
            boolean sleeping = isClockSleeping(ctx);
            boolean aodOn = StateCoordinator.isAodEnabled(ctx);
            boolean fullAod = StateCoordinator.isFullScreenAod(ctx);
            boolean lockScene = isLockScene(ctx);
            boolean useCustomAod = aodOn && !fullAod && s.customAod;
            boolean suppressHostBg = AodHostBackgroundTracker.shouldSuppressAodHostBg(
                    true, aodOn, fullAod, sleeping);
            if (suppressHostBg
                    && !AodHostBackgroundTracker.hasTrackedHostForRoot(root)
                    && s.hostScanBudget > 0) {
                s.hostScanBudget--;
                pruneDeadHostRefs(s.aodHosts);
                collectAodHostCandidates(root, s.aodHosts);
            }
            AodHostBackgroundTracker.reconcileCachedHosts(
                    root, s.aodHosts, suppressHostBg, "predraw", true, aodOn, fullAod, sleeping);

            long sleepEpoch = StateCoordinator.propGetLong(StateCoordinator.PROP_SLEEP_AT, 0);
            boolean enteringSleep = sleeping && (!s.transitionInitialized || !s.lastSleeping
                    || s.bridgeSleepEpoch != sleepEpoch);
            boolean enteringLock = !sleeping && lockScene && (!s.transitionInitialized || !s.lastLockScene || s.lastSleeping);
            if (enteringLock && s.lastSleeping && aodOn && !fullAod
                    && (s.aodWidgets != null && s.aodWidgets.getVisibility() == View.VISIBLE
                    || s.lockConfig != null && s.lockConfig.widgets != 0)) {
                s.widgetWakeAt = SystemClock.uptimeMillis();
                s.widgetWakeAlpha = s.aodWidgets != null && s.aodWidgets.getVisibility() == View.VISIBLE
                        ? s.aodWidgets.getTransitionAlpha() : 0f;
            }

            if (sleeping) {
                if (enteringSleep) {
                    if (useCustomAod && s.transitionInitialized && !s.lastSleeping) {
                        s.aodEnteredAt = SystemClock.uptimeMillis();
                        s.aodClockFrameAt = s.aodEnteredAt;
                        s.aodClockElapsed = 0L;
                        s.desktopEntrance = !s.lastLockScene;
                        if (s.lastLockScene && s.placedClock != null && s.placedClock == s.bridgeClock) {
                            s.departingClockTop = s.lastLockClockTop;
                            s.departingClockScale = s.lastLockClockScale;
                        }
                    }
                    s.bridgeSleepEpoch = sleepEpoch;
                    s.bridgeSleepPending = useCustomAod || (s.customLock && aodOn && !fullAod);
                    s.bridgeLockPending = false;
                }
                if (!useCustomAod && (!s.customLock || !aodOn || fullAod)) {
                    s.bridgeSleepPending = false;
                }
            } else {
                s.bridgeSleepPending = false;
                if (enteringLock) {
                    s.bridgeLockPending = s.customLock;
                } else if (!lockScene) {
                    s.bridgeLockPending = false;
                }
                if (!s.customLock) {
                    s.bridgeLockPending = false;
                }
            }
            s.lastSleeping = sleeping;
            s.lastLockScene = lockScene;
            s.transitionInitialized = true;

            boolean showAod = sleeping && useCustomAod;
            boolean showLock = !sleeping && lockScene && s.customLock;
            if (!showAod) clearAodEntrance(s);
            // Keep both custom scenes on the same root overlay. Their SystemUI hosts
            // can translate during the handoff even when both clock layouts are aligned.
            boolean sharedClock = useCustomAod && s.customLock && s.bridgeClock != null;

            updateClock(s.aodClock, showAod && !sharedClock, 0);
            updateClock(s.lockClock, showLock && !sharedClock, 1);

            boolean showBridge;
            int bridgeMode;
            if (sharedClock) {
                s.bridgeSleepPending = false;
                s.bridgeLockPending = false;
                showBridge = showAod || showLock;
                bridgeMode = showLock ? 1 : 0;
            } else if (sleeping) {
                if (useCustomAod && visibleContent(s.aodClock)) s.bridgeSleepPending = false;
                showBridge = s.bridgeSleepPending;
                bridgeMode = showBridge && !useCustomAod ? 1 : 0;
            } else {
                if (visibleContent(s.lockClock)) s.bridgeLockPending = false;
                showBridge = lockScene && s.bridgeLockPending;
                bridgeMode = showBridge ? 1 : 0;
            }

            if (showBridge && s.bridgeClock == null && root instanceof ViewGroup) {
                s.bridgeClock = ensureBridge((ViewGroup) root, ctx);
            }

            updateBridgeClock(s, s.bridgeClock, showBridge, bridgeMode);
            updateSceneWidgets(root, s, sleeping, aodOn && !fullAod, lockScene);

            FlymeClockView visibleClock = sharedClock ? s.bridgeClock : showAod ? s.aodClock : s.lockClock;
            boolean customReady = (showAod || showLock) && visibleContent(visibleClock);
            if (!sleeping && StateCoordinator.isLinkageAnimating()) {
                StateCoordinator.onLinkageAnimFinished("awake_policy");
            }
            // The AOD tree can still be visible during wake. Keep its native clock and date
            // hidden while SystemUI dismisses it, and restore them when native AOD is selected.
            if (StateCoordinator.isLinkageAnimating()) {
                s.drawnAod = null;
                s.drawnSleepAt = 0;
            }
            boolean hideNativeAod = useCustomAod
                    || (sleeping && !s.customAod && StateCoordinator.isLinkageAnimating());
            boolean redrawAod = !hideNativeAod && s.aodClockHidden;
            s.aodClockHidden = hideNativeAod;
            for (WeakReference<View> ref : s.aodSuppression) {
                setHidden(s, ref.get(), hideNativeAod);
            }
            FlymeClockView placedClock = showBridge ? s.bridgeClock : showAod ? s.aodClock : showLock ? s.lockClock : null;
            updateLockNotificationPlacement(root, s, placedClock, showLock, showAod);
            if (showAod) {
                updateAodEntrance(root, s, placedClock, sleepEpoch);
                if (placedClock != null && placedClock.baseContentBoundsIn(root, s.clockBounds, s.infoBounds)) {
                    s.aodHandoffClock = placedClock;
                    s.aodHandoffTop = s.clockBounds.top + s.aodContentOffset;
                    s.aodHandoffScale = placedClock.getScaleY();
                }
            }
            updateAodNotificationPlacement(root, s, showAod ? placedClock : null, sleeping, aodOn && !fullAod);
            if (redrawAod) {
                for (WeakReference<View> ref : s.nativeDigits) {
                    View digit = ref.get();
                    if (digit != null) digit.invalidate();
                }
                HookUtils.log("Redraw AOD clock digits triggered on linkage exit");
            }
            if (s.nativeRevealActive && sleeping && !s.customAod && !StateCoordinator.isLinkageAnimating()
                    && SystemClock.uptimeMillis() < s.nativeRevealUntil) {
                if (!s.nativeDiagnosticLogged && !s.nativeDigits.isEmpty()) {
                    s.nativeDiagnosticLogged = true;
                    logNativeChain(s.nativeDigits.get(0).get());
                }
                for (WeakReference<View> ref : s.nativeDigits) revealNativeDigits(ref.get());
            }
            boolean nativeReady = sleeping && nativeAodReady(s);
            if (sleeping && !useCustomAod && s.bridgeSleepPending) {
                boolean nativeTargetReady;
                if (!s.nativeDigits.isEmpty()) {
                    nativeTargetReady = nativeReady;
                } else if (!s.nativeClockTexts.isEmpty()) {
                    nativeTargetReady = nativeClockTextReady(s);
                } else {
                    nativeTargetReady = aodHostActive(root) && !StateCoordinator.isLinkageAnimating();
                }
                if (nativeTargetReady) {
                    s.bridgeSleepPending = false;
                    if (showBridge) {
                        showBridge = false;
                        updateBridgeClock(s, s.bridgeClock, false, bridgeMode);
                    }
                }
            }
            boolean wakingFromCustomAod = StateCoordinator.sScrimMode == 0 && s.customAod && aodOn && !fullAod;
            boolean hideLock = sleeping
                    ? (!aodOn || (!fullAod && (useCustomAod || s.customLock || (nativeReady && !StateCoordinator.isLinkageAnimating()))))
                    : hideNativeLockWhileAwake(s, lockScene, wakingFromCustomAod);
            boolean nativeKeyguard = !sleeping && "KEYGUARD".equals(StateCoordinator.sStateName) && !showLock;
            boolean redrawLock = !hideLock && (s.lockClockHidden || (nativeKeyguard && !s.nativeKeyguard));
            s.lockClockHidden = hideLock;
            s.nativeKeyguard = nativeKeyguard;
            for (WeakReference<View> ref : s.lockNodes) {
                View node = ref.get();
                setHidden(s, node, hideLock);
                if (nativeKeyguard && !hideLock && isNativeLockContainer(node)) {
                    restoreResidualLockAlpha(s, node);
                }
                if (redrawLock && node != null) invalidateClockDigits(node);
            }
            if (sleeping && aodOn && !fullAod && !s.customAod && !s.customLock && !hideLock) {
                NativeClockHandoff.align(root, s.nativeMagazineHours, s.nativeMagazineMinutes);
            } else {
                NativeClockHandoff.clear(root);
            }
            String policy = "sleep=" + sleeping + " lockScene=" + lockScene
                    + " customAod=" + s.customAod + " customLock=" + s.customLock
                    + " nativeAodReady=" + nativeReady + " customReady=" + customReady
                    + " aodOverlay=" + showAod + " lockOverlay=" + showLock
                    + " bridge=" + showBridge + "(m" + bridgeMode + ",p=" + (sleeping ? s.bridgeSleepPending : s.bridgeLockPending) + ") hideNativeLock=" + hideLock;
            if (!policy.equals(s.lastPolicy)) {
                s.lastPolicy = policy;
                HookUtils.log("Clock policy: " + policy);
            }
            if (!sleeping) { s.drawnAod = null; s.drawnSleepAt = 0; }
        } finally { sApplying = false; }
    }

    private static boolean isNativeLockContainer(View v) {
        if (v == null) return false;
        String id = StateCoordinator.idNameOf(v);
        return "miui_keyguard_clock_container".equals(id)
                || "miui_keyguard_foreground_clock_container".equals(id);
    }

    private static void restoreResidualLockAlpha(RootState s, View node) {
        if (node == null) return;
        Saved saved = s.hidden.get(node);
        if (saved == null) return;
        float current = node.getTransitionAlpha();
        if (current <= 0.01f) {
            node.setTransitionAlpha(1.0f);
            node.invalidate();
            invalidateClockDigits(node);
            String id = StateCoordinator.idNameOf(node);
            HookUtils.log("Restored native lock container transitionAlpha: container=" + id
                    + " old=" + current + " saved=" + saved.transitionAlpha + " state=" + StateCoordinator.sStateName);
        }
        s.hidden.remove(node);
    }

    private static void setHidden(RootState s, View v, boolean hide) {
        if (v == null) return;
        if (hide) {
            float current = v.getTransitionAlpha();
            Saved saved = s.hidden.get(v);
            if (saved == null) {
                saved = new Saved(v);
                s.hidden.put(v, saved);
            } else if (current > 0.01f && isNativeLockContainer(v)) {
                saved.transitionAlpha = current;
            }
            // A separate multiplicative property avoids overriding the system's alpha/visibility
            // animation, including the split minute container synchronized by setVisibility().
            if (current != 0f) v.setTransitionAlpha(0f);
        } else {
            Saved saved = s.hidden.get(v);
            if (saved == null) return;
            if (isNativeLockContainer(v)) {
                float current = v.getTransitionAlpha();
                if (current > 0.01f) {
                    s.hidden.remove(v);
                } else if (saved.transitionAlpha > 0.01f) {
                    v.setTransitionAlpha(saved.transitionAlpha);
                    v.invalidate();
                    s.hidden.remove(v);
                }
                // When saved == 0 and current == 0: keep saved in s.hidden until true nativeKeyguard.
            } else {
                s.hidden.remove(v);
                v.setTransitionAlpha(saved.transitionAlpha);
                v.invalidate();
            }
        }
    }

    private static void invalidateClockDigits(View clock) {
        // A TimeView skipped by the draw gate can keep an empty cached display list
        // even after its parent becomes visible again.
        if ("TimeView".equals(clock.getClass().getSimpleName())) {
            clock.invalidate();
        } else if (clock instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) clock;
            for (int i = 0; i < group.getChildCount(); i++) invalidateClockDigits(group.getChildAt(i));
        }
    }

    private static void updateClock(FlymeClockView clock, boolean visible, int mode) {
        if (clock == null) return;
        int visibility = visible ? View.VISIBLE : View.GONE;
        if (clock.getVisibility() != visibility) clock.setVisibility(visibility);
        if (visible) {
            clock.setClockMode(mode, false);
            clock.setAlpha(1f);
            clock.bringToFront();
        }
    }

    private static boolean aodHostLaidOut(View host) {
        return host != null && host.isAttachedToWindow() && host.isShown() && host.getHeight() > 0;
    }

    private static void updateSceneWidgets(View root, RootState state, boolean sleeping,
                                           boolean aodAllowed, boolean lockScene) {
        ClockSettings.Config config = null;
        if (sleeping && aodAllowed && state.aodConfig != null && state.aodConfig.widgets != 0
                && state.aodWidgetHost != null && aodHostLaidOut(state.aodWidgetHost.get())) {
            config = state.aodConfig;
        } else if (!sleeping && lockScene && state.lockConfig != null && state.lockConfig.widgets != 0
                && state.lockWidgetHost != null && visibleContent(state.lockWidgetHost.get())) {
            config = state.lockConfig;
        }
        Display display = root.getDisplay();
        if (display == null || display.getDisplayId() != Display.DEFAULT_DISPLAY) config = null;
        SceneWidgetView row = sleeping ? state.aodWidgets : state.lockWidgets;
        if (config != null && row == null && root instanceof ViewGroup) {
            row = attachSceneWidgets((ViewGroup) root);
            if (sleeping) state.aodWidgets = row;
            else state.lockWidgets = row;
        }
        state.widgets = config == null ? null : row;
        if (config != null && row != null) {
            row.show(sleeping, config.widgets, config.enabled, config.offsetY);
        } else {
            hideSceneWidgets(row, sleeping);
        }
        if (sleeping) {
            hideSceneWidgets(state.lockWidgets, false);
            if (state.widgetWakeAt >= 0L && row != null) row.setSceneAlpha(1f);
            state.widgetWakeAt = -1L;
            return;
        }
        if (!lockScene || !aodAllowed || state.widgetWakeAt < 0L) {
            hideSceneWidgets(state.aodWidgets, true);
            if (row != null) row.setSceneAlpha(1f);
            state.widgetWakeAt = -1L;
            return;
        }

        long elapsed = SystemClock.uptimeMillis() - state.widgetWakeAt;
        long fadeOut = state.widgetWakeAlpha > 0f ? WIDGET_WAKE_FADE_OUT_MS : 0L;
        if (elapsed < fadeOut) {
            float alpha = 1f - (float) elapsed / fadeOut;
            state.aodWidgets.setSceneAlpha(state.widgetWakeAlpha * alpha);
        } else {
            hideSceneWidgets(state.aodWidgets, true);
        }
        if (state.widgets != null) {
            float alpha = Math.max(0f, Math.min(1f, (float) (elapsed - fadeOut) / WIDGET_WAKE_FADE_IN_MS));
            row.setSceneAlpha(alpha);
        }
        if (elapsed < fadeOut + WIDGET_WAKE_FADE_IN_MS) root.postInvalidateOnAnimation();
        else state.widgetWakeAt = -1L;
    }

    private static SceneWidgetView attachSceneWidgets(ViewGroup root) {
        try {
            SceneWidgetView row = new SceneWidgetView(root.getContext(), false);
            row.setId(View.generateViewId());
            root.addView(row, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            return row;
        } catch (RuntimeException error) {
            HookUtils.log("Cannot attach scene widgets", error);
            return null;
        }
    }

    private static void hideSceneWidgets(SceneWidgetView row, boolean aod) {
        if (row == null) return;
        row.show(aod, 0, false, 0);
        row.setSceneAlpha(1f);
        row.setNotificationPlacement(0f, Float.POSITIVE_INFINITY);
    }

    private static void clearSceneWidgets(RootState state) {
        hideSceneWidgets(state.aodWidgets, true);
        hideSceneWidgets(state.lockWidgets, false);
        state.widgets = null;
        state.widgetWakeAt = -1L;
    }

    static void onLockNotificationTop(View clock, float top) {
        Display display = clock.getDisplay();
        if (Looper.myLooper() != Looper.getMainLooper() || display == null
                || display.getDisplayId() != Display.DEFAULT_DISPLAY) return;
        View root = clock.getRootView();
        float previous = LOCK_NOTIFICATION_TOPS.getOrDefault(root, Float.POSITIVE_INFINITY);
        float next = Float.isFinite(top) && top > 0f ? top : Float.POSITIVE_INFINITY;
        if (previous == next) return;
        if (Float.isFinite(next)) LOCK_NOTIFICATION_TOPS.put(root, next);
        else LOCK_NOTIFICATION_TOPS.remove(root);
        RootState state = ROOTS.get(root);
        if (state != null && (state.customLock || state.lockConfig != null && state.lockConfig.widgets != 0)) {
            root.postInvalidateOnAnimation();
        }
    }

    static void onNativeAodFade(View container, long delay, long duration, DoubleUnaryOperator curve) {
        if (Looper.myLooper() != Looper.getMainLooper() || duration <= 0L || duration > 1500L) return;
        View root = container.getRootView();
        RootState state = ROOTS.get(root);
        if (state == null || !state.customAod) return;
        state.nativeFadeAt = SystemClock.uptimeMillis();
        state.nativeFadeEpoch = StateCoordinator.propGetLong(StateCoordinator.PROP_SLEEP_AT, 0);
        state.nativeFadeDelay = delay;
        state.nativeFadeDuration = duration;
        state.nativeFadeCurve = curve;
        root.postInvalidateOnAnimation();
    }

    static void onAodNotificationLayout(View host) {
        View root = host.getRootView();
        RootState state = ROOTS.get(root);
        if (state == null || state.aodRescanPending) return;
        if (!state.customAod && (state.aodConfig == null || state.aodConfig.widgets == 0)) return;
        state.aodRescanPending = true;
        root.postOnAnimation(() -> {
            state.aodRescanPending = false;
            if (root.isAttachedToWindow()) sweep(root);
        });
    }

    /** Leave the native notification subtrees attached to their AOD layout and animation. */
    private static void updateAodSuppression(View root, RootState state) {
        Set<View> notifications = new LinkedHashSet<>();
        Set<View> parents = new LinkedHashSet<>();
        for (WeakReference<View> ref : state.aodNotifications) {
            View node = ref.get();
            if (node == null) continue;
            notifications.add(node);
            for (ViewParent parent = node.getParent(); parent instanceof View && parent != root;
                    parent = parent.getParent()) {
                parents.add((View) parent);
            }
        }
        Set<View> toHide = new LinkedHashSet<>();
        for (WeakReference<View> ref : state.aodNodes) {
            collectAodSuppression(ref.get(), notifications, parents, toHide);
        }
        for (WeakReference<View> ref : state.aodSuppression) {
            View previous = ref.get();
            if (previous != null && !toHide.contains(previous)) setHidden(state, previous, false);
        }
        state.aodSuppression.clear();
        for (View node : toHide) state.aodSuppression.add(new WeakReference<>(node));
    }

    private static void collectAodSuppression(View view, Set<View> notifications,
                                             Set<View> parents, Set<View> toHide) {
        if (view == null || view instanceof FlymeClockView || notifications.contains(view)) return;
        if (parents.contains(view) && view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                collectAodSuppression(group.getChildAt(i), notifications, parents, toHide);
            }
        } else {
            toHide.add(view);
        }
    }

    private static void updateAodEntrance(View root, RootState state, FlymeClockView clock, long sleepEpoch) {
        if (state.aodEnteredAt < 0L || clock == null) return;
        long now = SystemClock.uptimeMillis();
        long elapsed = now - state.aodEnteredAt;
        float alpha = 1f;
        float scale = 1f;
        float offset = 0f;
        boolean animating;
        if (state.desktopEntrance) {
            boolean nativeTiming = state.nativeFadeAt >= 0L && state.nativeFadeAt >= state.aodEnteredAt - 100L
                    && (state.nativeFadeEpoch == 0L || state.nativeFadeEpoch == sleepEpoch);
            if (nativeTiming) {
                alpha = AodEntranceMotion.fadeProgress(now - state.nativeFadeAt, state.nativeFadeDelay,
                        state.nativeFadeDuration, state.nativeFadeCurve);
            } else {
                alpha = AodEntranceMotion.fadeProgress(elapsed, AodEntranceMotion.DESKTOP_DELAY_MS,
                        AodEntranceMotion.DESKTOP_FADE_MS, null);
            }
            animating = alpha < 1f;
        } else {
            if (!Float.isFinite(state.departingClockTop)) {
                clearAodEntrance(state);
                return;
            }
            // A cold AOD plugin load can block SystemUI for several hundred milliseconds.
            // Resume the motion when it draws again without spending the entire slide on one frame.
            state.aodClockElapsed += Math.min(48L, now - state.aodClockFrameAt);
            state.aodClockFrameAt = now;
            float progress = AodEntranceMotion.clockProgress(state.aodClockElapsed);
            animating = progress < 1f;
            if (animating && clock.baseContentBoundsIn(root, state.clockBounds, state.infoBounds)) {
                offset = (state.departingClockTop - state.clockBounds.top) * (1f - progress);
                scale = 1f + (state.departingClockScale - 1f) * (1f - progress);
            }
        }

        if (!animating) {
            clearAodEntrance(state);
            return;
        }
        state.aodEntranceClock = clock;
        state.aodContentOffset = offset;
        if (clock.getTransitionAlpha() != alpha) clock.setTransitionAlpha(alpha);
        clock.setNotificationPlacement(offset, scale);
        if (state.widgets != null) {
            state.widgets.setSceneAlpha(alpha);
            state.widgets.setNotificationPlacement(offset, Float.POSITIVE_INFINITY);
        }
        root.postInvalidateOnAnimation();
    }

    private static void clearAodEntrance(RootState state) {
        if (state.aodEntranceClock != null) {
            state.aodEntranceClock.setTransitionAlpha(1f);
            state.aodEntranceClock.setNotificationPlacement(0f, 1f);
            if (state.aodWidgets != null && state.widgetWakeAt < 0L) {
                state.aodWidgets.setSceneAlpha(1f);
                state.aodWidgets.setNotificationPlacement(0f, Float.POSITIVE_INFINITY);
            }
            state.aodEntranceClock = null;
        }
        state.aodEnteredAt = -1L;
        state.aodContentOffset = 0f;
        state.departingClockTop = Float.NaN;
        state.departingClockScale = 1f;
    }

    private static void updateAodNotificationPlacement(View root, RootState state, FlymeClockView clock,
                                               boolean sleeping, boolean aodAllowed) {
        boolean ownsAnchor = state.customAod || state.aodConfig != null && state.aodConfig.widgets != 0;
        if (aodAllowed && ownsAnchor) {
            if (sleeping && (!state.aodIconRows.isEmpty() || !state.aodFocusRows.isEmpty())) {
                float bottom = state.widgets == null ? Float.NEGATIVE_INFINITY : state.widgets.baseRowBottom();
                if (Float.isFinite(bottom)) bottom += state.aodContentOffset;
                else if (clock != null) bottom = clock.infoBottomIn(root);
                if (Float.isFinite(bottom) && bottom > 0f) {
                    state.aodNotificationPlacement.place(root, state.aodFocusRows, state.aodIconRows, bottom);
                    return;
                }
            }
            state.aodNotificationPlacement.holdUntilHidden(root);
        } else {
            state.aodNotificationPlacement.restore();
        }
    }

    private static void updateLockNotificationPlacement(View root, RootState state, FlymeClockView clock,
                                                        boolean showLock, boolean showAod) {
        SceneWidgetView widgets = state.widgets;
        float boundary = LOCK_NOTIFICATION_TOPS.getOrDefault(root, Float.POSITIVE_INFINITY);
        float notificationTop = boundary <= root.getHeight() ? boundary : Float.POSITIVE_INFINITY;
        if (!showLock || clock == null) {
            resetNotificationPlacement(state);
            if (widgets != null) {
                float infoBottom = 0f;
                if (clock != null) {
                    if (showAod && clock.baseContentBoundsIn(root, state.clockBounds, state.infoBounds)) {
                        infoBottom = (float) Math.ceil(state.infoBounds.bottom - widgets.getTop());
                    } else {
                        infoBottom = clock.infoBottomIn(widgets);
                    }
                }
                widgets.setClockInfoBottom(infoBottom);
                if (widgets == state.lockWidgets) widgets.setNotificationPlacement(0f, notificationTop);
            }
            return;
        }
        if (!clock.baseContentBoundsIn(root, state.clockBounds, state.infoBounds)) return;
        if (widgets != null) {
            widgets.setClockInfoBottom((float) Math.ceil(state.infoBounds.bottom - widgets.getTop()));
        }

        long now = SystemClock.uptimeMillis();
        if (state.placedClock != clock) {
            float outgoingTop = state.aodHandoffClock == clock ? state.aodHandoffTop : Float.NaN;
            float outgoingScale = state.aodHandoffScale;
            resetNotificationPlacement(state);
            state.placedClock = clock;
            if (Float.isFinite(outgoingTop)) {
                state.wakeAodTop = state.wakeFromTop = state.lastLockClockTop = outgoingTop;
                state.wakeFromScale = state.lastLockClockScale = outgoingScale;
                state.wakeEnteredAt = now;
            }
        }

        float density = root.getResources().getDisplayMetrics().density;
        WindowInsets insets = root.getRootWindowInsets();
        int statusBottom = insets == null ? 0 : insets.getStableInsetTop();
        View face = state.keyguardFaceView == null ? null : state.keyguardFaceView.get();
        if (face != null && face.isShown() && face.getGlobalVisibleRect(state.faceBounds)
                && state.faceBounds.bottom <= root.getHeight() / 3) {
            statusBottom = Math.max(statusBottom, state.faceBounds.bottom);
        }
        float safeTop = statusBottom + 8f * density;
        float safeBottom = notificationTop > safeTop ? notificationTop - 8f * density : Float.POSITIVE_INFINITY;
        float widgetTop = widgets == null ? Float.NEGATIVE_INFINITY : widgets.baseRowTop();
        float widgetBottom = widgets == null ? Float.NEGATIVE_INFINITY : widgets.baseRowBottom();
        boolean hasNotificationBoundary = Float.isFinite(safeBottom);
        boolean capForNotification = hasNotificationBoundary && Float.isFinite(state.wakeAodTop)
                && state.clockBounds.top > state.wakeAodTop;
        float capOffset = capForNotification
                ? Math.min(0f, Math.max(safeTop, state.wakeAodTop) - state.clockBounds.top) : 0f;
        ClockNotificationAvoidance placement = state.placement;
        placement.fit(state.clockBounds.top + capOffset, state.clockBounds.bottom + capOffset,
                widgetBottom + capOffset, safeTop, safeBottom);

        float targetOffset = capOffset + placement.offset;
        float offset = targetOffset;
        float scale = placement.scale;
        if (Float.isFinite(state.wakeAodTop)) {
            if (state.wakeCappedByNotification != capForNotification) {
                state.wakeFromTop = state.lastLockClockTop;
                state.wakeFromScale = state.lastLockClockScale;
                state.handoffTravelDp = 0f;
                state.wakeCappedByNotification = capForNotification;
            }
            float fromOffset = state.wakeFromTop - state.clockBounds.top;
            boolean waitForLayout = state.handoffTravelDp == 0f && (clock.isLayoutRequested()
                    || (!hasNotificationBoundary && targetOffset > fromOffset
                    && now - state.wakeEnteredAt < WAKE_NOTIFICATION_LAYOUT_MS));
            if (!waitForLayout && state.handoffTravelDp == 0f) {
                float delta = targetOffset - fromOffset;
                float bottomDelta = delta + state.clockBounds.height() * (scale - state.wakeFromScale);
                state.handoffTravelDp = Math.max(Math.abs(delta), Math.abs(bottomDelta)) / density;
                state.wakeMotionFrameAt = now;
                state.wakeMotionElapsed = 0L;
            }
            if (state.handoffTravelDp > 0f) {
                // During wake SystemUI can miss several frames while it lays out keyguard.
                state.wakeMotionElapsed += Math.min(WAKE_MAX_FRAME_ADVANCE_MS, now - state.wakeMotionFrameAt);
                state.wakeMotionFrameAt = now;
            }
            float blend = waitForLayout ? 0f : state.handoffTravelDp == 0f ? 1f
                    : ClockNotificationAvoidance.wakeProgress(state.wakeMotionElapsed, state.handoffTravelDp);
            if (blend < 1f) {
                offset = fromOffset + (targetOffset - fromOffset) * blend;
                scale = state.wakeFromScale + (scale - state.wakeFromScale) * blend;
                root.postInvalidateOnAnimation();
            }
        }
        clock.setNotificationPlacement(offset, scale);
        state.lastLockClockTop = state.clockBounds.top + offset;
        state.lastLockClockScale = scale;
        int widgetCoverage = widgetBottom + offset <= notificationTop ? 0
                : widgetTop + offset < notificationTop ? 1 : 2;
        if (widgets != null) widgets.setNotificationPlacement(offset, notificationTop);

        boolean active = targetOffset != 0f || placement.scale != 1f || widgetCoverage > 0;
        if (state.placementActive != active || state.widgetCoverage != widgetCoverage) {
            float widgetVisibleHeight = widgets == null || !Float.isFinite(widgetTop) ? 0f
                    : Math.max(0f, Math.min(widgetBottom + offset, notificationTop) - widgetTop - offset);
            HookUtils.log("Clock notification avoidance: mode=1 boundary=" + boundary
                    + " offset=" + targetOffset + " scale=" + placement.scale
                    + " widgetVisibleHeight=" + widgetVisibleHeight);
        }
        state.placementActive = active;
        state.widgetCoverage = widgetCoverage;
    }

    private static void resetNotificationPlacement(RootState state) {
        if (state.placedClock != null) {
            state.placedClock.setNotificationPlacement(0f, 1f);
            if (state.lockWidgets != null) state.lockWidgets.setNotificationPlacement(0f, Float.POSITIVE_INFINITY);
            state.placedClock = null;
        }
        state.aodHandoffClock = null;
        state.aodHandoffTop = Float.NaN;
        state.wakeAodTop = Float.NaN;
        state.handoffTravelDp = 0f;
        state.wakeCappedByNotification = false;
        state.placementActive = false;
        state.widgetCoverage = 0;
    }

    private static void updateBridgeClock(RootState s, FlymeClockView clock, boolean visible, int mode) {
        if (clock == null) return;
        int visibility = visible ? View.VISIBLE : View.GONE;
        boolean visChanged = clock.getVisibility() != visibility;
        boolean modeChanged = s != null && s.lastBridgeMode != mode;
        if (visChanged) {
            clock.setVisibility(visibility);
            if (visible) clock.bringToFront();
        }
        if (visible) {
            if (visChanged || modeChanged) {
                clock.setClockMode(mode, false);
                clock.updateTime();
                if (s != null) s.lastBridgeMode = mode;
            }
            if (clock.getAlpha() != 1f) clock.setAlpha(1f);
        } else if (s != null) {
            s.lastBridgeMode = -1;
        }
    }

    /** AOD ready is proved by the real digit draw, and invalidated by visibility/alpha or a new sleep. */
    private static boolean nativeAodReady(RootState s) {
        if (StateCoordinator.isLinkageAnimating()) return false;
        View v = s.drawnAod == null ? null : s.drawnAod.get();
        if (s.drawnSleepAt == StateCoordinator.propGetLong(StateCoordinator.PROP_SLEEP_AT, 0)
                && visibleContent(v)) return true;
        // The magazine AOD renders with two TextViews, so it has no TimeView draw callback.
        // Keep the outgoing clock until both laid-out parts will draw in the same frame.
        return hasVisibleClockText(s.nativeMagazineHours) && hasVisibleClockText(s.nativeMagazineMinutes);
    }

    private static boolean isNativeClockTextView(View v, String id) {
        if (!(v instanceof TextView) || id == null) return false;
        if (id.contains("date") || id.contains("battery") || id.contains("lunar")
                || id.contains("calendar") || id.contains("title") || id.contains("signature")
                || id.contains("owner") || id.contains("sub") || id.contains("unit")
                || id.contains("percent") || id.contains("colon")) {
            return false;
        }
        return id.startsWith("clock_horizontal")
                || id.startsWith("clock_vertical")
                || id.startsWith("clock_oneline")
                || id.startsWith("clock_classic")
                || "clock_time".equals(id)
                || "single_clock_time".equals(id)
                || "horizontal_clock_time".equals(id)
                || "vertical_clock_time".equals(id)
                || "clock_hour".equals(id)
                || "clock_minute".equals(id);
    }

    private static boolean nativeClockTextReady(RootState s) {
        return s != null && hasVisibleClockText(s.nativeClockTexts);
    }

    private static boolean hasVisibleClockText(ArrayList<WeakReference<TextView>> texts) {
        for (int i = 0; i < texts.size(); i++) {
            TextView tv = texts.get(i).get();
            if (tv != null && visibleContent(tv)) {
                CharSequence text = tv.getText();
                if (text != null && text.length() > 0) return true;
            }
        }
        return false;
    }

    private static boolean aodHostActive(View root) {
        View aodHost = findHost(root, true);
        return aodHost != null && visibleContent(aodHost);
    }

    public static void onNativeClockDrawn(View v) {
        if (v == null || !StateCoordinator.isLockWallpaperActiveFast()) return;
        if (nativeClockRole(v) != 0 || shouldSuppressNative(v) || !visibleContent(v) || !isClockSleeping(v.getContext())) return;
        RootState s = ROOTS.get(v.getRootView());
        if (s == null) { sweep(v.getRootView()); s = ROOTS.get(v.getRootView()); }
        if (s != null) {
            s.drawnAod = new WeakReference<>(v);
            s.drawnSleepAt = StateCoordinator.propGetLong(StateCoordinator.PROP_SLEEP_AT, 0);
            applyPolicy(v.getRootView(), s);
        }
    }

    public static boolean shouldSuppressNative(View v) {
        if (v == null || sApplying || !StateCoordinator.isLockWallpaperActiveFast()) return false;
        int role = nativeClockRole(v);
        if (role < 0) return false;
        RootState s = ROOTS.get(v.getRootView());
        if (s == null) return false;
        Context ctx = v.getRootView().getContext();
        boolean sleeping = isClockSleeping(ctx);
        if (sleeping) {
            if (!StateCoordinator.isAodEnabled(ctx)) return true;
            if (StateCoordinator.isFullScreenAod(ctx)) return false;
            if (s.customAod) return true;
            if (s.customLock && role == 1) return true;
            if (StateCoordinator.isLinkageAnimating()) return role == 0;
            return role == 1 && nativeAodReady(s);
        }
        if (role == 0) return true;
        boolean wakingFromCustomAod = StateCoordinator.sScrimMode == 0 && s.customAod && StateCoordinator.isAodEnabled(ctx)
                && !StateCoordinator.isFullScreenAod(ctx);
        return hideNativeLockWhileAwake(s, isLockScene(ctx), wakingFromCustomAod);
    }

    private static boolean hideNativeLockWhileAwake(RootState s, boolean lockScene, boolean wakingFromCustomAod) {
        // The linked native clock still has its AOD layout until the scrim leaves AOD.
        if (!lockScene || wakingFromCustomAod) return true;
        return s.customLock;
    }

    // Return AOD before the outer keyguard panel: linkage clocks can share that ancestor.
    private static int nativeClockRole(View v) {
        View cur = v;
        while (cur != null) {
            String cls = cur.getClass().getSimpleName();
            String id = StateCoordinator.idNameOf(cur);
            if ("AllInOneSingleClock".equals(cls) || "AODView".equals(cls) || "AodView".equals(cls)
                    || "aod_root_view".equals(id) || cls.contains("LinkageStyleClock")) return 0;
            if ("AllInOneHourClock".equals(cls) || "AllInOneMinuteClock".equals(cls)
                    || "miui_keyguard_clock_container".equals(id)
                    || "miui_keyguard_foreground_clock_container".equals(id)) return 1;
            ViewParent parent = cur.getParent();
            cur = parent instanceof View ? (View) parent : null;
        }
        return -1;
    }

    private static void logNativeChain(View digit) {
        StringBuilder line = new StringBuilder("Native AOD first frame:");
        View cur = digit;
        for (int n = 0; cur != null && n < 16; n++) {
            line.append(" > ").append(cur.getClass().getSimpleName())
                    .append(':').append(StateCoordinator.idNameOf(cur))
                    .append(" vis=").append(cur.getVisibility()).append(" a=").append(cur.getAlpha())
                    .append(" ta=").append(cur.getTransitionAlpha());
            if (cur == digit) line.append(" fontAlpha=").append(HookUtils.getField(cur, "fontAlpha"));
            ViewParent parent = cur.getParent();
            cur = parent instanceof View ? (View) parent : null;
        }
        HookUtils.log(line.toString());
    }

    /** Only the inner clock branch is repaired during initial handoff; outer AOD window
     * visibility and its 10-second timeout remain entirely owned by the system. */
    private static void revealNativeDigits(View digit) {
        if (digit == null) return;
        Object alpha = HookUtils.getField(digit, "fontAlpha");
        if (alpha instanceof Float && ((Float) alpha) < 0.99f) {
            HookUtils.setField(digit, "fontAlpha", 1f);
            digit.invalidate();
        }
        View cur = digit;
        while (cur != null) {
            String cls = cur.getClass().getSimpleName();
            if ("AODView".equals(cls) || "AodView".equals(cls) || "aod_root_view".equals(StateCoordinator.idNameOf(cur))) break;
            if (cur.getAlpha() < 0.99f) cur.setAlpha(1f);
            ViewParent parent = cur.getParent();
            cur = parent instanceof View ? (View) parent : null;
        }
    }

    private static boolean visibleContent(View v) {
        if (v == null || !v.isAttachedToWindow() || v.getWidth() <= 0 || v.getHeight() <= 0 || !v.isShown()) return false;
        Object fontAlpha = HookUtils.getField(v, "fontAlpha");
        if (fontAlpha instanceof Float && ((Float) fontAlpha) <= 0.01f) return false;
        View cur = v;
        while (cur != null) {
            if (cur.getAlpha() <= 0.01f || cur.getTransitionAlpha() <= 0.01f) return false;
            ViewParent parent = cur.getParent();
            cur = parent instanceof View ? (View) parent : null;
        }
        return true;
    }

    private static boolean isAodClock(String cls, String id) {
        return cls.contains("LinkageStyleClockView") || cls.contains("AodContainerView")
                || cls.contains("ClassicClockView") || cls.contains("HorizontalClockView")
                || cls.contains("OnelineClockView") || cls.contains("VerticalClockView")
                || cls.contains("AllInOneSingleClock") || cls.contains("AODBatteryMeterView")
                || "clock_container".equals(id) || "single_clock_container".equals(id)
                || "clock_horizontal_container".equals(id) || "clock2_container".equals(id)
                || "color_ribbons_container".equals(id) || id.startsWith("aod_battery_");
    }

    private static View findHost(View root, boolean aod) {
        if (aod) {
            View exact = findClassHost(root, "AODView");
            if (exact != null) return exact;
            return StateCoordinator.findByIdName(root, "aod_root_view");
        }
        for (String id : new String[]{"keyguard_translation_info", "keyguard_info_layer", "keyguard_foreground_layer", "keyguard_root_view"}) {
            View host = StateCoordinator.findByIdName(root, id);
            if (host instanceof ViewGroup) return host;
        }
        return null;
    }

    private static View findClassHost(View v, String cls) {
        if (v instanceof FlymeClockView) return null;
        if (v.getClass().getSimpleName().equals(cls)) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View found = findClassHost(g.getChildAt(i), cls);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static FlymeClockView ensure(ViewGroup host, Context context, String tag, int mode) {
        View existing = host.findViewWithTag(tag);
        if (existing instanceof FlymeClockView) return (FlymeClockView) existing;
        try {
            FlymeClockView clock = new FlymeClockView(context);
            // HyperOS keyguard root is a ConstraintLayout; ConstraintSet.clone
            // rejects any child without an id, including injected overlays.
            clock.setId(View.generateViewId());
            clock.setTag(tag);
            clock.setVisibility(View.GONE);
            host.addView(clock, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            clock.setClockMode(mode, false);
            clock.setVisibility(View.GONE);
            StateCoordinator.registerClock(clock);
            HookUtils.log("Flyme clock host=" + host.getClass().getName() + " role=" + mode);
            return clock;
        } catch (Throwable t) { HookUtils.log("Cannot attach Flyme clock", t); return null; }
    }

    private static FlymeClockView ensureBridge(ViewGroup host, Context context) {
        View existing = host.findViewWithTag(TAG_BRIDGE);
        if (existing instanceof FlymeClockView) return (FlymeClockView) existing;
        try {
            FlymeClockView clock = new FlymeClockView(context);
            clock.setId(View.generateViewId());
            clock.setTag(TAG_BRIDGE);
            clock.setClickable(false);
            clock.setFocusable(false);
            host.addView(clock, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            int initialMode = ClockSettings.get(context, 1).enabled ? 1 : 0;
            clock.setClockMode(initialMode, false);
            clock.reloadConfig();
            int w = host.getWidth() > 0 ? host.getWidth() : context.getResources().getDisplayMetrics().widthPixels;
            int h = host.getHeight() > 0 ? host.getHeight() : context.getResources().getDisplayMetrics().heightPixels;
            if (w > 0 && h > 0) {
                clock.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
                clock.layout(0, 0, w, h);
            }
            clock.setVisibility(View.GONE);
            StateCoordinator.registerClock(clock);
            HookUtils.log("Flyme bridge clock attached to root: " + host.getClass().getName());
            return clock;
        } catch (Throwable t) {
            HookUtils.log("Cannot attach Flyme bridge clock", t);
            return null;
        }
    }

    public static void ensureFlymeClock(View v) { if (v != null) sweep(v.getRootView()); }
    public static void ensureFlymeClockInAod(ViewGroup parent) { if (parent != null) sweep(parent.getRootView()); }

    public static void startSweep(View root, final boolean isAod) {
        if (root != null) StateCoordinator.updateAodRoot(root);
        Context checkCtx = root != null ? root.getContext() : StateCoordinator.sContext;
        if (!StateCoordinator.isLockWallpaperActiveFast()) {
            if (!StateCoordinator.shouldDeferNotOwnedCleanupNow(checkCtx)) {
                clearWhenNotOwned(StateCoordinator.sAodRoot);
            }
            return;
        }
        if (sSweep != null) return;
        sSweep = new Runnable() {
            private int count;
            public void run() {
                sweep(StateCoordinator.sAodRoot);
                if (++count < (isAod ? 30 : 15)) StateCoordinator.mainHandler().postDelayed(this, isAod ? 100 : 200);
                else sSweep = null;
            }
        };
        StateCoordinator.mainHandler().post(sSweep);
    }

    public static void stopSweep() {
        if (sSweep != null) { StateCoordinator.mainHandler().removeCallbacks(sSweep); sSweep = null; }
    }

    public static boolean hasTrackedAodHostBgs() {
        return AodHostBackgroundTracker.hasTrackedHosts();
    }

    public static void onAodRootReplaced(final View prevRoot, final View nextRoot) {
        if (prevRoot == null || prevRoot == nextRoot) return;
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            StateCoordinator.mainHandler().post(new Runnable() {
                @Override public void run() { onAodRootReplaced(prevRoot, nextRoot); }
            });
            return;
        }
        AodHostBackgroundTracker.restoreForRoot(prevRoot, "root_replaced");
        RootState state = ROOTS.get(prevRoot);
        if (state != null) {
            state.aodNotificationPlacement.restore();
            clearSceneWidgets(state);
            clearAodEntrance(state);
        }
    }

    public static void onAodHostAttached(final View host) {
        onAodHostAttached(host, "attach");
    }

    public static void onAodHostAttached(final View host, final String reason) {
        if (host == null) return;
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            StateCoordinator.mainHandler().post(new Runnable() {
                @Override public void run() { onAodHostAttached(host, reason); }
            });
            return;
        }
        AodHook.installHostLifecycleHooks(host);
        View top = host.getRootView();
        StateCoordinator.updateAodRoot(top);
        Context ctx = host.getContext();
        if (!StateCoordinator.isLockWallpaperActiveFast()) {
            if (!StateCoordinator.shouldDeferNotOwnedCleanupNow(ctx)) {
                clearWhenNotOwned(top);
            }
            return;
        }
        RootState state = ensureRootState(top);
        addWeakUniqueHost(state.aodHosts, host);
        boolean aodOn = StateCoordinator.isAodEnabled(ctx);
        boolean fsAod = StateCoordinator.isFullScreenAod(ctx);
        boolean sleeping = isClockSleeping(ctx);
        boolean suppress = AodHostBackgroundTracker.shouldSuppressAodHostBg(
                true, aodOn, fsAod, sleeping);
        AodHostBackgroundTracker.reconcileHost(
                host, top, suppress, reason, true, aodOn, fsAod, sleeping);
    }

    public static void onAodHostReused(final View host) {
        onAodHostReused(host, "reuse");
    }

    public static void onAodHostReused(final View host, final String reason) {
        if (host == null) return;
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            StateCoordinator.mainHandler().post(new Runnable() {
                @Override public void run() { onAodHostReused(host, reason); }
            });
            return;
        }
        AodHook.installHostLifecycleHooks(host);
        View top = host.getRootView();
        Context ctx = host.getContext();
        boolean lockOwned = StateCoordinator.isLockWallpaperActiveFast();
        if (!lockOwned) {
            if (!StateCoordinator.shouldDeferNotOwnedCleanupNow(ctx)) {
                AodHostBackgroundTracker.restoreView(host, "not_owned/" + reason);
            }
            return;
        }
        RootState state = ensureRootState(top);
        addWeakUniqueHost(state.aodHosts, host);
        boolean aodOn = StateCoordinator.isAodEnabled(ctx);
        boolean fsAod = StateCoordinator.isFullScreenAod(ctx);
        boolean sleeping = isClockSleeping(ctx);
        boolean suppress = AodHostBackgroundTracker.shouldSuppressAodHostBg(
                true, aodOn, fsAod, sleeping);
        AodHostBackgroundTracker.reconcileHost(
                host, top, suppress, reason, true, aodOn, fsAod, sleeping);
    }

    public static void syncAodHostBackgrounds(
            final View root,
            final boolean lockOwned,
            final boolean aodEnabled,
            final boolean fullScreenAod,
            final boolean sleeping) {
        syncAodHostBackgrounds(root, lockOwned, aodEnabled, fullScreenAod, sleeping, "sync");
    }

    public static void syncAodHostBackgrounds(
            final View root,
            final boolean lockOwned,
            final boolean aodEnabled,
            final boolean fullScreenAod,
            final boolean sleeping,
            final String reason) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            StateCoordinator.mainHandler().post(new Runnable() {
                @Override public void run() {
                    syncAodHostBackgrounds(root, lockOwned, aodEnabled, fullScreenAod, sleeping, reason);
                }
            });
            return;
        }
        boolean suppress = AodHostBackgroundTracker.shouldSuppressAodHostBg(
                lockOwned, aodEnabled, fullScreenAod, sleeping);
        if (!suppress) {
            AodHostBackgroundTracker.reconcileCachedHosts(
                    root, null, false, reason, lockOwned, aodEnabled, fullScreenAod, sleeping);
            return;
        }
        if (root == null) return;
        View top = root.getRootView();
        AodHostBackgroundTracker.restoreForOtherRoots(top, "other_root/" + reason);
        RootState s = ensureRootState(top);
        s.hostScanBudget = 8;
        pruneDeadHostRefs(s.aodHosts);
        collectAodHostCandidates(top, s.aodHosts);
        AodHostBackgroundTracker.reconcileCachedHosts(
                top, s.aodHosts, true, reason, lockOwned, aodEnabled, fullScreenAod, sleeping);
    }

    private static RootState ensureRootState(View top) {
        RootState state = ROOTS.get(top);
        if (state == null) {
            state = new RootState();
            ROOTS.put(top, state);
            final WeakReference<View> ref = new WeakReference<>(top);
            final ViewTreeObserver.OnPreDrawListener preDraw = new ViewTreeObserver.OnPreDrawListener() {
                @Override
                public boolean onPreDraw() {
                    View v = ref.get();
                    RootState s = v == null ? null : ROOTS.get(v);
                    if (s != null) applyPolicy(v, s);
                    return true;
                }
            };
            state.preDrawListener = preDraw;
            if (top.isAttachedToWindow()) {
                top.getViewTreeObserver().addOnPreDrawListener(preDraw);
                state.preDrawRegistered = true;
            }
            top.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(View v) {
                    RootState s = ROOTS.get(v);
                    if (s != null && s.preDrawListener != null && !s.preDrawRegistered) {
                        try {
                            v.getViewTreeObserver().addOnPreDrawListener(s.preDrawListener);
                            s.preDrawRegistered = true;
                        } catch (Throwable ignored) {}
                    }
                }

                @Override
                public void onViewDetachedFromWindow(View v) {
                    AodHostBackgroundTracker.restoreForRoot(v, "root_detach");
                    RootState s = ROOTS.get(v);
                    if (s != null) {
                        s.aodNotificationPlacement.restore();
                        clearSceneWidgets(s);
                        clearAodEntrance(s);
                    }
                    if (s != null && s.preDrawListener != null && s.preDrawRegistered) {
                        try {
                            v.getViewTreeObserver().removeOnPreDrawListener(s.preDrawListener);
                        } catch (Throwable ignored) {}
                        s.preDrawRegistered = false;
                    }
                }
            });
        } else if (state.preDrawListener != null && !state.preDrawRegistered && top.isAttachedToWindow()) {
            try {
                top.getViewTreeObserver().addOnPreDrawListener(state.preDrawListener);
                state.preDrawRegistered = true;
            } catch (Throwable ignored) {}
        }
        return state;
    }

    private static void pruneDeadHostRefs(ArrayList<WeakReference<View>> hosts) {
        if (hosts == null || hosts.isEmpty()) return;
        for (int i = hosts.size() - 1; i >= 0; i--) {
            if (hosts.get(i).get() == null) {
                hosts.remove(i);
            }
        }
    }

    private static boolean hasAttachedHostCandidate(ArrayList<WeakReference<View>> hosts) {
        if (hosts == null || hosts.isEmpty()) return false;
        for (int i = hosts.size() - 1; i >= 0; i--) {
            View v = hosts.get(i).get();
            if (v == null) {
                hosts.remove(i);
            } else if (v.isAttachedToWindow()) {
                return true;
            }
        }
        return false;
    }

    private static void addWeakUniqueHost(ArrayList<WeakReference<View>> hosts, View candidate) {
        if (hosts == null || candidate == null) return;
        for (int i = 0; i < hosts.size(); i++) {
            if (hosts.get(i).get() == candidate) {
                return;
            }
        }
        hosts.add(new WeakReference<>(candidate));
    }

    private static void collectAodHostCandidates(View v, ArrayList<WeakReference<View>> out) {
        if (v == null || v instanceof FlymeClockView) return;
        if (AodHostBackgroundTracker.isHostViewDescriptor(v)) {
            AodHook.installHostLifecycleHooks(v);
            addWeakUniqueHost(out, v);
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                collectAodHostCandidates(g.getChildAt(i), out);
            }
        }
    }
}
