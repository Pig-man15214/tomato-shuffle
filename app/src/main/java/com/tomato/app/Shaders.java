/*
 * Portions derived from Kyant0/AndroidLiquidGlass
 * https://github.com/Kyant0/AndroidLiquidGlass
 * Upstream: Copyright 2025 Kyant, Apache-2.0
 *
 * 上游文件：backdrop/src/commonMain/kotlin/com/kyant/backdrop/internal/Shaders.kt
 * 移植内容：circleMap 圆映射、圆角矩形 SDF 及其梯度、7 通道色散
 *
 * 修改声明（Apache-2.0 §4(b)）：本文件已作如下改动 ——
 *   改为 AGSL 字符串并内联程序化背景函数 bg()；色散量改为正比于折射位移；移除 content.eval 真实背景采样路径；新增漂浮玻璃体
 *
 * 许可证全文见根目录 LICENSE；上游副本见 reference/liquid-glass/LICENSE。
 * 本文件及本项目主体：Copyright 2026 由混元4和杨浩哲共同创作
 * SPDX-License-Identifier: Apache-2.0
 */

package com.tomato.app;

/**
 * AGSL 着色器源码。
 *
 * 【折射公式】逐行来自 Kyant 的 AndroidLiquidGlass（Shaders.kt），未做改动：
 *     circleMap(x) = 1 - sqrt(1 - x*x)
 *     d    = circleMap(1 - (-sd)/refractionHeight) * refractionAmount
 *     grad = normalize(gradSdRoundedRect(...) + depthEffect * normalize(centeredCoord))
 *     refractedCoord = coord + d * grad
 *   色散 = 7 通道（red/orange/yellow/green/cyan/blue/purple）分别偏移后加权合成
 *
 * 【背景】原项目背景是一张图片；这里没有图片可采，改成程序化生成：
 *   三团流动光晕（给折射提供可辨识的大色块）+ 网格 + 波点（提供高频细节）。
 *   没有高频细节的话，折射扭曲和通透感都看不出来 —— 平滑渐变上做折射等于没做。
 *
 * 【为什么背景和折射放在同一个 shader】
 *   控件折射也可以用 setInputShader("content", bg) 嵌套实现，但嵌套 RuntimeShader
 *   的设备兼容性不确定。背景里那几个漂浮玻璃体本来就要循环多个 SDF，
 *   放同一个 shader 里单 pass 算完最稳，公式与 extern 版本完全一致。
 */
public final class Shaders {

    /** SDF 与梯度 —— 原样照搬 AGSL 版 RoundedRectSDF */
    private static final String SDF = ""
            + "float sdRoundedRect(float2 coord, float2 halfSize, float radius) {\n"
            + "    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));\n"
            + "    float outside = length(max(cornerCoord, 0.0)) - radius;\n"
            + "    float inside = min(max(cornerCoord.x, cornerCoord.y), 0.0);\n"
            + "    return outside + inside;\n"
            + "}\n"
            + "float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {\n"
            + "    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));\n"
            + "    if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {\n"
            + "        return sign(coord) * normalize(max(cornerCoord, 0.0) + float2(0.000001));\n"
            + "    } else {\n"
            + "        float gradX = step(cornerCoord.y, cornerCoord.x);\n"
            + "        return sign(coord) * float2(gradX, 1.0 - gradX);\n"
            + "    }\n"
            + "}\n"
            + "float circleMap(float x) {\n"
            + "    return 1.0 - sqrt(max(0.0, 1.0 - x * x));\n"
            + "}\n";

    /** 程序化背景函数（三团流动光晕 + 网格 + 波点），供 BACKDROP 与 BACKDROP_PLAIN 共用 */
    private static final String BG_FUNC = ""
            + "float3 bg(float2 uv, float2 aspect) {\n"
            + "    float2 p = (uv - 0.5) * aspect;\n"
            + "    float3 col = float3(0.055, 0.060, 0.085);\n"
            + "    float t = uTime * 0.06;\n"
            + "    float2 c1 = float2(sin(t * 1.1) * 0.34, cos(t * 0.9) * 0.26);\n"
            + "    float2 c2 = float2(cos(t * 0.8) * 0.42, sin(t * 1.3) * 0.30);\n"
            + "    float2 c3 = float2(sin(t * 0.6 + 2.0) * 0.28, cos(t * 0.7 + 1.0) * 0.34);\n"
            + "    float d1 = exp(-dot(p - c1, p - c1) * 3.2);\n"
            + "    float d2 = exp(-dot(p - c2, p - c2) * 2.6);\n"
            + "    float d3 = exp(-dot(p - c3, p - c3) * 4.0);\n"
            + "    col += float3(0.95, 0.25, 0.18) * d1 * 0.95;\n"
            + "    col += float3(0.15, 0.45, 0.95) * d2 * 0.80;\n"
            + "    col += float3(0.85, 0.35, 0.75) * d3 * 0.62;\n"
            + "    float2 g = abs(fract(uv * 24.0) - 0.5);\n"
            + "    col += float3(0.10, 0.11, 0.15) * smoothstep(0.42, 0.5, max(g.x, g.y));\n"
            + "    float2 g2 = abs(fract(uv * 6.0) - 0.5);\n"
            + "    col += float3(0.05, 0.055, 0.08) * smoothstep(0.46, 0.5, max(g2.x, g2.y));\n"
            + "    float2 duv = fract(uv * 11.0) - 0.5;\n"
            // AGSL 里 smoothstep 要求 edge0 < edge1，反向必须写成 1.0 - smoothstep(...)
            + "    float dots = 1.0 - smoothstep(0.10, 0.16, length(duv));\n"
            + "    col += float3(0.09, 0.10, 0.14) * dots;\n"
            + "    return col;\n"
            + "}\n";

    /**
     * 作为折射 content 的背景 —— **只算 bg()，不含漂浮玻璃体**。
     *
     * 【为什么单独一份，且不能是位图】
     *   1. 折射 shader 要 7 次 content.eval（七通道色散）。
     *      若 content 是完整的 BACKDROP，每次 eval 都要跑 5 个玻璃体，
     *      每个玻璃体内又有 7 次 bg() —— 一个卡片就是 7×36 ≈ 250 倍开销。
     *   2. 曾尝试把背景渲到离屏 Bitmap 再用 BitmapShader 当 content，
     *      但 new Canvas(bitmap) 是**软件渲染**的，
     *      RuntimeShader 无法在软件 Canvas 上绘制 → 首次绘制直接抛异常闪退。
     *      所以 content 只能是 RuntimeShader（硬件路径）。
     *
     * 结论：content 用这份"纯背景"，7 次 eval = 7 次 bg()，开销可接受，
     * 且玻璃体只是装饰，折射时看不到它不影响观感。
     */
    public static final String BACKDROP_PLAIN = ""
            + "uniform float2 uRes;\n"
            + "uniform float uTime;\n"
            + "\n"
            + BG_FUNC
            + "\n"
            + "half4 main(float2 coord) {\n"
            + "    float2 uv = coord / uRes;\n"
            + "    float2 aspect = float2(uRes.x / max(uRes.y, 1.0), 1.0);\n"
            + "    float3 col = bg(uv, aspect);\n"
            + "    return half4(col.r, col.g, col.b, 1.0);\n"
            + "}\n";

    /**
     * 全屏背景 + 漂浮液态玻璃体。
     * uniform: uRes(屏幕像素) uTime(秒)
     *          uH(折射高度 dp→px) uA(折射量 px，负=向内) uDepth uChroma uGrain uAlpha uAmp
     */
    public static final String BACKDROP = ""
            + "uniform float2 uRes;\n"
            + "uniform float uTime;\n"
            + "uniform float uH;\n"
            + "uniform float uA;\n"
            + "uniform float uDepth;\n"
            + "uniform float uChroma;\n"
            + "uniform float uGrain;\n"
            + "uniform float uAlpha;\n"
            + "uniform float uAmp;\n"
            + "\n"
            + BG_FUNC
            + SDF
            + "\n"
            // 注意：这里刻意**不用** out 参数的函数来算形状。
            // AGSL 对 out 形参的支持在不同 GPU 驱动上不一致，
            // 直接在循环内内联计算最稳，顺带省一次函数调用。
            + "half4 main(float2 coord) {\n"
            + "    float2 uv = coord / uRes;\n"
            + "    float2 aspect = float2(uRes.x / uRes.y, 1.0);\n"
            + "    float3 col = bg(uv, aspect);\n"
            + "    float t = uTime;\n"
            + "    for (int i = 0; i < 5; i++) {\n"
            + "        float fi = float(i);\n"
            + "        float2 center = float2(\n"
            + "            0.30 + 0.24 * fi + sin(t * 0.19 + fi * 2.1) * 0.05 * uAmp - 0.5,\n"
            + "            0.22 + 0.19 * fi + cos(t * 0.23 + fi * 1.3) * 0.06 * uAmp - 0.5);\n"
            + "        float2 hs = float2(0.13 + 0.028 * fi, 0.075 + 0.016 * fi);\n"
            + "        float radius = hs.y * 0.92;\n"
            + "        float2 pNorm = (uv - 0.5) * aspect - center;\n"
            + "        float sd = sdRoundedRect(pNorm, hs, radius);\n"
            + "        if (sd > 0.02) continue;\n"
            + "        float depthPx = -sd * uRes.y;\n"
            + "        if (depthPx >= uH) {\n"
            + "            float2 g0 = normalize(pNorm + float2(0.000001));\n"
            + "            float3 deep = bg(uv - g0 * uDepth * 0.004, aspect);\n"
            + "            float inset = step(sd, -0.0015);\n"
            + "            col = mix(col, deep, inset * uAlpha);\n"
            + "            continue;\n"
            + "        }\n"
            + "        sd = min(sd, 0.0);\n"
            + "        float norm = clamp(1.0 - (-sd * uRes.y) / max(uH, 0.0001), 0.0, 1.0);\n"
            + "        float dPx = circleMap(norm) * uA;\n"
            + "        float gradRadius = min(radius * 1.5, min(hs.x, hs.y));\n"
            + "        float2 grad = normalize(gradSdRoundedRect(pNorm, hs, gradRadius)\n"
            + "                + uDepth * normalize(pNorm + float2(0.000001)));\n"
            + "        float2 offPix = dPx * grad;\n"
            // 屏幕 y 向下，uv 的 v 向上，需要翻转
            + "        float2 off = float2(offPix.x, -offPix.y) / uRes;\n"
            + "        float2 refractedCoord = uv + off;\n"
            + "        float2 dispCoord = off * uChroma;\n"
            + "        float3 color = float3(0.0);\n"
            + "        float3 c;\n"
            + "        c = bg(refractedCoord + dispCoord, aspect);        color.r += c.r / 3.5;\n"
            + "        c = bg(refractedCoord + dispCoord * 0.667, aspect); color.r += c.r / 3.5; color.g += c.g / 7.0;\n"
            + "        c = bg(refractedCoord + dispCoord * 0.333, aspect); color.r += c.r / 3.5; color.g += c.g / 3.5;\n"
            + "        c = bg(refractedCoord, aspect);                     color.g += c.g / 3.5;\n"
            + "        c = bg(refractedCoord - dispCoord * 0.333, aspect); color.g += c.g / 3.5; color.b += c.b / 3.0;\n"
            + "        c = bg(refractedCoord - dispCoord * 0.667, aspect); color.b += c.b / 3.0;\n"
            + "        c = bg(refractedCoord - dispCoord, aspect);         color.r += c.r / 7.0; color.b += c.b / 3.0;\n"
            + "        float lum = dot(color, float3(0.299, 0.587, 0.114));\n"
            + "        color = mix(float3(lum), color, 0.86) + 0.03;\n"
            + "        float edge = 1.0 - smoothstep(0.0, 0.055, -sd);\n"
            + "        float rim = smoothstep(0.85, 1.0, edge);\n"
            + "        float spec = pow(max(grad.y, 0.0), 2.0) * rim * 0.55;\n"
            + "        color += float3(1.0) * spec;\n"
            + "        float inner = smoothstep(-0.030, -0.004, sd);\n"
            + "        color *= 1.0 - 0.16 * inner;\n"
            + "        float n = fract(sin(dot(coord, float2(127.1, 311.7))) * 43758.5453) - 0.5;\n"
            + "        color += n * uGrain;\n"
            + "        float a = (1.0 - smoothstep(-0.0015, 0.0015, sd)) * uAlpha;\n"
            + "        col = mix(col, color, clamp(a, 0.0, 1.0));\n"
            + "    }\n"
            + "    col *= 1.0 - 0.32 * length((uv - 0.5) * aspect);\n"
            + "    return half4(col.r, col.g, col.b, 1.0);\n"
            + "}\n";

    /**
     * 控件折射（卡片 / 滑块）。折射公式同原项目，但**不使用嵌套 content shader**。
     *
     * 【为什么放弃 content.eval 采样】
     *   试过两种 content 实现，都会崩，且是 GPU 驱动层的 native 崩溃，
     *   Java 的 try-catch 抓不到：
     *     1. 离屏 Bitmap + BitmapShader —— new Canvas(bitmap) 是软件渲染，
     *        RuntimeShader 在其上绘制直接抛异常
     *     2. 另一个 RuntimeShader 作为 input —— 嵌套 shader，驱动崩溃
     *
     * 【现在的做法】直接内置 bg() 函数，用 offset（卡片在窗口中的位置）
     *   把卡片坐标换算成屏幕坐标后算背景色。
     *   因为背景本来就是解析函数，算出来的与采样 content 得到的是**同一个值** ——
     *   这正是第一版能稳定运行的做法（玻璃体折射就是直接调 bg()）。
     *
     * 唯一差别：采样不到"漂浮玻璃体"（它们只在全屏背景 shader 里）。
     * 玻璃体本就是装饰，卡片浮在其上，视觉差异可忽略。
     *
     * 【alpha 恒为 1】形状交给 View 的 setClipToOutline 圆角裁剪，
     *   绕开 AGSL 输出是否 premultiplied 的歧义。
     */
    public static final String REFRACTION = ""
            + "uniform float2 uRes;\n"
            + "uniform float uTime;\n"
            + "uniform float2 size;\n"
            + "uniform float2 offset;\n"
            // 卡片的 scaleX/scaleY。滑块按下时会放大到 78/56，
            // 不补偿的话折射采样会错位到旧位置（表现为"背景没跟着滑块走"）
            + "uniform float2 uScale;\n"
            + "uniform float4 cornerRadii;\n"
            + "uniform float refractionHeight;\n"
            + "uniform float refractionAmount;\n"
            + "uniform float depthEffect;\n"
            + "uniform float chromaticAberration;\n"
            + "\n"
            + BG_FUNC
            + SDF
            + "\n"
            + "float radiusAt(float2 coord, float4 radii) {\n"
            + "    if (coord.x >= 0.0) { if (coord.y <= 0.0) return radii.y; else return radii.z; }\n"
            + "    else { if (coord.y <= 0.0) return radii.x; else return radii.w; }\n"
            + "}\n"
            + "\n"
            + "float3 sampleAt(float2 coordLocal) {\n"
            + "    float2 coordPx = coordLocal * uScale + offset;\n"
            + "    float2 uv = coordPx / uRes;\n"
            + "    float2 aspect = float2(uRes.x / max(uRes.y, 1.0), 1.0);\n"
            + "    return bg(uv, aspect);\n"
            + "}\n"
            + "\n"
            + "half4 main(float2 coord) {\n"
            + "    float2 halfSize = size * 0.5;\n"
            + "    float2 centeredCoord = coord - halfSize;\n"
            + "    float radius = radiusAt(coord, cornerRadii);\n"
            + "    float sd = sdRoundedRect(centeredCoord, halfSize, radius);\n"
            + "    if (-sd >= refractionHeight) {\n"
            + "        float3 c0 = sampleAt(coord);\n"
            + "        return half4(c0.r, c0.g, c0.b, 1.0);\n"
            + "    }\n"
            + "    sd = min(sd, 0.0);\n"
            + "    float d = circleMap(1.0 - -sd / refractionHeight) * refractionAmount;\n"
            + "    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));\n"
            + "    float2 grad = normalize(gradSdRoundedRect(centeredCoord, halfSize, gradRadius)\n"
            + "            + depthEffect * normalize(centeredCoord + float2(0.000001)));\n"
            + "    float2 refractedCoord = coord + d * grad;\n"
            // 色散：原项目这里乘的是 (centeredCoord.x * centeredCoord.y)/(halfSize.x*halfSize.y)，
            // 该式在 x=0 或 y=0 时恒为 0 —— 也就是卡片的整个十字中线附近完全没有色散，
            // 只有四个角才有，观感上就等于"没有色散"。
            // 改成与背景 shader 一致：色散量正比于折射位移（边缘处最大），
            // 这样整圈边缘都会出现彩虹分光，才是液态玻璃该有的样子。
            + "    float2 dispersedCoord = d * grad * chromaticAberration;\n"
            + "    float3 color = float3(0.0);\n"
            + "    float3 c;\n"
            + "    c = sampleAt(refractedCoord + dispersedCoord);\n"
            + "    color.r += c.r / 3.5;\n"
            + "    c = sampleAt(refractedCoord + dispersedCoord * (2.0 / 3.0));\n"
            + "    color.r += c.r / 3.5; color.g += c.g / 7.0;\n"
            + "    c = sampleAt(refractedCoord + dispersedCoord * (1.0 / 3.0));\n"
            + "    color.r += c.r / 3.5; color.g += c.g / 3.5;\n"
            + "    c = sampleAt(refractedCoord);\n"
            + "    color.g += c.g / 3.5;\n"
            + "    c = sampleAt(refractedCoord - dispersedCoord * (1.0 / 3.0));\n"
            + "    color.g += c.g / 3.5; color.b += c.b / 3.0;\n"
            + "    c = sampleAt(refractedCoord - dispersedCoord * (2.0 / 3.0));\n"
            + "    color.b += c.b / 3.0;\n"
            + "    c = sampleAt(refractedCoord - dispersedCoord);\n"
            + "    color.r += c.r / 7.0; color.b += c.b / 3.0;\n"
            + "    return half4(color.r, color.g, color.b, 1.0);\n"
            + "}\n";
}
