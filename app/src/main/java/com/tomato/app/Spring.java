/*
 * Portions derived from Kyant0/AndroidLiquidGlass
 * https://github.com/Kyant0/AndroidLiquidGlass
 * Upstream: Copyright 2025 Kyant, Apache-2.0
 *
 * 上游文件：app/src/commonMain/kotlin/com/kyant/backdrop/catalog/utils/DampedDragAnimation.kt
 * 移植内容：spring(dampingRatio, stiffness) 的 5 组参数与阻尼谐振子模型
 *
 * 修改声明（Apache-2.0 §4(b)）：本文件已作如下改动 ——
 *   Kotlin Animatable → 纯 Java 半隐式欧拉积分；加 4 亚步与 dt 限幅，防止高 stiffness 下发散
 *
 * 许可证全文见根目录 LICENSE；上游副本见 reference/liquid-glass/LICENSE。
 * 本文件及本项目主体：Copyright 2026 由混元4和杨浩哲共同创作
 * SPDX-License-Identifier: Apache-2.0
 */

package com.tomato.app;

/**
 * 弹簧数值积分 —— 对应 Compose 的 spring(dampingRatio, stiffness)。
 *
 * Compose 的 SpringSimulation 用的是单位质量的阻尼谐振子：
 *     x'' = -stiffness * (x - target) - 2*dampingRatio*sqrt(stiffness) * x'
 *
 * dampingRatio 的语义：
 *   1.0  = 临界阻尼，最快到达且不过冲
 *   <1.0 = 欠阻尼，**会过冲回弹** —— 这就是"Q弹"的来源
 *   >1.0 = 过阻尼，慢且不过冲
 *
 * 原项目用到的几组参数（照搬）：
 *   value         spring(1f, 1000f)   —— 位置，无回弹但要快
 *   velocity      spring(0.5f, 300f)  —— 速度，欠阻尼 → 会回弹
 *   pressProgress spring(1f, 1000f)   —— 按压进度
 *   scaleX        spring(0.6f, 250f)  —— 欠阻尼
 *   scaleY        spring(0.7f, 250f)
 *
 * 积分用半隐式欧拉（先更新速度再更新位置），在 stiffness 这么高时
 * 必须用足够小的 dt，否则会发散。外部按帧传入 dt（秒）。
 */
public final class Spring {

    private float value;
    private float target;
    private float velocity;
    private final float stiffness;
    private final float dampingRatio;
    private final float threshold;
    private boolean settled = true;

    public Spring(float initial, float stiffness, float dampingRatio, float threshold) {
        this.value = initial;
        this.target = initial;
        this.stiffness = stiffness;
        this.dampingRatio = dampingRatio;
        this.threshold = threshold;
    }

    public float getValue() {
        return value;
    }

    public float getTarget() {
        return target;
    }

    public float getVelocity() {
        return velocity;
    }

    public boolean isSettled() {
        return settled;
    }

    public void setTarget(float t) {
        if (t == target) return;
        target = t;
        settled = false;
    }

    /** 直接跳到某值并清零速度（拖拽时用） */
    public void snapTo(float v) {
        value = v;
        target = v;
        velocity = 0;
        settled = true;
    }

    public void addTo(float delta) {
        value += delta;
        target = value;
    }

    /**
     * 推进一步。
     *
     * @param dt 秒。外部必须限幅（如最大 1/60），否则高 stiffness 下会数值爆炸
     * @return 是否已静止
     */
    public boolean step(float dt) {
        if (settled) return true;
        // 亚步：stiffness=1000 时单步 16ms 会不稳，拆成多个小步
        int sub = 4;
        float h = dt / sub;
        float omega = (float) Math.sqrt(stiffness);
        float c = 2f * dampingRatio * omega;
        for (int i = 0; i < sub; i++) {
            float accel = -stiffness * (value - target) - c * velocity;
            velocity += accel * h;
            value += velocity * h;
        }
        if (Math.abs(value - target) < threshold && Math.abs(velocity) < threshold * 10f) {
            value = target;
            velocity = 0;
            settled = true;
        }
        return settled;
    }
}
