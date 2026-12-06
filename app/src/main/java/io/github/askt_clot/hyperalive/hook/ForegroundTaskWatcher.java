package io.github.askt_clot.hyperalive.hook;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.view.Display;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/** Reports whether the primary display's top task is Home from the privileged SystemUI process. */
public final class ForegroundTaskWatcher {
    public static final String ACTION_HOME_TASK = "io.github.askt_clot.hyperalive.HOME_TASK";
    public static final String EXTRA_HOME_TASK = "home_task";
    public static final String SENDER_PERMISSION = "android.permission.STATUS_BAR_SERVICE";

    private static final String SHARED_SYSTEM = "com.android.systemui.shared.system.";
    private static volatile ForegroundTaskWatcher active;

    private final Object activityManager;
    private final Method runningTasksOnDisplay;
    private final Method isHomeTask;
    private Boolean lastReportedHome;

    private ForegroundTaskWatcher(Class<?> wrapper) throws ReflectiveOperationException {
        activityManager = singleton(wrapper, "sInstance");
        runningTasksOnDisplay = wrapper.getMethod("getRunningTasks", int.class);
        isHomeTask = wrapper.getMethod("isHomeTask", ActivityManager.RunningTaskInfo.class);
    }

    public static void install(ClassLoader loader) {
        StateCoordinator.mainHandler().post(() -> {
            if (active != null) return;
            try {
                ForegroundTaskWatcher watcher = new ForegroundTaskWatcher(
                        Class.forName(SHARED_SYSTEM + "ActivityManagerWrapper", false, loader));
                Class<?> listener = Class.forName(SHARED_SYSTEM + "TaskStackChangeListener", false, loader);
                Class<?> listeners = Class.forName(SHARED_SYSTEM + "TaskStackChangeListeners", false, loader);
                Object callback = Proxy.newProxyInstance(listener.getClassLoader(), new Class<?>[]{listener},
                        (proxy, method, args) -> {
                            switch (method.getName()) {
                                case "equals": return proxy == args[0];
                                case "hashCode": return System.identityHashCode(proxy);
                                case "toString": return ForegroundTaskWatcher.class.getSimpleName();
                                case "onTaskStackChanged":
                                case "onTaskMovedToFront":
                                    watcher.publish(currentContext(), false);
                                    break;
                                default: break;
                            }
                            return null;
                        });
                listeners.getMethod("registerTaskStackListener", listener)
                        .invoke(singleton(listeners, "INSTANCE"), callback);
                active = watcher;
                watcher.publish(currentContext(), true);
                HookUtils.log("主屏前台任务监听已启用");
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                HookUtils.log("无法注册主屏前台任务监听，沿用壁纸可见性", error);
            }
        });
    }

    private static Object singleton(Class<?> type, String field) throws ReflectiveOperationException {
        try {
            return type.getField(field).get(null);
        } catch (NoSuchFieldException ignored) {
            return type.getMethod("getInstance").invoke(null);
        }
    }

    private static Context currentContext() {
        Context context = StateCoordinator.sContext;
        return context != null ? context : StateCoordinator.systemContext();
    }

    static void publishBeforeHomeMode(Context context) {
        ForegroundTaskWatcher watcher = active;
        if (watcher != null) watcher.publish(context, true);
    }

    private synchronized void publish(Context context, boolean force) {
        if (context == null) return;
        try {
            ActivityManager.RunningTaskInfo[] tasks = (ActivityManager.RunningTaskInfo[])
                    runningTasksOnDisplay.invoke(activityManager, Display.DEFAULT_DISPLAY);
            if (tasks == null || tasks.length == 0 || tasks[0].topActivity == null) return;
            boolean home = Boolean.TRUE.equals(isHomeTask.invoke(null, tasks[0]));
            if (!force && lastReportedHome != null && lastReportedHome == home) return;
            lastReportedHome = home;
            Intent intent = new Intent(ACTION_HOME_TASK).setPackage(HookUtils.PKG_SELF);
            intent.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            intent.putExtra(EXTRA_HOME_TASK, home);
            StateCoordinator.sendBroadcastSmart(context, intent);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // Keep the last observed task if the primary display cannot be queried during a transition.
        }
    }
}
