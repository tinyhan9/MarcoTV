// Copyright (C) 2026 tinyhan9
// SPDX-License-Identifier: GPL-3.0-only
//
// 本文件是本分支为 Marco TV（作者 Pilipala，https://github.com/Pilipala9919/MarcoTV，
// GPL-3.0-only）新增的适配层，不含上游代码。
package com.pilipala.tvhome;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.security.KeyPair;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 极光盒子 7X（BA002）默认桌面（HOME role）自愈。
 *
 * <p>固件的 {@code SkyworthConfig.filterHomeApp} 在 HOME 候选集合发生变化时会触发
 * {@code PackageManager} 的 “Result set changed, dropping preferred activity”，把已经
 * 选好的默认桌面记录直接丢掉；此时 HOME 会解析到 {@code ResolverActivity}，用户每按一次
 * HOME 都会看到选择框。系统选择框里的「始终」在这套固件上并不能把记录留下来（选择动作
 * 本身会再次触发 result-set 检查）。而 {@code com.skyworthdigital.skyottstats} 还会定时
 * 发 MAIN+HOME 隐式 Intent，所以弹框会「经常」出现。
 *
 * <p>本机（BA002 userdebug）的 5555 端口允许本机回环免密钥连接 shell，因此这里在检测到
 * HOME 解析变成 {@code ResolverActivity} 时，通过回环 ADB 执行
 * {@code cmd role add-role-holder android.app.role.HOME <包名>}，再用显式组件把本应用
 * 拉回前台。只处理「没有默认桌面」这一种情况：如果用户主动选了别的桌面，
 * {@link Ba002RelayPolicy#shouldRepairHomeResolution} 会返回 false，不会覆盖用户选择。
 */
final class Ba002RoleGuard {

    private static final String TAG = "MarcoTVBa002Role";
    private static final String HOME_ROLE = "android.app.role.HOME";
    /** 后台轮询时两次检查的最小间隔。 */
    static final long CHECK_INTERVAL_MS = 2_000L;
    /** 两次尝试修复之间的最小间隔，避免 ADB 端口不可用时高频重试。 */
    private static final long REPAIR_COOLDOWN_MS = 10_000L;

    private static final Object CHECK_LOCK = new Object();
    private static final Object REPAIR_LOCK = new Object();
    private static final AtomicBoolean checking = new AtomicBoolean(false);
    private static volatile long lastCheckAt;
    private static volatile long lastRepairAttemptAt = -REPAIR_COOLDOWN_MS;
    private static volatile String lastReason = "";

    private Ba002RoleGuard() { }

    /** 在后台线程检查一次；与已有检查互斥，并且默认 2 秒节流。 */
    static void requestCheck(Context context, String reason) {
        if (context == null) return;
        final Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        final long now = SystemClock.elapsedRealtime();
        synchronized (CHECK_LOCK) {
            if (!"resolver".equals(reason) && now - lastCheckAt < CHECK_INTERVAL_MS) return;
            lastCheckAt = now;
            lastReason = reason == null ? "" : reason;
        }
        if (!checking.compareAndSet(false, true)) return;
        Thread worker = new Thread(() -> {
            try {
                checkAndRepair(app, lastReason);
            } catch (Throwable e) {
                Log.w(TAG, "HOME role check failed", e);
            } finally {
                checking.set(false);
            }
        }, "MarcoTVBa002RoleGuard");
        worker.setDaemon(true);
        worker.start();
    }

    /** 当前 HOME 是否已经解析不到默认桌面（只看 ResolverActivity / 无结果）。 */
    static boolean needsRepair(Context context) {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            ResolveInfo ri = context.getPackageManager()
                    .resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
            String pkg = ri != null && ri.activityInfo != null ? ri.activityInfo.packageName : null;
            String activity = ri != null && ri.activityInfo != null ? ri.activityInfo.name : null;
            boolean repair = Ba002RelayPolicy.shouldRepairHomeResolution(
                    pkg, activity, context.getPackageName());
            if (repair) {
                Log.i(TAG, "HOME resolution lost: package=" + pkg + " activity=" + activity);
            }
            return repair;
        } catch (Throwable e) {
            Log.w(TAG, "resolve HOME failed", e);
            return false;
        }
    }

    /**
     * 检测到默认桌面丢失时，用本机回环 ADB（127.0.0.1:5555）重新授予 HOME role，
     * 并用显式组件把本应用拉回前台（顺手关掉已经出现的系统选择框）。
     */
    static boolean checkAndRepair(Context context, String reason) {
        if (context == null || !needsRepair(context)) return false;
        long now = SystemClock.elapsedRealtime();
        synchronized (REPAIR_LOCK) {
            if (now - lastRepairAttemptAt < REPAIR_COOLDOWN_MS) return false;
            lastRepairAttemptAt = now;
        }
        final String pkg = context.getPackageName();
        Log.i(TAG, "repairing HOME role via loopback ADB (" + reason + ")");
        try {
            File folder = new File(context.getNoBackupFilesDir(), "home-setup");
            if (!folder.isDirectory() && !folder.mkdirs()) {
                throw new IOException("cannot create " + folder);
            }
            KeyPair key = LocalAdbWire.key(folder);
            try (LocalAdbWire wire = new LocalAdbWire()) {
                wire.connectSilent("127.0.0.1", 5555, key);
                String out = wire.shell("cmd role add-role-holder " + HOME_ROLE + " " + pkg);
                Log.i(TAG, "role repair output: " + out);
                Thread.sleep(300L);
                if (!needsRepair(context)) {
                    Ba002BootRelay.resetHomeResolutionCache();
                    String started = wire.shell("am start -n " + pkg + "/." + "HomeActivity");
                    Log.i(TAG, "HOME role restored, start output: " + started);
                    return true;
                }
            }
        } catch (Throwable e) {
            Log.w(TAG, "loopback ADB repair failed (ADB port 5555 may be unavailable)", e);
        }
        return false;
    }
}
