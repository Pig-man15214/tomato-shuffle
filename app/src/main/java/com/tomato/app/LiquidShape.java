/*
 * Portions derived from Kyant0/AndroidLiquidGlass
 * https://github.com/Kyant0/AndroidLiquidGlass
 * Upstream: Copyright 2025 Kyant, Apache-2.0
 *
 * 上游文件：components/LiquidBottomTabs.kt 第 270–272 行形变公式
 * 移植内容：scaleX /= 1 - clamp(v*0.75)、scaleY *= 1 - clamp(v*0.25)
 *
 * 修改声明（Apache-2.0 §4(b)）：本文件已作如下改动 ——
 *   拉伸量取 |velocity| 使左右对称；方向改由支点偏移表达；纵向系数 0.33 → 0.8；抽为纯 Java 便于 JVM 验证
 *
 * 许可证全文见根目录 LICENSE；上游副本见 reference/liquid-glass/LICENSE。
 * 本文件及本项目主体：Copyright 2026 由混元4和杨浩哲共同创作
 * SPDX-License-Identifier: Apache-2.0
 */

package com.tomato.app;

/**
 * 液态滑块形变 —— **纯 Java、零 Android 依赖**，便于在 JVM 上验证左右对称性。
 *
 * 【为什么单独抽出来】原项目 LiquidBottomTabs.kt 的形变公式是：
 *     velocity = dampedDragAnimation.velocity / 10f
 *     scaleX /= 1f - (velocity * 0.75f).coerceIn(-0.2f, 0.2f)
 *     scaleY *= 1f - (velocity * 0.25f).coerceIn(-0.2f, 0.2f)
 * velocity 带符号（VelocityTracker 的手指速度），于是：
 *     往右 v>0 → scaleX /0.8 = ×1.25 拉长、scaleY ×0.8 压扁  → 明显"被拽出去"
 *     往左 v<0 → scaleX /1.2 = ×0.83 缩短、scaleY ×1.05 微鼓  → 只是"整体缩小"
 * 纵向系数只有横向的 1/3，0.05 的鼓起肉眼基本看不见，所以往左观感上
 * 永远只有"缩短"。用户实测反馈正是这个。
 *
 * 【本工程的改法：不照搬这一条】
 *   1. 拉伸量取 |velocity| —— **方向无关**，左右都拉长、都压扁
 *   2. 方向感交给**支点偏移**：往右拖时支点偏左（右端被拽长），
 *      往左拖时支点偏右（左端被拽长）。物理上更像液滴被拖走，
 *      而不是整块等比缩放
 *   3. Q 弹仍由欠阻尼速度弹簧（dampingRatio 0.5）提供：松手后速度
 *      过冲、来回几次，|v| 跟着呼吸 → 拉伸量来回震荡
 *
 * 原项目的"方向 → 拉/压"语义被改掉了，这是有意为之，README 里有说明。
 */
public final class LiquidShape {

    private LiquidShape() {}

    public static final class Result {
        public float scaleX;
        public float scaleY;
        /** 支点相对滑块宽度的比例，0=最左，1=最右 */
        public float pivotFrac;
        /** 0..1，供调用方按需加强亮边等 */
        public float intensity;
    }

    /** 与原项目一致的速度归一化与 clamp 上限 */
    private static final float MAX_STRETCH = 0.2f;
    private static final float PIVOT_SHIFT = 0.22f;

    public static Result compute(float velocity, float baseScaleX, float baseScaleY) {
        Result r = new Result();
        float v = velocity / 10f;
        float raw = Math.abs(v) * 0.75f;
        float stretch = Math.min(MAX_STRETCH, raw);          // 恒 ≥0
        r.intensity = stretch / MAX_STRETCH;                  // 0..1
        // 纵向压缩取横向的 0.8：满速时 scaleY ×0.84，与原项目
        // 「拉长 1.25 / 压扁 0.8」的观感接近。系数取太小会让形变
        // 只体现在横向上，扁胶囊上几乎看不出来。
        float squash = stretch * 0.8f;                        // 纵向压缩，恒 ≥0

        // 恒 ≥1：左右都被拉长；恒 ≤1：左右都被压扁
        r.scaleX = baseScaleX / (1f - stretch);
        r.scaleY = baseScaleY * (1f - squash);

        // 方向 → 支点。速度为 0 时回到正中，不会有残留偏移
        float dir = Math.signum(v);
        r.pivotFrac = 0.5f - PIVOT_SHIFT * dir * r.intensity;
        return r;
    }
}
