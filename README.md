# 小番茄混淆 · 原生版

[![Platform](https://img.shields.io/badge/Android-13%2B%20(API%2033)-3DDC84)](https://developer.android.com/about/versions/13)
[![License: Apache-2.0](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE)

纯原生 Android 图片混淆工具：**零 WebView、零第三方依赖、零权限、零 Gradle**。
玻璃效果由 Android 的 AGSL `RuntimeShader` 直接渲染，不套网页、不套 Compose。

> `versionName`：`由混元4和杨浩哲共同创作`

---

## 功能

- **8 种混淆算法**：`block` / `snake` / `zorder` / `gilbert` / `channel` / `light` / `password` / `strong`，
  支持 1~3 轮与密码种子，配方码与早期网页版**逐像素互通**
- **配方码**：兼容老版 4 段格式，另可选「标准置换」模式（5 段，解决大图上 mulberry32 双精度分叉）
- **液态玻璃**：程序化背景 + 漂浮玻璃体 + 卡片/按钮折射 + 7 通道色散，
  玻璃 / 亚克力 / 关 三态切换
- **液态分段控件**：可长按拖动、Q 弹回弹、左右对称拉伸；按下时锁住页面滚动
- **自适应文字对比度**：按 WCAG 真算，深底白字 / 亮底黑字，零描边零投影
- **批量处理**：分批「添加图片」累积（绕开相册单次 100 张上限），
  零解码拷贝导入 + 按堆内存限流并发 + 一起打包 ZIP
- **自绘下拉控件**：不弹系统原生选择框
- **透明矢量启动图标**（带 adaptive 三层保底）

## 环境要求

| | |
|---|---|
| 设备 | Android 13+（API 33），AGSL `RuntimeShader` 的最低版本；Android 15 已实机验证 |
| 构建 | JDK 17、Android SDK `platforms/android-33` + `build-tools/33.0.1`、Python 3 |
| 验证 | Node.js（生成互通测试数据）、bash、`javac` |

仓库里**不含** JDK / SDK / 签名密钥 / APK，也不写死任何机器绝对路径。

## 构建

```bash
export JAVA_HOME=/path/to/jdk-17
export ANDROID_SDK_ROOT=/path/to/android-sdk
python3 tools/build_apk.py
```

输出：`app/build/outputs/apk/release/tomato-shuffle.apk`

流水线是 `aapt2 → javac → d8 → zipalign → apksigner`，不用 Gradle。

**签名**：未设置 `TOMATO_KEYSTORE` 时会在 `build/debug.jks` 自动生成一把开发用密钥
（已被 `.gitignore` 忽略）。要覆盖安装手机上已有的版本，必须指向原来那把 jks：

```bash
export TOMATO_KEYSTORE=/path/to/your.jks
export TOMATO_STORE_PASS=...   # 默认 tomato123
export TOMATO_KEY_PASS=...     # 默认 tomato123
export TOMATO_KEY_ALIAS=tomato # 默认 tomato
```

签名不一致时 Android 会拒绝覆盖安装 —— 换密钥等于换应用签名。

## 一键验证

```bash
bash tools/interop/run.sh
```

不需要 Android 设备，覆盖 12 组：

- 原网页 JS ↔ 原生 Java 双向逐像素互通（8 算法 × 1~3 轮 × 3 组尺寸，24/24 ×6）
- 3265×2449 真实大图双向互通、置换表一致性（含 800 万像素档）
- 置换模式开关、按压锁滚动、液态按钮参数对照、状态栏透明、透明图标
- 分批追加导入状态机、自适应文字 WCAG 数学、液态滑块左右对称 Q 弹

单项检查可以只跑一个 `tools/Verify*.java`（`javac` + `java`），不需要 Node.js。
`Contrast.java` 与 `LiquidShape.java` 刻意不含 Android 依赖，所以能在纯 JVM 上逐值验证。

## 目录结构

```
LICENSE                  Apache-2.0 全文
NOTICE.md                归属、上游地址与修改声明
app/src/main/           应用源码（Java）+ manifest + res
tools/build_apk.py      手工构建流水线
tools/Verify*.java      离线验证程序
tools/interop/          原网页 JS 算法镜像与互通测试数据
tools/stub/             验证用的 android.util.Base64 桩
reference/liquid-glass/ 上游 AndroidLiquidGlass 2.0.1 的 5 份 shader 参考 + Apache-2.0 许可证
reference/webview-legacy/ 早期 WebView 版的两个文件（仅供 VerifyStatusBar 对照）
docs/DEVLOG.md          逐轮迭代的开发记录（历史文档，命令以本 README 为准）
```

## 与上游项目的关系

折射公式（`circleMap`、SDF 梯度、7 通道色散）、弹簧参数与按压形变思路来自
**[Kyant0/AndroidLiquidGlass](https://github.com/Kyant0/AndroidLiquidGlass)**（参考版本 **2.0.1**，
Apache-2.0，Copyright 2025 Kyant），完整许可证见 [`LICENSE`](LICENSE)
与 `reference/liquid-glass/LICENSE`。

有一处**刻意没有照搬**：原项目 `LiquidBottomTabs.kt` 的形变把速度符号编进缩放系数，
往右拉长、往左缩短；本仓库改成拉伸量取 `|v|`、方向交给支点偏移，左右都 Q 弹。
理由与验证见 `docs/DEVLOG.md`。

本仓库主体同样采用 Apache-2.0；归属、上游地址与逐文件修改声明见
[NOTICE.md](NOTICE.md)。

## 已知限制

- AGSL 在个别 GPU 上可能编译失败：首次绘制异常会永久降级为静态渐变 / Canvas 玻璃，
  应用不会闪退
- 处理结果必须是 PNG 无损（噪声图有损压缩会解不回去），大图注意磁盘空间
- 导入缓存按原始字节落盘；相机 RAW（.dng/.cr2/...）Android `BitmapFactory` 解不了，
  需先转成 JPEG/PNG
- 单张图超过 800 万像素会先降采样，与「老版按原尺寸混淆」的图不互通
- 状态栏图标颜色、刘海机安全区等机型相关表现以真机为准

