/*
 * Copyright 2026 由混元4和杨浩哲共同创作
 * SPDX-License-Identifier: Apache-2.0
 * 许可证全文见根目录 LICENSE。
 */

package com.tomato.app;

/**
 * 自适应文字对比度 —— **纯 Java 数学部分，不依赖 Android**。
 *
 * 从老版 WebView 工程里那套「按背景亮度切黑白字」搬过来，但这次不是
 * 拍一个 0.5 阈值，而是用 WCAG 相对亮度真正算对比度：
 *
 *   1. 取文字底下"有效表面色"（程序化背景 + 卡片/按钮玻璃层混合）
 *   2. 比较纯白与深墨哪个对比度更高 → 取更高者
 *   3. 按文字层级反推不透明度：主 7:1、次 ~6:1、弱/hint 4.5:1，
 *      用二分求"刚好达标"的最小混合量，而不是随手写 74% / 50%
 *   4. 彩色语义字（错误红、移除紫）保留色相，对比度不足才向黑白靠
 *
 * 这样整屏零描边、零投影，靠颜色本身就够清楚。
 *
 * 拆成不含 Android 依赖的类，是为了让 tools/VerifyAdaptiveText.java
 * 能在纯 JVM 上直接跑数学与背景镜像的逐值验证。
 */
public final class Contrast {

    private Contrast() {}

    public static final int WHITE = 0xFFFFFFFF;
    /**
     * 必须是**纯黑**。曾试过带蓝的 0xFF0B0E14，结果在相对亮度 ≈0.16 的
     * 那档背景上，白字 4.42:1、深字 4.16:1，两者都不到 AA 4.5 ——
     * 出现了一块"怎么选都不够清楚"的空档。只有 L=0 才能保证
     * 黑/白中至少一色恒 ≥4.58:1。
     */
    public static final int INK = 0xFF000000;

    /** 与给定颜色同 WCAG 亮度的中性灰：作为文字淡化的混合轴，避免被背景染色 */
    public static int neutralOf(int c) {
        float L = luminance(c);
        float srgb = L <= 0.0031308f ? L * 12.92f
                : (float) (1.055 * Math.pow(L, 1.0 / 2.4) - 0.055);
        int v = Math.round(Math.max(0f, Math.min(1f, srgb)) * 255f);
        return 0xFF000000 | (v << 16) | (v << 8) | v;
    }

    // ---------- WCAG ----------

    private static float chan(float c) {
        return c <= 0.04045f ? c / 12.92f
                : (float) Math.pow((c + 0.055) / 1.055, 2.4);
    }

    /** WCAG 相对亮度，输入 0xAARRGGBB，返回 0..1 */
    public static float luminance(int argb) {
        float r = chan(((argb >> 16) & 0xFF) / 255f);
        float g = chan(((argb >> 8) & 0xFF) / 255f);
        float b = chan((argb & 0xFF) / 255f);
        return 0.2126f * r + 0.7152f * g + 0.0722f * b;
    }

    /** WCAG 对比度，1..21 */
    public static float ratio(int a, int b) {
        float la = luminance(a), lb = luminance(b);
        float hi = Math.max(la, lb), lo = Math.min(la, lb);
        return (hi + 0.05f) / (lo + 0.05f);
    }

    /** t=0 返回 a，t=1 返回 b；alpha 一律 255（结果就是屏幕上实际看到的不透明色） */
    public static int mix(int a, int b, float t) {
        t = Math.max(0f, Math.min(1f, t));
        int ar = (a >> 16) & 0xFF, ag = (a >> 8) & 0xFF, ab = a & 0xFF;
        int br = (b >> 16) & 0xFF, bg = (b >> 8) & 0xFF, bb = b & 0xFF;
        int r = Math.round(ar + (br - ar) * t);
        int g = Math.round(ag + (bg - ag) * t);
        int bl = Math.round(ab + (bb - ab) * t);
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    /** 在给定背景上，纯白 / 深墨谁对比度高就选谁 */
    public static int bestText(int bg) {
        return ratio(bg, WHITE) >= ratio(bg, INK) ? WHITE : INK;
    }

    /**
     * 求最小混合量 t，使 mix(bg, fg, t) 与 bg 的对比度 >= target。
     * 若 fg 全量也达不到（例如中等灰底 + 目标 7:1），就返回 fg 本身 ——
     * 那已经是可达到的最优，不再硬凑。
     */
    public static int withMinContrast(int bg, int fg, float target) {
        if (ratio(bg, fg) < target) return fg;      // 全量都不够，直接给最强
        // 【关键】混合轴用"与背景同亮度的中性灰"，不是背景本身。
        // 直接从彩色背景混到白/黑会把背景的粉紫色相带进文字 ——
        // 那正是用户反复嫌的"字发灰、发脏"。中性轴上只有深浅变化。
        int nb = neutralOf(bg);
        float lo = 0f, hi = 1f;
        for (int i = 0; i < 16; i++) {
            float mid = (lo + hi) * 0.5f;
            if (ratio(bg, mix(nb, fg, mid)) >= target) hi = mid;
            else lo = mid;
        }
        return mix(nb, fg, hi);
    }

    /** desired 的 alpha 决定层级系数：hint(0.4)→0，主文字(1.0)→1 */
    public static float levelFor(int desired) {
        float a = ((desired >>> 24) & 0xFF) / 255f;
        return Math.max(0f, Math.min(1f, (a - 0.4f) / 0.6f));
    }

    /**
     * 目标对比度**随该背景能达到的上限自适应**：
     *   need = 4.5 + (ceiling − 4.5) × level
     * 若写死"次级必须 5.8:1"，在白字上限只有 4.6 的中等亮背景上就不可达，
     * 只能退化成纯白、层级消失。用相对量后，任意背景都仍有层次，且恒 ≥4.5。
     */
    public static float targetFor(int desired, float ceiling) {
        return Math.max(4.5f, 4.5f + (ceiling - 4.5f) * levelFor(desired));
    }

    private static boolean neutral(int c) {
        int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
        return Math.abs(r - g) < 24 && Math.abs(g - b) < 24 && Math.abs(r - b) < 24;
    }

    /**
     * 由"原本想设的颜色"算出该实际显示的颜色。
     *  - 白/灰系 → 映射到 bestText(表面色)，按层级达标
     *  - 彩色（错误红、移除紫）→ 保留色相，对比度不足才向 bestText 靠
     */
    public static int resolve(int surface, int desired, int chosen) {
        float target = targetFor(desired, ratio(surface, chosen));
        if (neutral(desired)) {
            // 主文字（原色不透明）保持纯白 / 纯墨，别为了"刚好 7:1"把它压成灰 ——
            // 用户之前明确嫌过字发灰发脏。次/弱文字才按目标对比度反推淡化量。
            if (((desired >>> 24) & 0xFF) >= 0xF0) return chosen;
            return withMinContrast(surface, chosen, target);
        }
        int opaque = desired | 0xFF000000;
        // 彩色语义字（错误红 / 移除紫）优先保色相：只要过 AA 4.5 就原样用。
        // 若沿用主文字那套"相对上限"目标，在暗底会要求接近纯白的对比度，
        // 把红色一路冲成白 —— 色相没了，错误提示也就没意义了。
        final float accentNeed = 4.5f;
        if (ratio(surface, opaque) >= accentNeed) return opaque;
        float lo = 0f, hi = 1f;
        for (int i = 0; i < 16; i++) {
            float mid = (lo + hi) * 0.5f;
            if (ratio(surface, mix(opaque, chosen, mid)) >= accentNeed) hi = mid;
            else lo = mid;
        }
        return mix(opaque, chosen, hi);
    }

    // ---------- 程序化背景的 Java 镜像 ----------
    // 与 Shaders.BG_FUNC 逐行对应（uTime 单位：秒）。
    // 背景本来就是解析函数，直接在 CPU 上重算比 GPU 回读 readPixels 便宜得多，
    // 也不会造成 GPU 同步停顿。

    private static float fract(float x) { return x - (float) Math.floor(x); }

    private static float smoothstep(float e0, float e1, float x) {
        float t = Math.max(0f, Math.min(1f, (x - e0) / (e1 - e0)));
        return t * t * (3f - 2f * t);
    }

    /** 返回 0..1（未 clamp 前可能 >1，对应 shader 里的高光叠加）的 RGB */
    public static float[] bg(float u, float v, float timeSec, float aspect) {
        float px = (u - 0.5f) * aspect;
        float py = (v - 0.5f);
        float r = 0.055f, g = 0.060f, b = 0.085f;
        float t = timeSec * 0.06f;

        float c1x = (float) Math.sin(t * 1.1) * 0.34f;
        float c1y = (float) Math.cos(t * 0.9) * 0.26f;
        float c2x = (float) Math.cos(t * 0.8) * 0.42f;
        float c2y = (float) Math.sin(t * 1.3) * 0.30f;
        float c3x = (float) Math.sin(t * 0.6 + 2.0) * 0.28f;
        float c3y = (float) Math.cos(t * 0.7 + 1.0) * 0.34f;

        float d1 = (float) Math.exp(-((px - c1x) * (px - c1x) + (py - c1y) * (py - c1y)) * 3.2);
        float d2 = (float) Math.exp(-((px - c2x) * (px - c2x) + (py - c2y) * (py - c2y)) * 2.6);
        float d3 = (float) Math.exp(-((px - c3x) * (px - c3x) + (py - c3y) * (py - c3y)) * 4.0);

        r += 0.95f * d1 * 0.95f; g += 0.25f * d1 * 0.95f; b += 0.18f * d1 * 0.95f;
        r += 0.15f * d2 * 0.80f; g += 0.45f * d2 * 0.80f; b += 0.95f * d2 * 0.80f;
        r += 0.85f * d3 * 0.62f; g += 0.35f * d3 * 0.62f; b += 0.75f * d3 * 0.62f;

        float gx = Math.abs(fract(u * 24f) - 0.5f);
        float gy = Math.abs(fract(v * 24f) - 0.5f);
        float grid = smoothstep(0.42f, 0.5f, Math.max(gx, gy));
        r += 0.10f * grid; g += 0.11f * grid; b += 0.15f * grid;

        float hx = Math.abs(fract(u * 6f) - 0.5f);
        float hy = Math.abs(fract(v * 6f) - 0.5f);
        float grid2 = smoothstep(0.46f, 0.5f, Math.max(hx, hy));
        r += 0.05f * grid2; g += 0.055f * grid2; b += 0.08f * grid2;

        float dx = fract(u * 11f) - 0.5f, dy = fract(v * 11f) - 0.5f;
        float dots = 1f - smoothstep(0.10f, 0.16f, (float) Math.sqrt(dx * dx + dy * dy));
        r += 0.09f * dots; g += 0.10f * dots; b += 0.14f * dots;

        return new float[]{r, g, b};
    }

    /** 3×3 邻域平均，把网格/波点这类高频细节平滑掉（文字看的是块级亮度） */
    public static int sampleBg(float u, float v, float timeSec, float aspect) {
        float sr = 0f, sg = 0f, sb = 0f;
        final float o = 0.018f;
        for (int iy = -1; iy <= 1; iy++) {
            for (int ix = -1; ix <= 1; ix++) {
                float[] c = bg(u + ix * o, v + iy * o, timeSec, aspect);
                sr += c[0]; sg += c[1]; sb += c[2];
            }
        }
        return 0xFF000000
                | (Math.round(Math.min(1f, sr / 9f) * 255f) << 16)
                | (Math.round(Math.min(1f, sg / 9f) * 255f) << 8)
                | Math.round(Math.min(1f, sb / 9f) * 255f);
    }
}
