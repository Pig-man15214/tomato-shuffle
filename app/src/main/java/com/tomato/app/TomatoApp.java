/*
 * Copyright 2026 由混元4和杨浩哲共同创作
 * SPDX-License-Identifier: Apache-2.0
 * 许可证全文见根目录 LICENSE。
 */

package com.tomato.app;

import android.app.Application;
import android.content.SharedPreferences;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;

/**
 * 崩溃记录。
 *
 * 【为什么需要这个】
 *   前几版连续闪退，而我只能靠"打不打得开"这一个信号猜原因，连猜四次全错。
 *   真正的元凶其实是构造期一行渐变参数写错（半径传 0），
 *   但因为看不到堆栈，一直误判成 GPU shader 的问题。
 *
 *   装上这个之后，任何 Java 层未捕获异常都会写进
 *   /sdcard/Android/data/&lt;pkg&gt;/files/crash.txt，
 *   并且下次启动弹出来 —— 这样下次再出问题，能直接看到堆栈，不用再猜。
 *
 * 【局限】GPU 驱动层的 native 崩溃抓不到（连 try-catch 都拦不住）。
 *   那种情况只能靠现象推断。
 */
public class TomatoApp extends Application {

    private static final String PREFS = "crash";
    private static final String KEY_HAS = "has_crash";

    @Override
    public void onCreate() {
        super.onCreate();
        final Thread.UncaughtExceptionHandler prev =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(
                new Thread.UncaughtExceptionHandler() {
                    @Override
                    public void uncaughtException(Thread t, Throwable e) {
                        saveCrash(t, e);
                        getSharedPreferences(PREFS, MODE_PRIVATE)
                                .edit().putBoolean(KEY_HAS, true).apply();
                        if (prev != null) prev.uncaughtException(t, e);
                    }
                });
    }

    private void saveCrash(Thread t, Throwable e) {
        try {
            File dir = getExternalFilesDir(null);
            if (dir == null) dir = getFilesDir();
            File f = new File(dir, "crash.txt");
            PrintWriter pw = new PrintWriter(new FileWriter(f, false));
            pw.println("Thread: " + t.getName());
            pw.println("Time: " + System.currentTimeMillis());
            pw.println();
            e.printStackTrace(pw);
            Throwable c = e.getCause();
            while (c != null) {
                pw.println("\nCaused by:");
                c.printStackTrace(pw);
                c = c.getCause();
            }
            pw.close();
        } catch (Throwable ignored) {
            // 记录失败也不能影响主流程
        }
    }

    /** 上次是否崩过，以及堆栈内容（没有则 null） */
    public static String lastCrash(Application app) {
        SharedPreferences p = app.getSharedPreferences(PREFS, MODE_PRIVATE);
        if (!p.getBoolean(KEY_HAS, false)) return null;
        // 读一次就清掉，避免每次启动都弹
        p.edit().putBoolean(KEY_HAS, false).apply();
        try {
            File dir = app.getExternalFilesDir(null);
            if (dir == null) dir = app.getFilesDir();
            File f = new File(dir, "crash.txt");
            if (!f.exists()) return "(崩溃了但没有留下日志)";
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            java.io.FileInputStream fis = new java.io.FileInputStream(f);
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) > 0) bos.write(buf, 0, n);
            fis.close();
            String s = bos.toString("UTF-8");
            return s.length() > 1500 ? s.substring(0, 1500) + "\n…(已截断)" : s;
        } catch (Throwable ex) {
            return "(读取崩溃日志失败: " + ex + ")";
        }
    }
}
