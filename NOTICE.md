# NOTICE — 归属与许可说明

## 本仓库主体代码

`app/`、`tools/` 下的代码与资源由本项目作者与协作者编写，
以 **Apache License 2.0** 授权（全文见根目录 [`LICENSE`](LICENSE)）。

```
Copyright 2026 由混元4和杨浩哲共同创作
```

仓库中**不包含**任何签名密钥、APK、JDK 或 Android SDK；
`tools/build_apk.py` 的签名配置全部走环境变量。

## 第三方：AndroidLiquidGlass 2.0.1

`reference/liquid-glass/` 收录了 Kyant 的 **AndroidLiquidGlass 2.0.1** 项目中
5 份 Kotlin 参考源码（`Shaders.kt`、`Lens.kt`、`Blur.kt`、`HighlightStyle.kt`、
`RenderEffect.kt`）及其上游 README，按该项目自带的 **Apache License 2.0** 提供。

- **上游仓库：<https://github.com/Kyant0/AndroidLiquidGlass>**
- **上游版权：Copyright 2025 Kyant**（见 `Shaders.kt` 文件头，按 §4(c) 原样保留）
- 完整许可证正文：[`reference/liquid-glass/LICENSE`](reference/liquid-glass/LICENSE)
- 上游 README：[`reference/liquid-glass/UPSTREAM-README.md`](reference/liquid-glass/UPSTREAM-README.md)

本项目的 AGSL 折射公式（圆映射、圆角矩形 SDF 梯度、7 通道色散）、弹簧阻尼参数
与液态按钮的表面样式思路逐行照搬自该项目的 shader / 动画实现；其中液态滑块的
形变公式做了对称性改写，说明见 `docs/DEVLOG.md`。

> 上述文件仅供对照阅读，不参与编译；应用运行时不链接、不打包任何上游代码。

## 修改声明（Apache-2.0 §4(b)）

`app/src/main/java/com/tomato/app/` 下 7 个派生文件的文件头带有**显著修改声明**，
列明对应的上游文件与具体改动：`Shaders.java`、`Spring.java`、
`LiquidSegmentedControl.java`、`LiquidShape.java`、`LiquidButtonView.java`、
`GlassCardView.java`、`GlassBackdropView.java`。
其余源文件带 `SPDX-License-Identifier: Apache-2.0` 标识。

## 参考：早期 WebView 版

`reference/webview-legacy/` 下两个文件是本项目早期 WebView 实现的主题与窗口代码，
随仓库提供，仅供 `tools/VerifyStatusBar.java` 做「老版状态栏为什么透明」的对照验证。
它是本项目自身的历史代码，不是第三方依赖。

## 署名

应用 `versionName` 为「由混元4和杨浩哲共同创作」。
