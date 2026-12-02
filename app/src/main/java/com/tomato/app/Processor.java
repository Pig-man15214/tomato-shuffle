/*
 * Copyright 2026 由混元4和杨浩哲共同创作
 * SPDX-License-Identifier: Apache-2.0
 * 许可证全文见根目录 LICENSE。
 */

package com.tomato.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 批量图像处理器：4 路并行 + 全程落盘。
 *
 * 【为什么必须落盘】
 *   一张 1440×2560 的图解码成 ARGB_8888 是约 15MB。290 张全部留在内存 = 4.3GB，
 *   Android 单进程堆上限通常 256MB~1GB，必崩。
 *   所以：加载时就把原图写到缓存目录、只留缩略图；
 *         处理时逐张读入 → 变换 → 写出，随即回收 Bitmap。
 *   内存峰值恒定是「1 张原图 + 1 张结果 + 小缩略图」，与总张数无关。
 *
 * 【为什么按图片并行而不是按像素分片】
 *   这些算法都是**整图置换**（Gilbert 曲线、Z-order、分块…），
 *   目标位置由全局路径决定，切成条带会破坏置换关系，解不回去。
 *   只能一张图一个任务，4 路同时跑 4 张。
 */
public final class Processor {

    /** 与原网页一致的限制 */
    public static final long MAX_PIXELS = 8_000_000L;
    public static final int MAX_SIDE = 4000;

    public static final class Item {
        public String name;
        public File origFile;      // **原始文件字节**（缓存目录，未解码未重编码）
        public File outFile;       // 处理结果（缓存目录，保存/ZIP 时读它）
        public Bitmap thumb;       // 很小的缩略图，仅供列表显示
        public int srcW, srcH;     // 原始尺寸，供处理时算 inSampleSize
        public int rotation;       // EXIF 方向，处理时应用
        /** 原始 Uri 字符串：分批「添加图片」时用来跳过重复选择，移除单项时同步清掉 */
        public String sourceUri;
        public String status = "待处理";
        public String note = "";
        public long ms;
        public boolean failed;
    }

    public interface Callback {
        void onItemDone(int index, Item item);

        void onProgress(int done, int total);

        void onAllDone(int ok, int failed, long elapsedMs);
    }

    private static ExecutorService pool;
    private static File cacheRoot;

    private static synchronized ExecutorService pool() {
        if (pool == null || pool.isShutdown()) {
            int n = Math.min(4, Math.max(1, Runtime.getRuntime().availableProcessors() - 1));
            // 每路峰值 ≈ 3 份 8M 像素 buffer（px / out / res）≈ 96MB
            // —— src 在 getPixels 后立刻 recycle，不与它们同时存在。
            // 大批量时不能一味开 4 路，否则 512MB 堆也扛不住。
            // 留 64MB 给界面/缩略图/系统，其余按每路 96MB 估：
            //   256MB 堆 → 2 路，384MB → 3 路，512MB → 4 路
            long maxMem = Runtime.getRuntime().maxMemory();
            int byMem = (int) ((maxMem - 64L * 1024 * 1024) / (96L * 1024 * 1024));
            if (byMem > 0) n = Math.min(n, byMem);
            n = Math.max(1, n);
            pool = Executors.newFixedThreadPool(n);
        }
        return pool;
    }

    public static synchronized File dir(Context c, String sub) {
        if (cacheRoot == null) cacheRoot = new File(c.getCacheDir(), "shuffle");
        File d = new File(cacheRoot, sub);
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /** 清空缓存（退出或重新选图时调用），返回释放的字节数 */
    public static synchronized long clear(Context c) {
        long freed = 0;
        try {
            File root = new File(c.getCacheDir(), "shuffle");
            freed = deleteRecursively(root);
        } catch (Exception ignored) {
        }
        cacheRoot = null;
        return freed;
    }

    private static long deleteRecursively(File f) {
        long size = 0;
        if (f.isDirectory()) {
            File[] cs = f.listFiles();
            if (cs != null) {
                for (File c : cs) size += deleteRecursively(c);
            }
        } else if (f.isFile()) {
            size += f.length();
        }
        f.delete();
        return size;
    }

    /**
     * 导入一张图：**直接拷贝原始字节，不解码、不重编码**。
     *
     * 【为什么这样改】旧实现是
     *   解码全尺寸 Bitmap → createScaledBitmap → **PNG 无损压缩写盘** → 再缩一次做缩略图。
     * 问题有三，数量一多全暴露：
     *   1. PNG 对照片类像素要做 deflate，单张几百 ms~1s，290 张就是几分钟
     *   2. 解码后的 8M 像素 ARGB_8888 = 32MB，压成 PNG 后 10~20MB/张，
     *      290 张 = 3~6GB 磁盘，很容易写爆
     *   3. 全程在 onActivityResult 主线程同步跑 → ANR / 被系统杀掉
     *
     * 现在只是把 Uri 的字节流抄到缓存文件（零 CPU、零内存峰值、零损失），
     * 再单独解一张 96px 缩略图给列表用。真正的解码推迟到"开始处理"时做。
     *
     * 【文件名】加时间戳后缀，避免同名图片互相覆盖（旧实现的隐藏 bug）。
     */
    public static Item importUri(Context c, android.net.Uri uri, String name, int rot,
                                 android.content.ContentResolver cr) {
        Item item = new Item();
        item.name = name;
        item.rotation = rot;
        item.sourceUri = uri.toString();

        File f = new File(dir(c, "orig"),
                sanitize(name) + "_" + System.nanoTime() + ".img");
        java.io.InputStream is = null;
        java.io.OutputStream os = null;
        try {
            is = cr.openInputStream(uri);
            if (is == null) return null;
            os = new FileOutputStream(f);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
            os.flush();
        } catch (Exception e) {
            f.delete();
            return null;
        } finally {
            if (is != null) try { is.close(); } catch (Exception ignored) {}
            if (os != null) try { os.close(); } catch (Exception ignored) {}
        }
        item.origFile = f;

        // 只解一张小缩略图 —— 用 inSampleSize 让解码器直接给小图，
        // 不再"解全图再缩"，内存峰值从几十 MB 降到几百 KB
        try {
            BitmapFactory.Options b = new BitmapFactory.Options();
            b.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getAbsolutePath(), b);
            item.srcW = b.outWidth;
            item.srcH = b.outHeight;
            if (item.srcW <= 0 || item.srcH <= 0) {
                f.delete();
                return null;
            }
            int sample = 1;
            while (item.srcW / sample > 192 && item.srcH / sample > 192) sample *= 2;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            o.inPreferredConfig = Bitmap.Config.RGB_565;   // 缩略图省一半内存
            Bitmap t = BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            if (t == null) {
                f.delete();
                return null;
            }
            item.thumb = Bitmap.createScaledBitmap(t, 96, 96, true);
            if (item.thumb != t) t.recycle();
        } catch (Exception e) {
            f.delete();
            return null;
        }
        return item;
    }

    private static String sanitize(String name) {
        String s = name.replaceAll("[^A-Za-z0-9._\\-一-龥]", "_");
        if (s.length() > 60) s = s.substring(0, 60);
        return s.isEmpty() ? "image" : s;
    }

    /** 并行处理一批图：读文件 → 变换 → 写文件 → 回收，内存不累积 */
    public static void run(final Context c, final List<Item> items,
                           final Shuffle.Recipe recipe, final String direction,
                           final Callback cb) {
        final AtomicInteger done = new AtomicInteger(0);
        final AtomicInteger okCount = new AtomicInteger(0);
        final AtomicInteger failCount = new AtomicInteger(0);
        final int total = items.size();
        final long t0 = System.currentTimeMillis();
        final File outDir = dir(c, "out");

        List<Callable<Void>> tasks = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            final int index = i;
            final Item item = items.get(i);
            tasks.add(new Callable<Void>() {
                @Override
                public Void call() {
                    try {
                        item.status = "处理中";
                        long s = System.currentTimeMillis();

                        // origFile 现在是**原始字节**（可能 8000×6000），
                        // 必须先用 inSampleSize 降采样，否则一路就吃掉几十 MB，
                        // 4 路并行直接 OOM。
                        String path = item.origFile.getAbsolutePath();
                        BitmapFactory.Options bounds = new BitmapFactory.Options();
                        bounds.inJustDecodeBounds = true;
                        BitmapFactory.decodeFile(path, bounds);
                        int sw = bounds.outWidth, sh = bounds.outHeight;
                        if (sw <= 0 || sh <= 0) throw new Exception("无法读取原图");
                        int[] fit = fitSize(sw, sh);
                        int sample = 1;
                        while (sw / sample > fit[0] * 2 && sh / sample > fit[1] * 2) {
                            sample *= 2;
                        }
                        BitmapFactory.Options o = new BitmapFactory.Options();
                        o.inSampleSize = sample;
                        o.inPreferredConfig = Bitmap.Config.ARGB_8888;
                        Bitmap src = BitmapFactory.decodeFile(path, o);
                        if (src == null) throw new Exception("无法读取原图");

                        // 精确缩到目标尺寸（inSampleSize 只能取 2 的幂）
                        if (src.getWidth() != fit[0] || src.getHeight() != fit[1]) {
                            Bitmap s2 = Bitmap.createScaledBitmap(src, fit[0], fit[1], true);
                            if (s2 != src) src.recycle();
                            src = s2;
                        }
                        // EXIF 旋转：BitmapFactory 不会自动应用，导入时只记了角度，这里补上
                        if (item.rotation != 0) {
                            android.graphics.Matrix m = new android.graphics.Matrix();
                            m.postRotate(item.rotation);
                            Bitmap r = android.graphics.Bitmap.createBitmap(
                                    src, 0, 0, src.getWidth(), src.getHeight(), m, true);
                            if (r != src) src.recycle();
                            src = r;
                        }

                        int w = src.getWidth();
                        int h = src.getHeight();
                        int[] px = new int[w * h];
                        src.getPixels(px, 0, w, 0, 0, w, h);
                        src.recycle();          // 读入后立刻释放原图

                        int[] out = Shuffle.run(px, w, h, recipe, direction, null);

                        Bitmap res = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                        res.setPixels(out, 0, w, 0, 0, w, h);
                        String base = item.origFile.getName();
                        int dot = base.lastIndexOf('.');
                        if (dot > 0) base = base.substring(0, dot);
                        item.outFile = new File(outDir, base + "_out.png");
                        OutputStream os = new FileOutputStream(item.outFile);
                        if (!res.compress(Bitmap.CompressFormat.PNG, 100, os)) {
                            os.close();
                            res.recycle();
                            throw new Exception("写出失败");
                        }
                        os.flush();
                        os.close();

                        // 用结果刷新缩略图，让用户看到确实变了
                        Bitmap newThumb = Bitmap.createScaledBitmap(res, 96, 96, true);
                        res.recycle();          // 写盘后立刻释放结果
                        Bitmap old = item.thumb;
                        item.thumb = newThumb;
                        if (old != null && old != newThumb) old.recycle();

                        item.ms = System.currentTimeMillis() - s;
                        item.status = "已完成";
                        item.note = w + " x " + h;
                        okCount.incrementAndGet();
                    } catch (Throwable t) {
                        item.status = "失败";
                        item.note = String.valueOf(t.getMessage());
                        item.failed = true;
                        failCount.incrementAndGet();
                    }
                    int d = done.incrementAndGet();
                    if (cb != null) {
                        cb.onItemDone(index, item);
                        cb.onProgress(d, total);
                    }
                    if (d >= total && cb != null) {
                        cb.onAllDone(okCount.get(), failCount.get(),
                                System.currentTimeMillis() - t0);
                    }
                    return null;
                }
            });
        }

        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (Callable<Void> t : tasks) futures.add(pool().submit(t));
        } catch (Throwable t) {
            if (cb != null) cb.onAllDone(okCount.get(), total - okCount.get(), 0);
        }
    }

    /** 计算等比缩放后的尺寸（对应原版自动缩小规则） */
    public static int[] fitSize(int w, int h) {
        long pixels = (long) w * (long) h;
        double scale = 1.0;
        if (pixels > MAX_PIXELS) {
            scale = Math.sqrt((double) MAX_PIXELS / (double) pixels);
        }
        int maxSide = Math.max(w, h);
        if (maxSide * scale > MAX_SIDE) {
            scale = (double) MAX_SIDE / (double) maxSide;
        }
        if (scale >= 1.0) return new int[]{w, h};
        int nw = Math.max(1, (int) Math.floor(w * scale));
        int nh = Math.max(1, (int) Math.floor(h * scale));
        return new int[]{nw, nh};
    }

    public static void shutdown() {
        if (pool != null) pool.shutdownNow();
    }
}
