/*
 * Copyright 2026 由混元4和杨浩哲共同创作
 * SPDX-License-Identifier: Apache-2.0
 * 许可证全文见根目录 LICENSE。
 */

package com.tomato.app;

/**
 * 小番茄混淆 —— 算法内核（纯 Java，不依赖 Android）。
 *
 * 从原网页版逐行移植的 CPU 路径。所有算法都是可逆置换：
 *   对同一张图 encode 后再 decode，应得到逐字节相同的原图。
 *
 * 数据表示用 int[] ARGB_8888（Android Bitmap 的原生顺序 0xAARRGGBB），
 * 这样 copyPixel 是「一次 int 赋值」而不是 4 次 byte 赋值，比网页版更快。
 *
 * 一个容易踩的坑：原 JS 里大量 `>>> 0` 把结果转成无符号 32 位。
 * Java 的 int 位运算位模式与 JS 的 int32 一致，但「取值」不同 ——
 * 所以凡是把结果当**数值**用的地方（如 createRandom 最后除以 2^32），
 * 必须 & 0xFFFFFFFFL 转成 long 再运算，否则负数会算出负的随机数。
 */
public final class Shuffle {

    // ---------- 基础工具 ----------

    /** FNV-1a 32 位（对应 JS hashString） */
    public static int hashString(String value) {
        int hash = 0x811C9DC5;   // 2166136261
        for (int i = 0; i < value.length(); i++) {
            hash ^= value.charAt(i);
            hash *= 16777619;
        }
        return hash;
    }

    /**
     * JS 的 hashString 结尾是 `return hash >>> 0` —— **无符号 32 位**。
     * Java 的 int 是有符号的，位模式虽然一样，但凡是把 seed 当**数值**用的地方
     * （取模、字符串插值 `${seed}`），结果就完全不同：
     *   JS  `${seed}` → "3061000000"    Java `seed + ""` → "-1233967296"
     *   JS  seed % 9973 → 正数          Java 负数种子 → 负数余数
     *
     * 这正是"强混淆老版能解、新版解不开"的根因：strong/light/channel 含
     * channelMix（用 seed 取模算 rowShift），snake/zorder 含 pathOffset
     * （用 seed 拼字符串 + 取模），全都踩了这条。而 gilbert/block/password
     * 只把 seed 当 PRNG 的位模式用，位模式一致所以一直互通。
     *
     * 修复：所有数值语义统一走这两个函数；PRNG 仍用原始 int 位模式。
     */
    private static long u(int seed) {
        return seed & 0xFFFFFFFFL;
    }

    private static String us(int seed) {
        return Long.toString(u(seed));
    }

    /** mulberry32（对应 JS createRandom）。返回 [0,1) 的 double */
    public static double[] makeRandom(int seed) {
        // 用单元素数组承载可变状态，避免建对象
        final double[] holder = new double[1];
        holder[0] = 0;
        return new double[]{seed, 0};
    }

    /** mulberry32 的逐步实现：state 以 long 传递（保持无符号语义） */
    public static long randomStep(long state) {
        state = (state + 0x6d2b79f5L) & 0xFFFFFFFFL;
        long value = state;
        value = ((value ^ (value >>> 15)) * (value | 1)) & 0xFFFFFFFFL;
        value = (value ^ (value + (((value ^ (value >>> 7)) * (value | 61)) & 0xFFFFFFFFL))) & 0xFFFFFFFFL;
        return value;
    }

    /** 由 mulberry32 内部值得到 [0,1) */
    public static double randomValue(long value) {
        return ((value ^ (value >>> 14)) & 0xFFFFFFFFL) / 4294967296.0;
    }

    // ---------- 路径生成 ----------

    /** Gilbert 空间填充曲线（对应 makeGilbertCurve） */
    public static int[] makeGilbertCurve(int width, int height, int[] countOut) {
        int[] points = new int[width * height];
        int[] count = new int[]{0};
        if (width >= height) {
            gilbertWalk(points, count, width, 0, 0, width, 0, 0, height);
        } else {
            gilbertWalk(points, count, width, 0, 0, 0, height, width, 0);
        }
        countOut[0] = count[0];
        return points;
    }

    private static void gilbertWalk(int[] points, int[] count, int width,
                                    int x, int y, int ax, int ay, int bx, int by) {
        int widthLike = Math.abs(ax + ay);
        int heightLike = Math.abs(bx + by);
        int dax = Integer.signum(ax);
        int day = Integer.signum(ay);
        int dbx = Integer.signum(bx);
        int dby = Integer.signum(by);

        if (heightLike == 1) {
            for (int i = 0; i < widthLike; i++) {
                points[count[0]++] = y * width + x;
                x += dax;
                y += day;
            }
            return;
        }
        if (widthLike == 1) {
            for (int i = 0; i < heightLike; i++) {
                points[count[0]++] = y * width + x;
                x += dbx;
                y += dby;
            }
            return;
        }

        int ax2 = floorDiv(ax, 2);
        int ay2 = floorDiv(ay, 2);
        int bx2 = floorDiv(bx, 2);
        int by2 = floorDiv(by, 2);
        int width2 = Math.abs(ax2 + ay2);
        int height2 = Math.abs(bx2 + by2);

        if (2 * widthLike > 3 * heightLike) {
            if ((width2 % 2) != 0 && widthLike > 2) {
                ax2 += dax;
                ay2 += day;
            }
            gilbertWalk(points, count, width, x, y, ax2, ay2, bx, by);
            gilbertWalk(points, count, width, x + ax2, y + ay2, ax - ax2, ay - ay2, bx, by);
            return;
        }

        if ((height2 % 2) != 0 && heightLike > 2) {
            bx2 += dbx;
            by2 += dby;
        }
        gilbertWalk(points, count, width, x, y, bx2, by2, ax2, ay2);
        gilbertWalk(points, count, width, x + bx2, y + by2, ax, ay, bx - bx2, by - by2);
        gilbertWalk(points, count, width,
                x + (ax - dax) + (bx2 - dbx),
                y + (ay - day) + (by2 - dby),
                -bx2, -by2,
                -(ax - ax2), -(ay - ay2));
    }

    /** JS 的 Math.floor(a/b) 对负数是向 -∞ 取整，Java 的 / 是向 0 取整，必须区分 */
    private static int floorDiv(int a, int b) {
        int q = a / b;
        if ((a % b) != 0 && ((a < 0) != (b < 0))) q--;
        return q;
    }

    /** 蛇形扫描（对应 makeSnakePath） */
    public static int[] makeSnakePath(int width, int height) {
        int total = width * height;
        int[] points = new int[total];
        int index = 0;
        for (int y = 0; y < height; y++) {
            if (y % 2 == 0) {
                for (int x = 0; x < width; x++) points[index++] = y * width + x;
            } else {
                for (int x = width - 1; x >= 0; x--) points[index++] = y * width + x;
            }
        }
        return points;
    }

    /** Z-order / Morton 曲线（对应 makeZOrderPath） */
    public static int[] makeZOrderPath(int width, int height, int[] countOut) {
        int[] points = new int[width * height];
        int[] count = new int[]{0};
        int size = 1;
        while (size < width || size < height) size *= 2;
        zVisit(points, count, width, height, 0, 0, size);
        countOut[0] = count[0];
        return points;
    }

    private static void zVisit(int[] points, int[] count, int width, int height, int x, int y, int span) {
        if (x >= width || y >= height) return;
        if (span == 1) {
            points[count[0]++] = y * width + x;
            return;
        }
        int half = span / 2;
        zVisit(points, count, width, height, x, y, half);
        zVisit(points, count, width, height, x + half, y, half);
        zVisit(points, count, width, height, x, y + half, half);
        zVisit(points, count, width, height, x + half, y + half, half);
    }

    /** 保证路径是 0..total-1 的完整排列（对应 normalizePath） */
    public static int[] normalizePath(int[] points, int count, int total) {
        if (count == total) {
            boolean[] seen = new boolean[total];
            boolean valid = true;
            for (int i = 0; i < total; i++) {
                int p = points[i];
                if (p < 0 || p >= total || seen[p]) { valid = false; break; }
                seen[p] = true;
            }
            if (valid) return points;
        }
        int[] out = new int[total];
        boolean[] mark = new boolean[total];
        int n = 0;
        for (int i = 0; i < count; i++) {
            int p = points[i];
            if (p >= 0 && p < total && !mark[p]) { mark[p] = true; out[n++] = p; }
        }
        for (int i = 0; i < total; i++) if (!mark[i]) out[n++] = i;
        return out;
    }

    public static int[] getPath(String kind, int width, int height) {
        int total = width * height;
        if ("snake".equals(kind)) {
            return makeSnakePath(width, height);
        } else if ("zorder".equals(kind)) {
            int[] c = new int[1];
            int[] raw = makeZOrderPath(width, height, c);
            return normalizePath(raw, c[0], total);
        } else {
            int[] c = new int[1];
            int[] raw = makeGilbertCurve(width, height, c);
            return normalizePath(raw, c[0], total);
        }
    }

    /** 对应 pathOffset。seed 与 mixed 都必须按 JS 的无符号语义处理 */
    public static int pathOffset(int total, int seed, String salt) {
        int mixed = hashString(us(seed) + ":" + salt + ":" + total);
        long mod = u(mixed) % 9973;                 // 对应 (mixed % 9973)，mixed 是无符号
        double ratio = (mod + 1) / 9974.0;         // 对应 ((mixed % 9973) + 1) / 9974
        long v = Math.round((double) total * ratio) % total;
        if (v < 0) v += total;
        return (int) Math.max(1, v);
    }

    /**
     * 对应 buildPermutation（Fisher-Yates + mulberry32）。
     *
     * 有两种模式，由 {@code compatible} 决定：
     *
     * 【兼容模式 = 默认】必须精确复刻 JS 的双精度累加。
     *   老版网页的 createRandom 是：
     *       let state = seed >>> 0;
     *       state += 0x6d2b79f5;        // ← 双精度 Number 累加，**没有 >>> 0**
     *   state 一路增大不回绕。调用次数超过
     *       2^53 / 0x6d2b79f5 = 4,917,758
     *   时 double 无法精确表示整数，低位开始丢失，之后 PRNG 输出
     *   与"每步回绕"的正确实现**分叉**。
     *
     *   800 万像素的图（如 3265×2449）Fisher-Yates 要跑 7,995,984 次，
     *   最后 38.5% 的迭代落在分叉区 —— 置换表前 38.5% 索引两版不同，
     *   交叉解码就表现为「上半噪声、下半清晰」。
     *
     *   【更正一个曾经的错误结论】这只是两版 PRNG **序列不同**，
     *   不是"老版没打乱"。Fisher-Yates 只要 r ∈ [0,1) 就产生合法排列；
     *   实测 500 万像素下兼容模式仍是合法排列、固定点数量与随机排列
     *   期望（约 1 个）一致，并不存在"上三分之一接近明文"的泄漏。
     *
     * 【精确模式】标准 mulberry32，每步 `state = (state + K) >>> 0` 回绕。
     *   价值是**与标准实现一致、跨语言可复现、不依赖 JS 浮点怪癖**，
     *   不是补安全漏洞。但**大图上与老版不互通**
     *   （小图因未到分叉点，结果与兼容模式完全相同）。
     *
     * 【为什么用开关而不是直接修】修了就解不开用户手里那些老版混淆的旧图。
     *   默认兼容，想用标准算法时手动切到精确模式，并把配方码保存好。
     */
    public static int[] buildPermutation(int length, int seed, boolean compatible) {
        int[] order = new int[length];
        for (int i = 0; i < length; i++) order[i] = i;
        if (!compatible) {
            // 标准 mulberry32：state 每步回绕 32 位，永不丢精度
            long state = u(seed);
            for (int i = length - 1; i > 0; i--) {
                state = (state + 0x6d2b79f5L) & 0xFFFFFFFFL;
                long value = state;
                value = ((value ^ (value >>> 15)) * (value | 1)) & 0xFFFFFFFFL;
                value = (value ^ (value + (((value ^ (value >>> 7))
                        * (value | 61)) & 0xFFFFFFFFL))) & 0xFFFFFFFFL;
                double r = randomValue(value);
                int swapIndex = (int) Math.floor(r * (i + 1));
                if (swapIndex > i) swapIndex = i;
                int t = order[i];
                order[i] = order[swapIndex];
                order[swapIndex] = t;
            }
            return order;
        }

        // 兼容模式：照抄 JS 的精度退化。state 用 double 累加，
        // 取用时模拟 JS 的 ToInt32/ToUint32（截断浮点整数 → 取低 32 位）。
        double state = (double) u(seed);          // 对应 seed >>> 0
        for (int i = length - 1; i > 0; i--) {
            state += 0x6d2b79f5;                  // 双精度累加，不回绕（关键）
            int v = (int) (((long) state) & 0xFFFFFFFFL);
            v = (v ^ (v >>> 15)) * (v | 1);                    // Math.imul
            v = v ^ (v + ((v ^ (v >>> 7)) * (v | 61)));
            int out = v ^ (v >>> 14);
            double r = (double) (out & 0xFFFFFFFFL) / 4294967296.0;
            int swapIndex = (int) Math.floor(r * (i + 1));
            if (swapIndex > i) swapIndex = i;
            int t = order[i];
            order[i] = order[swapIndex];
            order[swapIndex] = t;
        }
        return order;
    }

    /** 默认兼容模式（老签名，供验证程序与旧调用使用） */
    public static int[] buildPermutation(int length, int seed) {
        return buildPermutation(length, seed, true);
    }

    // ---------- 各变换 ----------

    public interface Progress {
        void onProgress(double ratio);
    }

    /** 对应 applyPathShift */
    public static int[] applyPathShift(int[] source, int width, int height, String kind,
                                       String direction, int seed, int stage, Progress cb) {
        int total = width * height;
        int[] output = new int[total];
        int[] path = getPath(kind, width, height);
        int baseOffset;
        if ("gilbert".equals(kind)) {
            baseOffset = (int) Math.round(((Math.sqrt(5) - 1) / 2) * total);
        } else {
            baseOffset = pathOffset(total, seed, kind + ":" + stage);
        }
        int offset = Math.max(1, baseOffset % total);
        int step = Math.max(1, total >> 5);
        boolean enc = "encode".equals(direction);
        for (int i = 0; i < total; i++) {
            int fromPixel = path[i];
            int toPixel = path[(i + offset) % total];
            if (enc) output[toPixel] = source[fromPixel];
            else output[fromPixel] = source[toPixel];
            if (cb != null && (i % step) == 0) cb.onProgress((double) i / total);
        }
        return output;
    }

    /** 对应 applyPixelShuffle。只有它能让置换长度达到像素级、触发分叉阈值 */
    public static int[] applyPixelShuffle(int[] source, int width, int height,
                                          String direction, int seed,
                                          boolean compatible, Progress cb) {
        int total = width * height;
        int[] output = new int[total];
        int[] order = buildPermutation(total, seed, compatible);
        int step = Math.max(1, total >> 5);
        boolean enc = "encode".equals(direction);
        for (int p = 0; p < total; p++) {
            if (enc) output[order[p]] = source[p];
            else output[p] = source[order[p]];
            if (cb != null && (p % step) == 0) cb.onProgress((double) p / total);
        }
        return output;
    }

    /** 默认兼容模式 */
    public static int[] applyPixelShuffle(int[] source, int width, int height,
                                          String direction, int seed, Progress cb) {
        return applyPixelShuffle(source, width, height, direction, seed, true, cb);
    }

    /** 对应 makeBlocks —— 返回 [x,y] 交替的扁平数组，避免建大量小对象 */
    private static int[] makeBlocks(int width, int height, int blockSize) {
        int usableWidth = (width / blockSize) * blockSize;
        int usableHeight = (height / blockSize) * blockSize;
        int cols = usableWidth / blockSize;
        int rows = usableHeight / blockSize;
        int[] blocks = new int[cols * rows * 2];
        int k = 0;
        for (int y = 0; y < usableHeight; y += blockSize) {
            for (int x = 0; x < usableWidth; x += blockSize) {
                blocks[k++] = x;
                blocks[k++] = y;
            }
        }
        return blocks;
    }

    private static void copyBlock(int[] src, int[] out, int width, int bs,
                                  int fx, int fy, int tx, int ty) {
        for (int y = 0; y < bs; y++) {
            int fromRow = (fy + y) * width + fx;
            int toRow = (ty + y) * width + tx;
            for (int x = 0; x < bs; x++) {
                out[toRow + x] = src[fromRow + x];
            }
        }
    }

    /** 对应 applyBlockShuffle */
    public static int[] applyBlockShuffle(int[] source, int width, int height,
                                          String direction, int seed, int blockSize, Progress cb) {
        int[] output = new int[source.length];
        System.arraycopy(source, 0, output, 0, source.length);
        int[] blocks = makeBlocks(width, height, blockSize);
        int n = blocks.length / 2;
        int[] order = buildPermutation(n, seed);
        int step = Math.max(1, n >> 5);
        boolean enc = "encode".equals(direction);
        for (int i = 0; i < n; i++) {
            int sx = blocks[i * 2], sy = blocks[i * 2 + 1];
            int ti = order[i];
            int tx = blocks[ti * 2], ty = blocks[ti * 2 + 1];
            if (enc) copyBlock(source, output, width, blockSize, sx, sy, tx, ty);
            else copyBlock(source, output, width, blockSize, tx, ty, sx, sy);
            if (cb != null && (i % step) == 0) cb.onProgress((double) i / n);
        }
        return output;
    }

    /** 对应 applyChannelMix。ARGB int 上做通道轮转 */
    public static int[] applyChannelMix(int[] source, int width, int height,
                                        String direction, int seed, Progress cb) {
        int[] output = new int[source.length];
        // JS: Math.max(1, seed % Math.max(2, width - 1))，seed 是无符号 32 位。
        // 用有符号 int 取模会得到负数 → Math.max 把它压成 1，与老版完全不同。
        int rowShift = (int) Math.max(1L, u(seed) % Math.max(2L, (long) width - 1));
        int step = Math.max(1, height >> 5);
        boolean enc = "encode".equals(direction);
        for (int y = 0; y < height; y++) {
            int row = y * width;
            for (int x = 0; x < width; x++) {
                int shiftedX;
                if (enc) {
                    shiftedX = (x + rowShift + y) % width;
                } else {
                    shiftedX = (x - rowShift - y) % width;
                    if (shiftedX < 0) shiftedX += width;
                }
                int c = source[row + x];
                int a = c & 0xFF000000;
                int r = (c >> 16) & 0xFF;
                int g = (c >> 8) & 0xFF;
                int b = c & 0xFF;
                // encode: (R,G,B) -> (G,B,R)   decode: (R,G,B) -> (B,R,G)
                int out = enc ? (a | (g << 16) | (b << 8) | r)
                              : (a | (b << 16) | (r << 8) | g);
                output[row + shiftedX] = out;
            }
            if (cb != null && (y % step) == 0) cb.onProgress((double) y / height);
        }
        return output;
    }

    // ---------- 配方驱动 ----------

    public static final class Recipe {
        public String algorithm = "gilbert";
        public int rounds = 1;
        public String seedText = "";
        public int seed;
        /**
         * true = 兼容模式（默认）：复刻老版 mulberry32 的精度退化，与网页版互通。
         * false = 精确模式：标准 mulberry32，大图完整打乱，但大图与老版不互通。
         */
        public boolean compatible = true;

        public Recipe(String algorithm, int rounds, String seedText) {
            this(algorithm, rounds, seedText, true);
        }

        public Recipe(String algorithm, int rounds, String seedText, boolean compatible) {
            this.algorithm = algorithm;
            this.rounds = Math.max(1, Math.min(5, rounds));
            this.seedText = seedText == null ? "" : seedText;
            this.compatible = compatible;
            this.seed = hashString(algorithm + ":" + (this.seedText.isEmpty()
                    ? "xiaofanqie-default" : this.seedText));
        }
    }

    /** 对应 applyOneStage */
    public static int[] applyOneStage(int[] source, int width, int height,
                                      String direction, Recipe recipe, int stage, Progress cb) {
        // JS: hashString(`${recipe.seed}:${stage}:${recipe.seedText}`)
        // recipe.seed 必须用无符号十进制字符串，否则约半数算法种子对不上
        int seed = hashString(us(recipe.seed) + ":" + stage + ":" + recipe.seedText);
        switch (recipe.algorithm) {
            case "snake":
                return applyPathShift(source, width, height, "snake", direction, seed, stage, cb);
            case "zorder":
                return applyPathShift(source, width, height, "zorder", direction, seed, stage, cb);
            case "block":
                return applyBlockShuffle(source, width, height, direction, seed, 32, cb);
            case "channel":
                return applyChannelMix(source, width, height, direction, seed, cb);
            case "password":
                return applyPixelShuffle(source, width, height, direction, seed,
                        recipe.compatible, cb);
            case "light":
                if ("encode".equals(direction)) {
                    return applyChannelMix(
                            applyBlockShuffle(source, width, height, "encode", seed, 48, cb),
                            width, height, "encode", seed, null);
                }
                return applyBlockShuffle(
                        applyChannelMix(source, width, height, "decode", seed, cb),
                        width, height, "decode", seed, 48, null);
            case "strong":
                // JS 里是 hashString(`${seed}:block`)，seed 为无符号十进制字符串。
                // 用 Java 的 seed + "" 会带负号，三个子步骤的种子全错 ——
                // 这是 strong 完全不互通的主因。
                if ("encode".equals(direction)) {
                    int[] d = applyPathShift(source, width, height, "gilbert", "encode", seed, stage, cb);
                    d = applyBlockShuffle(d, width, height, "encode",
                            hashString(us(seed) + ":block"), 24, null);
                    d = applyChannelMix(d, width, height, "encode",
                            hashString(us(seed) + ":rgb"), null);
                    return applyPathShift(d, width, height, "zorder", "encode",
                            hashString(us(seed) + ":z"), stage, null);
                } else {
                    int[] d = applyPathShift(source, width, height, "zorder", "decode",
                            hashString(us(seed) + ":z"), stage, cb);
                    d = applyChannelMix(d, width, height, "decode",
                            hashString(us(seed) + ":rgb"), null);
                    d = applyBlockShuffle(d, width, height, "decode",
                            hashString(us(seed) + ":block"), 24, null);
                    return applyPathShift(d, width, height, "gilbert", "decode", seed, stage, null);
                }
            case "gilbert":
            default:
                return applyPathShift(source, width, height, "gilbert", direction, seed, stage, cb);
        }
    }

    /**
     * 完整流程（含轮数）。对应 runRecipe 的 CPU 分支。
     * stageIndex 在 encode 时是 round，decode 时倒序 —— 这是可逆的关键。
     */
    public static int[] run(int[] source, int width, int height, Recipe recipe,
                            String direction, Progress cb) {
        int rounds = Math.max(1, Math.min(5, recipe.rounds));
        int[] data = source;
        boolean enc = "encode".equals(direction);
        for (int round = 0; round < rounds; round++) {
            int stageIndex = enc ? round : (rounds - 1 - round);
            double base = (double) round / rounds;
            final double b = base;
            final int r = rounds;
            Progress wrapped = (cb == null) ? null : new Progress() {
                @Override
                public void onProgress(double p) {
                    cb.onProgress(b + p / r);
                }
            };
            data = applyOneStage(data, width, height, direction, recipe, stageIndex, wrapped);
        }
        if (cb != null) cb.onProgress(1.0);
        return data;
    }
}
