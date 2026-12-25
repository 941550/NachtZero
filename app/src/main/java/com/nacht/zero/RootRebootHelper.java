package com.nacht.zero;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Zero-permission Root shell ("su") helper for Nacht·零 Quick Reboot actions.
 *
 * v1.2.7 fix:
 *   - Pipes commands via standard input to bare "su" instead of "su -c <cmdline>" and eliminates
 *     "pkill -f" (which matched "su -c ... com.tencent.mobileqq ..." in /proc/self/cmdline and
 *     self-killed the su process with SIGKILL 137, falsely reporting missing Root!).
 *   - Uses explicit uid=0 sentinel ("NACHT_ROOT_OK") verification + am force-stop across all users
 *     (--user all / 0 / 999) + pidof/killall for SystemUI.
 */
public final class RootRebootHelper {
    private RootRebootHelper() {}

    public static final int ACTION_BOTH_SYSUI_AND_QQ = 1;
    public static final int ACTION_ONLY_SYSUI = 2;
    public static final int ACTION_ONLY_QQ = 3;
    public static final int ACTION_FULL_REBOOT = 4;
    public static final int ACTION_SOFT_REBOOT_USERSPACE = 5;

    private static final String ROOT_OK_TOKEN = "NACHT_ROOT_OK";

    private static final String STOP_ALL_QQ_SCRIPT =
            "am force-stop --user all com.tencent.mobileqq >/dev/null 2>&1 || true\n"
            + "am force-stop --user all com.tencent.tim >/dev/null 2>&1 || true\n"
            + "for U in 0 10 666 999 $(pm list users 2>/dev/null | sed -n 's/.*UserInfo{\\([0-9][0-9]*\\):.*/\\1/p'); do\n"
            + "  am force-stop --user \"$U\" com.tencent.mobileqq >/dev/null 2>&1 || true\n"
            + "  am force-stop --user \"$U\" com.tencent.tim >/dev/null 2>&1 || true\n"
            + "done\n"
            + "killall -9 com.tencent.mobileqq >/dev/null 2>&1 || true\n"
            + "killall -9 com.tencent.tim >/dev/null 2>&1 || true\n";

    private static final String RESTART_SYSUI_SCRIPT =
            "SYSUI_PIDS=$(pidof com.android.systemui 2>/dev/null)\n"
            + "if [ -n \"$SYSUI_PIDS\" ]; then kill -9 $SYSUI_PIDS >/dev/null 2>&1 || true; "
            + "else killall -9 com.android.systemui >/dev/null 2>&1 || true; fi\n";

    private static final ExecutorService ROOT_EXEC = Executors.newSingleThreadExecutor();
    private static final ExecutorService IO_READER = Executors.newCachedThreadPool();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean IN_FLIGHT = new AtomicBoolean(false);

    public static void execute(final Context ctx, final int action) {
        final Context appCtx = (ctx != null && ctx.getApplicationContext() != null)
                ? ctx.getApplicationContext()
                : ctx;
        if (!IN_FLIGHT.compareAndSet(false, true)) {
            postToast(appCtx, "正在等待上一条 Root 指令执行完成...");
            return;
        }
        ROOT_EXEC.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    String actionScript;
                    String successToast;
                    switch (action) {
                        case ACTION_BOTH_SYSUI_AND_QQ:
                            actionScript = STOP_ALL_QQ_SCRIPT + RESTART_SYSUI_SCRIPT;
                            successToast = "✓ 已重载 QQ（含分身）与系统界面";
                            break;
                        case ACTION_ONLY_SYSUI:
                            actionScript = RESTART_SYSUI_SCRIPT;
                            successToast = "✓ 正在重启系统界面...";
                            break;
                        case ACTION_ONLY_QQ:
                            actionScript = STOP_ALL_QQ_SCRIPT;
                            successToast = "✓ 已强行停止全部 QQ / TIM（含应用分身）";
                            break;
                        case ACTION_SOFT_REBOOT_USERSPACE:
                            actionScript = "sync >/dev/null 2>&1 || true\n"
                                    + "(sleep 0.25; setprop ctl.restart zygote >/dev/null 2>&1 "
                                    + "|| setprop ctl.restart zygote64 >/dev/null 2>&1 "
                                    + "|| killall -9 zygote64 zygote >/dev/null 2>&1) &\n";
                            successToast = "✓ 正在软重启用户空间（免解安全 · 不丢临时 Root）...";
                            break;
                        case ACTION_FULL_REBOOT:
                            actionScript = "svc power reboot >/dev/null 2>&1 || reboot\n";
                            successToast = "正在完整重启手机以重载系统框架作用域...";
                            break;
                        default:
                            return;
                    }

                    boolean ok = runSuScript(actionScript);
                    if (ok) {
                        postToast(appCtx, successToast);
                    } else {
                        postToast(appCtx, "未获取到 Root 权限，请在 Root 管理器（Magisk / KernelSU / SukiSU / APatch 等）中授权 Nacht·零");
                    }
                } finally {
                    IN_FLIGHT.set(false);
                }
            }
        });
    }

    private static boolean runSuScript(String bodyScript) {
        Process proc = null;
        try {
            proc = new ProcessBuilder("su")
                    .redirectErrorStream(true)
                    .start();

            final Process activeProc = proc;
            Future<String> outFuture = IO_READER.submit(new Callable<String>() {
                @Override
                public String call() {
                    StringBuilder sb = new StringBuilder();
                    try (BufferedReader br = new BufferedReader(
                            new InputStreamReader(activeProc.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            sb.append(line).append('\n');
                        }
                    } catch (Throwable ignored) {
                    }
                    return sb.toString();
                }
            });

            String fullScript =
                    "if [ \"$(id -u 2>/dev/null)\" = \"0\" ]; then\n"
                    + "  echo \"" + ROOT_OK_TOKEN + "\"\n"
                    + "else\n"
                    + "  exit 13\n"
                    + "fi\n"
                    + bodyScript
                    + "\nexit 0\n";

            try (OutputStream os = proc.getOutputStream()) {
                os.write(fullScript.getBytes(StandardCharsets.UTF_8));
                os.flush();
            }

            boolean finished = proc.waitFor(15L, TimeUnit.SECONDS);
            String captured = "";
            try {
                captured = outFuture.get(2L, TimeUnit.SECONDS);
            } catch (Throwable ignored) {
            }

            if (captured != null && captured.contains(ROOT_OK_TOKEN)) {
                return true;
            }
            if (!finished) {
                proc.destroy();
                return false;
            }
            return proc.exitValue() == 0;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (proc != null) {
                try {
                    proc.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void postToast(final Context ctx, final String msg) {
        if (ctx == null || msg == null) return;
        MAIN_HANDLER.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show();
                } catch (Throwable ignored) {
                }
            }
        });
    }
}
