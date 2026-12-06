package io.github.askt_clot.hyperalive.hook;

import android.content.Context;
import android.view.View;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * SystemUI (含 miui.systemui.plugin) 拦截管线：
 * 统管 ScrimController 场景感知、硬件淡黑遮罩拦截、原生时钟透明度压制与屏下指纹图标 (FOD) 显隐联动。
 */
public final class SystemUiHook {

    private SystemUiHook() {}

    public static void install(ClassLoader cl) {
        HookUtils.log("开始安装 SystemUI hooks...");

        // 2.1 ScrimController 场景与遮罩透出
        HookUtils.hookMethod(
                HookUtils.findClass("com.android.systemui.statusbar.phone.ScrimController", cl),
                "updateScrims",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            StateCoordinator.onScrim(param.thisObject);
                        } catch (Throwable t) {
                            HookUtils.log("ScrimController.updateScrims 异常", t);
                        }
                    }
                }
        );

        // 2.2 阻止锁屏联动动画把壁纸涂黑
        HookUtils.hookAll(cl, "com.android.keyguard.panel.KeyguardPanelViewController", "doWallpaperBlackAnim",
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!StateCoordinator.isAodPolicyActiveFast()) return;
                        HookUtils.log("doWallpaperBlackAnim -> 已完全拦截（杜绝系统黑屏动画图层）");
                        param.setResult(null);
                    }
                });

        // 2.3 保持 DozeServiceHostInjector 的 setDozeAfterScreenOff(false)
        HookUtils.hookAll(cl, "com.android.keyguard.injector.DozeServiceHostInjector", "updateDozeAfterScreenOff",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!StateCoordinator.isAodPolicyActiveFast()) return;
                        try {
                            Field f = param.thisObject.getClass().getDeclaredField("mPowerManager");
                            f.setAccessible(true);
                            Object pm = f.get(param.thisObject);
                            if (pm != null) {
                                Method m = pm.getClass().getMethod("setDozeAfterScreenOff", boolean.class);
                                m.invoke(pm, false);
                            }
                        } catch (Throwable ignored) {}
                    }
                });

        // 2.4 拦截 DisplayStateShaderController 硬件淡黑遮罩与黑屏着色器指令（showScreenFadeSurface / setScreenFadeToSf），
        //     保留 setLayerWithAOD 原生调用链执行，确保指纹与 SurfaceControl 事务的 AOD 状态通知正常工作。
        XC_MethodHook blockShaderFade = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!StateCoordinator.isAodPolicyActiveFast()) return;
                HookUtils.log("DisplayStateShaderController." + param.method.getName() + " -> 已彻底拦截（阻断 SurfaceFlinger 硬件淡黑着色器）");
                if ("showScreenFadeSurface".equals(param.method.getName())) {
                    param.setResult(Boolean.FALSE);
                } else {
                    param.setResult(null);
                }
            }
        };
        HookUtils.hookAll(cl, "com.android.keyguard.screenfade.DisplayStateShaderController", "showScreenFadeSurface", blockShaderFade);
        HookUtils.hookAll(cl, "com.android.keyguard.screenfade.DisplayStateShaderController", "setScreenFadeToSf", blockShaderFade);

        installClockDrawGate(cl);
        installNotificationClockHook(cl);

        // 2.9 监听屏下指纹图标 (GXZW / FOD) 显隐
        try {
            XC_MethodHook fodHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!StateCoordinator.isLockWallpaperActiveFast()) return;
                    try {
                        String mName = param.method.getName();
                        boolean visible;
                        if ("onGxzwIconChanged".equals(mName)) {
                            boolean transparent = (boolean) param.args[0];
                            visible = !transparent;
                        } else if ("dismissFingerpirntIcon".equals(mName) || "dismissGxzwIconView".equals(mName)) {
                            visible = false;
                        } else if ("setGxzwIconOpaque".equals(mName)) {
                            visible = true;
                        } else {
                            return;
                        }
                        HookUtils.log("FOD 指纹图标状态变化: " + mName + " -> visible=" + visible);
                        StateCoordinator.broadcastFodVisible(StateCoordinator.sContext, visible);
                    } catch (Throwable t) {
                        HookUtils.log("FOD 指纹图标状态回调异常: " + t);
                    }
                }
            };

            HookUtils.hookAll(cl, "com.android.keyguard.injector.DozeServiceHostInjector", "onGxzwIconChanged", fodHook);
            HookUtils.hookAll(cl, "com.miui.keyguard.biometrics.fod.MiuiGxzwIconView", "dismissFingerpirntIcon", fodHook);
            HookUtils.hookAll(cl, "com.miui.keyguard.biometrics.fod.MiuiGxzwIconView", "setGxzwIconOpaque", fodHook);
            HookUtils.hookAll(cl, "com.miui.keyguard.biometrics.fod.MiuiGxzwIconView", "dismissGxzwIconView", fodHook);
            HookUtils.log("FOD 指纹图标显隐 Hook 挂载成功");
        } catch (Throwable t) {
            HookUtils.log("挂载 FOD 指纹图标 Hook 异常: " + t);
        }

        installBiometricUnlockHooks(cl);

        // 2.11 拦截锁屏到 AOD 联动时钟动画的启动与完成握手
        HookUtils.hookAll(cl, "com.android.keyguard.clock.animation.ClockAnimTracker", "onCancel",
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!StateCoordinator.isLockWallpaperActiveFast()) return;
                        sCancelDepth.set(sCancelDepth.get() + 1);
                    }
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        int depth = sCancelDepth.get();
                        if (depth > 0) {
                            sCancelDepth.set(depth > 1 ? depth - 1 : 0);
                        }
                    }
                });

        HookUtils.hookAll(cl, "com.android.keyguard.injector.DozeServiceHostInjector", "sendCommand",
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!StateCoordinator.isLockWallpaperActiveFast()) return;
                        try {
                            if (param.args != null && param.args.length >= 2
                                    && param.args[0] instanceof Integer && "clock_show".equals(param.args[1])) {
                                int state = (Integer) param.args[0];
                                if (state == 0) {
                                    StateCoordinator.onLinkageAnimStarted("sendCommand clock_show=0");
                                } else if (state == 1) {
                                    if (StateCoordinator.isLinkageAnimating() && isSynchronousCancelOrSetup()) {
                                        HookUtils.log("sendCommand clock_show=1 ignored (synchronous cancel/setup during linkage)");
                                        return;
                                    }
                                    StateCoordinator.onLinkageAnimFinished("sendCommand clock_show=1");
                                }
                            }
                        } catch (Throwable t) {
                            HookUtils.log("DozeServiceHostInjector.sendCommand hook 异常: " + t);
                        }
                    }
                });

        HookUtils.hookAll(cl, "com.android.keyguard.clock.animation.AnimationHelper", "notifyPluginAnimationToAodFinished",
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!StateCoordinator.isLockWallpaperActiveFast()) return;
                        if (StateCoordinator.isLinkageAnimating() && isSynchronousCancelOrSetup()) {
                            HookUtils.log("notifyPluginAnimationToAodFinished blocked (synchronous cancel/setup during linkage)");
                            param.setResult(null);
                        }
                    }
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!StateCoordinator.isLockWallpaperActiveFast()) return;
                        if (StateCoordinator.isLinkageAnimating() && isSynchronousCancelOrSetup()) {
                            return;
                        }
                        StateCoordinator.onLinkageAnimFinished("notifyPluginAnimationToAodFinished");
                    }
                });

        HookUtils.hookAll(cl, "com.android.keyguard.clock.KeyguardClockContainer", "doAnimationToAod",
                new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        if (param.args.length != 4 || !Boolean.TRUE.equals(param.args[0])
                                || !StateCoordinator.isAodPolicyActiveFast()) return;
                        Object injector = HookUtils.getField(param.thisObject, "mDozeServiceHost");
                        Object plugin = HookUtils.getField(injector, "mDozePlugin");
                        if (plugin != null) AodHook.installClockPositionGate(plugin.getClass().getClassLoader());
                    }
                });

        HookUtils.hookAll(cl, "com.android.keyguard.clock.animation.ClockBaseAnimation", "doAnimationToAod",
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!StateCoordinator.isLockWallpaperActiveFast()) return;
                        try {
                            if (param.args != null && param.args.length == 5) {
                                boolean toAod = Boolean.TRUE.equals(param.args[0]);
                                boolean fromKeyguard = Boolean.TRUE.equals(param.args[2]);
                                boolean needAnim = Boolean.TRUE.equals(param.args[3]);
                                if (toAod && fromKeyguard && needAnim) {
                                    sDoAnimationDepth.set(sDoAnimationDepth.get() + 1);
                                    param.setObjectExtra("tracked_5arg", Boolean.TRUE);
                                    StateCoordinator.onLinkageAnimStarted("ClockBaseAnimation.doAnimationToAod (5-arg)");
                                    if (StateCoordinator.isLinkageAnimating()) NativeClockHandoff.begin(param.thisObject);
                                } else if (!toAod) {
                                    NativeClockHandoff.clear(null);
                                    StateCoordinator.onLinkageAnimFinished("ClockBaseAnimation.doAnimationToAod (toAod=false)");
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (Boolean.TRUE.equals(param.getObjectExtra("tracked_5arg"))) {
                            int depth = sDoAnimationDepth.get();
                            sDoAnimationDepth.set(depth > 1 ? depth - 1 : 0);
                        }
                    }
                });

        HookUtils.log("SystemUI hooks 安装成功");
    }

    private static void installNotificationClockHook(ClassLoader cl) {
        Class<?> changeType = HookUtils.findClass(
                "com.miui.systemui.notification.data.repository.NotificationTopChangeType", cl);
        if (changeType == null) return;
        HookUtils.hookMethod(HookUtils.findClass("com.android.keyguard.clock.KeyguardClockContainer", cl),
                "notifStateChange", new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        View clock = (View) param.thisObject;
                        float top = (Float) param.args[0];
                        if (!Boolean.TRUE.equals(param.args[1])) {
                            Object interactor = HookUtils.getField(clock, "keyguardClockNotifInteractor");
                            Object raw = HookUtils.getField(interactor, "rawNotifY");
                            // HyperOS converts the no-notification sentinel to an edit-area edge.
                            if (raw instanceof Float && (Float) raw == Float.MAX_VALUE) top = 0f;
                        }
                        ViewTreeSweeper.onLockNotificationTop(clock, top);
                    }
                }, float.class, boolean.class, changeType);
    }

    private static void installBiometricUnlockHooks(ClassLoader cl) {
        // HyperOS uses mode 5 for both unlocking and face authentication that stays on keyguard.
        // Only the first branch calls notifyKeyguardAuthenticated inside startWakeAndUnlock.
        ThreadLocal<Boolean> handlingModeFive = new ThreadLocal<>();
        boolean authHook = HookUtils.hookMethod(
                HookUtils.findClass("com.android.systemui.statusbar.phone.StatusBarKeyguardViewManager", cl),
                "notifyKeyguardAuthenticated", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (Boolean.TRUE.equals(handlingModeFive.get())) {
                            handlingModeFive.set(Boolean.FALSE);
                            StateCoordinator.onBiometricWakeIntent();
                        }
                    }
                }, boolean.class);
        int controllerHooks = HookUtils.hookAll(
                cl, "com.android.systemui.statusbar.phone.BiometricUnlockController", "startWakeAndUnlock",
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        param.setObjectExtra("previousModeFive", handlingModeFive.get());
                        handlingModeFive.remove();
                        if (!StateCoordinator.isLockWallpaperActiveFast() || param.args == null
                                || param.args.length == 0 || !(param.args[0] instanceof Integer)) return;
                        int mode = (Integer) param.args[0];
                        HookUtils.log("BiometricUnlockController.startWakeAndUnlock mode=" + mode);
                        if (mode == 5 && authHook) {
                            handlingModeFive.set(Boolean.TRUE);
                        } else if (mode == 1 || mode == 2 || mode == 6 || mode == 7) {
                            StateCoordinator.onBiometricWakeIntent();
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Boolean previous = (Boolean) param.getObjectExtra("previousModeFive");
                        if (previous == null) handlingModeFive.remove();
                        else handlingModeFive.set(previous);
                    }
                });
        HookUtils.log("BiometricUnlockController hooks=" + controllerHooks + ", mode5AuthHook=" + authHook);
    }

    private static final ThreadLocal<Integer> sDoAnimationDepth = new ThreadLocal<Integer>() {
        @Override protected Integer initialValue() { return 0; }
    };
    private static final ThreadLocal<Integer> sCancelDepth = new ThreadLocal<Integer>() {
        @Override protected Integer initialValue() { return 0; }
    };

    private static boolean isSynchronousCancelOrSetup() {
        return sDoAnimationDepth.get() > 0 || sCancelDepth.get() > 0;
    }

    private static final java.util.Set<java.lang.reflect.Method> sClockDrawMethods =
            new java.util.HashSet<java.lang.reflect.Method>();

    /** MIUIAod may be loaded by the plugin loader as well as its own package loader. */
    public static synchronized void installClockDrawGate(ClassLoader cl) {
        Class<?> clazz = HookUtils.findClass("com.miui.clock.allInOne.TimeView", cl);
        if (clazz == null) return;
        for (Method method : clazz.getDeclaredMethods()) {
            if (!"onDraw".equals(method.getName()) || sClockDrawMethods.contains(method)) continue;
            try {
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        if (ViewTreeSweeper.shouldSuppressNative((View) param.thisObject)) {
                            param.setObjectExtra("suppressed", Boolean.TRUE);
                            param.setResult(null);
                        }
                    }
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        if (Boolean.TRUE.equals(param.getObjectExtra("suppressed"))) return;
                        if (param.hasThrowable()) return;
                        ViewTreeSweeper.onNativeClockDrawn((View) param.thisObject);
                    }
                });
                sClockDrawMethods.add(method);
                HookUtils.log("Clock draw gate installed: " + clazz + " loader=" + cl);
            } catch (Throwable t) { HookUtils.log("Clock draw hook failed", t); }
        }
    }

}
