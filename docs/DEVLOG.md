# 开发记录（DEVLOG）

> 本文是逐轮迭代写下的**历史记录**，部分早期描述已被后续修复覆盖，  
> 实际结构与命令以仓库根目录 `README.md` 为准。归档保留是为了说明  
> 每一处取舍的来龙去脉（尤其是那些真机上踩过的坑）。
>
> 上游参考项目：<https://github.com/Kyant0/AndroidLiquidGlass>（Apache-2.0，Copyright 2025 Kyant）。

纯原生 Android 应用，**没有 WebView**。玻璃效果由 Android 通过 AGSL RuntimeShader 直接渲染。

## 与 WebView 版的区别

|        | WebView 版         | 原生版                            |
| ------ | ----------------- | ------------------------------ |
| 渲染     | 网页 Canvas / WebGL | AGSL RuntimeShader（系统 GPU 直接画） |
| 图像算法   | JS + Web Worker   | Java + 4 线程                    |
| 包体     | ~550 KB           | **81 KB**                      |
| 内存峰值   | 受 WebView 进程限制    | 落盘架构，恒定「1 张图」                  |
| minSdk | 26                | **33**                         |

## 环境要求

- **minSdk 33（Android 13）** —— AGSL `RuntimeShader` 的最低版本。
- 低于 33 的设备装不上；若要兼容需另做非 AGSL 分支。

## 玻璃渲染

折射公式**逐行来自 Kyant 的 AndroidLiquidGlass**（`Shaders.kt`），未改动：

```
circleMap(x) = 1 - sqrt(1 - x*x)
d    = circleMap(1 - (-sd)/refractionHeight) * refractionAmount
grad = normalize(gradSdRoundedRect(...) + depthEffect * normalize(centeredCoord))
refractedCoord = coord + d * grad
色散 = 7 通道（red/orange/yellow/green/cyan/blue/purple）分别偏移后加权合成
```

**背景是程序化生成的**（三团流动光晕 + 网格 + 波点）。  
原项目背景是一张图片，可以直接采样；这里没有图可采，只能算出来。  
叠加高频细节（网格、波点）是必需的 —— 平滑渐变上做折射等于没做，看不出扭曲。

**两套预设**（右下角按钮循环切换：玻璃 → 亚克力 → 关）：

|      | 玻璃     | 亚克力   |
| ---- | ------ | ----- |
| 折射高度 | 20 dp  | 18 dp |
| 折射量  | −60 dp | −9 dp |
| 色散   | 1.0    | 0.25  |
| 噪点   | 0.018  | 0.055 |

## 渲染架构（已改为原项目同款）

原项目：`drawBackdrop` + `RenderEffect.createRuntimeShaderEffect(shader, "content")` →  
shader 里 `content.eval(coord)` 采样**真实背后内容**。

本工程：`RuntimeShader.setInputShader("content", content)`，效果等价，不依赖 Compose。

**关键：content 必须是 BitmapShader，不能是背景 RuntimeShader。**

折射 shader 要 7 次 `content.eval`（七通道色散）。若 content 是背景 RuntimeShader，  
每次 eval 都要跑完 `bg()` + 5 个玻璃体（玻璃体内又各有 7 次 `bg()`）≈ 36 次背景计算，  
一个卡片就是 7×36 ≈ 250 倍开销，十几个卡片直接卡死。

所以把背景渲到一张**半分辨率离屏 Bitmap**，用 `BitmapShader` 当 content ——  
eval 变成纹理采样。这也正是原项目的形态：它的背景本来就是位图，不是实时算的函数。

两个时序细节：

1. 卡片在布局阶段建好，但离屏副本要等首帧绘制后才存在 →  
   一次性注入会拿到 null 而永久降级。改用 **provider 模式**，卡片每帧自己取最新的。
2. 离屏降频更新（每 2 帧一次，背景动得很慢 t*0.06），  
   且只在内容真的换了才换新 BitmapShader 实例 —— 卡片靠"引用是否变化"决定是否重绑。

### 液态分段控件（移植 LiquidBottomTabs + DampedDragAnimation）

- 点 tab：先 press（胀大变形）→ 滑过去 → 位置逼近目标后才 release 恢复
- 按住滑块放大到 **78/56 ≈ 1.39**（原项目 pressedScale）
- 拖动跟手，松手吸附到最近 tab
- **Q 弹的两个来源**：
  1. 速度弹簧 dampingRatio=0.5（欠阻尼）→ 松手后速度过冲回弹
  2. 形变公式 `scaleX /= 1 - clamp(v*0.75, ±0.2)`、`scaleY *= 1 - clamp(v*0.25, ±0.2)`  
     → 快拖时横向拉长、纵向压扁  
     |  |  |  |  
     | --- | --- | --- |
- 整个容器随拖拽位移 `4dp * sign(f) * EaseOut(|f|)`（Compose 的 CubicBezier(0,0,0.58,1)）

弹簧参数与行为已用 `tools/VerifySpring.java` 离线验证：  
欠阻尼确会过冲、临界阻尼不过冲、高 stiffness 在 64ms 步长下不发散、形变不会除零。

### AGSL 兼容性处理

- `RuntimeShader` 构造包在 try-catch 里，AGSL 编译失败会降级为静态渐变，绝不白屏
- 刻意**不用 `out` 形参**算形状（不同 GPU 驱动支持不一致），全部内联
- 刻意**不用科学计数法** `1e-6`，写成 `0.000001`
- `smoothstep` 的 edge0 必须小于 edge1，反向一律写成 `1.0 - smoothstep(...)`
- 这傻子混元4有一次把圆角写成0度了，所以才有这么多兜底😅

## 混淆算法

`Shuffle.java`，从原网页的 CPU 路径逐行移植，8 种算法全在：

`gilbert` / `snake` / `zorder` / `block` / `channel` / `password` / `light` / `strong`

**已通过可逆性验证**（`tools/Verify.java`，纯 JVM 可跑）：  
8 种算法 × 7 种尺寸（含奇数、非 2 的幂、1×1）× 1~3 轮，encode 后 decode  
逐像素还原；密码模式下不同种子解不回（证明种子确实生效）；  
Gilbert / Z-order 路径校验为完整排列。

```bash
javac -d /tmp/vt app/src/main/java/com/tomato/app/Shuffle.java tools/Verify.java
java -cp /tmp/vt Verify
# => ALL PASS
```

### 移植时踩的坑

1. **`native` 是 Java 关键字**，包名不能叫 `com.tomato.native`
2. JS 的 `>>> 0` 是把结果当**无符号数**用。Java 位模式一致但取值不同，  
   凡把结果当数值用的地方（如 mulberry32 最后除以 2³²）必须 `& 0xFFFFFFFFL`
3. JS 的 `Math.floor(a/b)` 对负数向 −∞ 取整，Java 的 `/` 向 0 取整 ——  
   Gilbert 曲线里有负数除法，必须自己实现 `floorDiv`
4. 数据用 `int[]` ARGB 而非 `byte[]` RGBA，copyPixel 从 4 次赋值变 1 次

## 并发与内存

**4 线程，每张图一个任务。**

为什么不能按像素条带切分：这些算法都是**整图置换**，  
目标位置由全局路径决定，切条带会破坏置换关系，解不回去。

**全程落盘**（关键，否则大批量必崩）：

- 一张 1440×2560 的图解码成 ARGB_8888 约 15MB，290 张全留内存 = 4.3GB
- 加载时就把原图写入缓存目录，只留 96×96 缩略图
- 处理时：读文件 → 变换 → 写文件 → 立刻 `recycle()`
- 内存峰值恒定是「1 张原图 + 1 张结果 + 缩略图」，与总张数无关
- ZIP 打包从磁盘流式拷入，不把整张图读进内存

## 权限

**零权限。** 选图走系统 Photo Picker，写出走 MediaStore，都不需要存储权限。

## 构建

```bash
export JAVA_HOME=<你的 JDK 17>
export ANDROID_SDK_ROOT=<你的 Android SDK>
export TOMATO_KEYSTORE=<你的 jks>      # 可选，不设则自动生成开发用密钥
python3 tools/build_apk.py
```

aapt2 → javac → d8 → zipalign → apksigner 的手工流水线，不用 Gradle  
（机器内存小，Gradle daemon 容易被杀；且工程零第三方依赖）。

签名密钥**不入库**。开发时沿用同一把 `tomato.jks` 才能覆盖安装；  
换密钥后新包在已装旧版的设备上会报签名不一致。

## 未验证的部分

- **AGSL 在真机上的实际观感与能否编译**。沙盒里没有 GPU/模拟器，  
  只做了静态检查（括号平衡、无 out 形参、无科学计数法、smoothstep 方向）。  
  若 shader 编译失败会自动降级为静态渐变并 toast 提示 —— 届时把现象告诉我。
- 4 路并发在你机器上的实际加速比。

## 批量导入：零解码拷贝（重要）

早期实现在 `onActivityResult` 里逐张**同步**跑：  
`解码全尺寸 Bitmap → createScaledBitmap → PNG 无损压缩写盘 → 再缩一次做缩略图`。  
数量一多三个问题一起爆发：

|        | 旧                         | 新                         |
| ------ | ------------------------- | ------------------------- |
| 线程     | 主线程同步，290 张阻塞几分钟 → ANR    | 2 路后台 + 进度节流刷新            |
| 单张 CPU | PNG deflate 0.3~1s        | 仅 64KB 缓冲字节拷贝             |
| 单张内存峰值 | 30~60MB（raw + scaled 并存）  | <1MB                      |
| 中间文件   | PNG 约 10~~20MB/张 → 3~~6GB | 原始 JPEG 字节 ≈5MB/张 → 1.4GB |

新流程 `Processor.importUri()`：把 Uri 字节流**原样**拷到缓存文件（零损失、零 CPU），  
再用 `inSampleSize` 单独解一张 96px 缩略图。真正的解码推迟到"开始处理"时，  
并在那里按 `fitSize()` 做 `inSampleSize` 降采样 + 精确缩放 + EXIF 旋转。

配套修复：

- 文件名加纳秒时间戳，避免同名图互相覆盖（旧隐藏 bug）
- `outFile` 也用唯一 basename（同名图结果不再互相覆盖）
- ZIP 条目用 `HashSet` 给重名加序号，否则 `ZipException: duplicate entry` 打包直接失败
- 缩略图在 `clearAll()` 里显式 `recycle()`
- 处理并发数按 `maxMemory` 限流：留 64MB 余量、每路按 96MB 估  
  （256MB 堆→2 路，512MB 堆→4 路），避免 4 路 × 96MB 直接 OOM

**注意**：处理结果 `outFile` 必须 PNG 无损 —— 混淆后像素是伪随机噪声，  
JPEG/WebP 有损会破坏置换，解不回去。所以批量 ZIP 条目固定 `.png`，  
且噪声 PNG 几乎压不动（8M 像素 ≈30MB/张），大批量请先确认磁盘空间。

验证：`tools/VerifyImport.java`（并发顺序、重名处理、规模估算）。

## 与老版网页的逐像素互通（曾严重不兼容）

**症状**：strong / light / channel 的混淆图，老版网页能解开，原生版解不开；  
snake / zorder 部分轮数也不行；gilbert / block / password 一直正常。

**根因**：JS 的 `hashString` 结尾是 `return hash >>> 0` —— **无符号 32 位**。  
Java 的 `int` 是有符号的。两者**位模式相同**，所以凡是把 seed 当 PRNG 位模式  
用的地方（Fisher-Yates / mulberry32）结果一致；但把 seed 当**数值**用的地方全错：

| 用法                            | JS             | Java（修复前）         |
| ----------------------------- | -------------- | ----------------- |
| `${seed}` 字符串插值               | `"3061000000"` | `"-1233967296"`   |
| `seed % 9973`                 | 正数             | 负余数               |
| `seed % (width-1)` → rowShift | 1..width-2     | 被 `Math.max` 压成 1 |

受影响位置：

- `pathOffset`：`hashString(`${seed}:${salt}:${total}`)` + 取模 → snake / zorder
- `applyChannelMix` 的 rowShift → channel / light / strong
- `strong` 三个子步骤的 `hashString(`${seed}:block/:rgb/:z`)` → 种子全错

gilbert 的 offset 用黄金比例常数、block / password 只把 seed 喂给 PRNG，  
所以一直互通 —— 也正因如此这个 bug 藏了很久。

**修复**：`Shuffle.java` 增加 `u(int)`（转 0..2^32-1 的 long）与 `us(int)`  
（无符号十进制字符串），所有取模与字符串插值统一走它们；PRNG 仍用原始  
int 位模式，不变。

**验证**（`bash tools/interop/run.sh`）：  
用原网页 `index.html` 里抠出的算法段在 Node 里跑，与 Java 做**双向**逐像素比对：

- 方向一：JS encode → Java decode == 原图
- 方向二：Java encode → JS decode == 原图
- 覆盖 8 种算法 × 1~3 轮 × 3 组尺寸（13×9 / 127×91 / 37×29 带透明像素）

修复前 **11/24**，修复后 **72/72（3 组 × 双向 24）**。

**注意**：用「修复前的原生版」混淆出来的图，种子既不同于老版也不同于修复版，  
两版都解不开。那种图需要先用旧版解回，或重新混淆。

## 大图互通：mulberry32 的双精度累加（"解出一半"的真凶）

**症状**：密码像素 + 密码 123456 + 3265×2449 大图，  
老版混淆→新版解、新版混淆→老版解，都只还原下半部分（上半是噪声）；  
但同版本内部互解完全正常。小图则两版完全互通。

**根因**：老版网页的 `createRandom`（mulberry32）是：

```js
let state = seed >>> 0;
return () => {
  state += 0x6d2b79f5;          // ← 双精度 Number 累加，**没有 >>> 0**
  ...
};
```

`state` 一路增大不回绕。当调用次数超过

```
2^53 / 0x6d2b79f5 = 4,917,758
```

double 无法再精确表示整数，低位开始丢失，之后 PRNG 输出  
与"每步回绕 32 位"的标准实现**分叉**。

3265×2449 = 7,995,985 像素，Fisher-Yates 要跑 7,995,984 次，  
最后 **38.5%** 的迭代落在分叉区 —— 置换表前 38.5% 的索引两版不同。  
像素索引是 `y*width+x` 线性递增，所以表现为**上半噪声、下半清晰**，  
与截图里那条水平分界线完全吻合。

我之前的 Java 版写的是标准 mulberry32（`state = (state + K) & 0xFFFFFFFF`），  
小图（< 491 万像素）两版结果相同，所以互通测试全绿；  
大图才暴露，而且"解出一半"这种部分正确极具迷惑性。

**修复**：为了与老版互通，只能**照抄这个精度特性** ——  
`Shuffle.buildPermutation()` 改用 `double state` 累加，  
取用时模拟 JS 的 ToInt32/ToUint32（截断浮点整数 → 取低 32 位）。  
小尺寸结果与原来完全一致，不改任何行为。

**更正一个曾写错的结论**（2026-11-03 实测后修正）：  
分叉只是**两版 PRNG 序列不同**，不是"老版没打乱"。  
Fisher-Yates 只要 `r ∈ [0,1)` 就产生合法排列；实测 500 万像素下  
兼容模式仍是合法排列、固定点 2 个（随机排列期望约 1 个），  
PRNG 在分叉区前 20000 次输出也全部互不相同。  
所以**不存在"上三分之一接近明文"的安全泄漏**。  
之前把它说成安全隐患是错的，特此更正。

## 置换模式开关（默认兼容）

|               | 兼容模式（默认）           | 标准置换               |
| ------------- | ------------------ | ------------------ |
| PRNG          | 复刻 JS 双精度退化        | 标准 mulberry32，每步回绕 |
| 小图（< 491 万像素） | 两模式**结果相同**，都与老版互通 | 同左                 |
| 大图            | 与网页版互通             | **不与网页版互通**        |
| 配方码           | 4 段，与老版逐字一致        | 5 段，末段 `x`         |

开关在配方码卡片里。**默认兼容**，因为直接修会解不开用户手里  
那些老版混淆的旧图。标准置换的价值是「与标准实现一致、跨语言可复现、  
不依赖 JS 浮点怪癖」，**不是补安全漏洞**（见上）。

**模式位必须进配方码**：不写进去，用户关掉 App 再打开就不知道  
该用哪个模式解，大图上猜错就是"解出一半噪声"。  
所以：

- 精确模式的码带第 5 段 `.x`，老版 `parseRecipeCode` 严格要求 4 段会拒绝——  
  这是有意的，老版本来就解不开精确模式的大图
- 模式随「应用配方码」恢复，并存进 SharedPreferences
- 顺带修了空种子配方码：Java `split("\\.")` 默认丢尾部空段，  
  `"XFQ1.gilbert.1."` 会变成 3 段被判无效；改用 `split("\\.", -1)`

验证：`tools/VerifyMode.java`（阈值两侧分叉、两种模式都是合法排列、  
精确模式可逆、配方码 4/5 段与空种子 round-trip）。  
编译需要 `tools/stub/android/util/Base64.java` 这个 JVM 替身。

**验证**（`bash tools/interop/run.sh`）：

- 小尺寸双向逐像素互通：8 算法 × 1~3 轮 × 3 组尺寸 → 24/24 × 6
- **真实大图**：3265×2449、密码 123456、password 1 轮，  
  JS encode → Java decode = 0/7,995,985 差异；  
  Java encode → JS decode = 0/31,983,940 差异字节
- 置换表校验：117 / 100 万 / 500 万 / 799.6 万像素 × 2 种子 → 8/8

## 只有单/批量分段控件长按时不翻页

**症状**：按住顶部模式切换（长按会放大、可拖动）时，手抖一下页面就往下滚，  
按压还被取消。

**范围很重要**：只有这个**可长按拖动**的控件需要锁。普通按钮、主按钮、  
下拉选项框、列表移除都是**纯点击**，按住时应该能照常翻页 —— 用户明确要求  
保持默认行为，不要给它们加任何 touch 拦截。曾有一版把锁挂到全部控件上，  
是过度修改，已全部撤销。

**根因**：控件在 `ScrollView` 里。`ScrollView.onInterceptTouchEvent` 在 MOVE  
超过 `touchSlop` 就抢走事件开始滚动，同时给子控件发 `ACTION_CANCEL`。  
子控件在 DOWN 返回 true 并不能阻止父容器在后续 MOVE 拦截。

**修法**：全部收在 `LiquidSegmentedControl` 内部，`MainActivity` 一行不动。  
DOWN 时沿父链 `requestDisallowInterceptTouchEvent(true)`，按压期间祖先不得  
拦截（MOVE 正好全部归控件用于拖动滑块）；UP/CANCEL 恢复 false。

**防锁死兜底**（都局部在控件内，不涉及全局）：

1. `ACTION_CANCEL` 单独处理 —— 顺带修了旧 bug：CANCEL 坐标不可信，  
   以前拿它算目标 tab 会误选；现在弹回当前选中项
2. `onDetachedFromWindow()` 解锁
3. `onWindowVisibilityChanged()` 非 VISIBLE 时解锁 —— 切后台可能收不到 UP/CANCEL

验证：`tools/VerifyTouchGuard.java`，除了检查分段控件的锁/解锁配对，还做  
**负向检查**：`MainActivity` 不得出现 `setOnTouchListener`、  
`requestDisallowInterceptTouchEvent`、全局 `onResume` 清锁等任何痕迹，  
并推演"纯点击按钮按住后滑动 → 父容器照常翻页"。已并入 `tools/interop/run.sh`。  
真机手势仍需用户验收。

## 静态按钮改成示例同款液态玻璃

**症状**：界面里那些普通按钮（混淆/解混淆/保存/打包/选择图片…）看着像塑料板，  
和示例 App `ButtonsContent.kt` 里的 Liquid Button 差别明显。

**差别在哪**（旧实现只是 `GradientDrawable`）：

|    | 旧按钮          | 示例 LiquidButton                               |
| -- | ------------ | --------------------------------------------- |
| 形状 | 11dp 小圆角矩形   | `Capsule()` 全圆角                               |
| 材质 | 半透明纯色 + 一条描边 | 真折射：`blur(2dp) + lens(12dp, 24dp)`            |
| 表面 | 固定白 10%      | Transparent / Surface(白30%) / Tinted(Hue+75%) |
| 高光 | 无            | `HighlightStyle.Plain` 白 38%                  |
| 按压 | 无            | `1 + 4dp/height` 放大 + 白 8% 光晕                 |

**实现**：新增 `LiquidButtonView extends TextView`，复用  
`GlassCardView.shared()` 那份已编译的 AGSL（同一套 Kyant 折射公式），  
只把参数换成示例的薄透镜 `12dp / 24dp`，并把  
`refractionAmount` 传**负值**（示例 `lens()` 内部取 `-amount`，向内折射）。  
返回类型仍是 `TextView`，所有调用点（`setText` / `setEnabled` / `setAlpha`）不变。


样式按语义分配：普通按钮 = **Transparent**（纯折射 + 白亮边），  
主按钮「选择图片」= **Tinted 0xFF0088FF**（示例同款蓝，Hue 混合 + 75% 覆盖）。

**两个连带修复**：

- `GlassCardView` 注册表从 `WeakReference<GlassCardView>` 放宽为  
  `WeakReference<View>`，按钮也跟着背景动画/滚动重绘 ——  
  否则按钮里的折射会停在旧位置（和卡片当初同一个 bug）
- `shared()` 改为 package-private 供按钮复用，避免同一份 AGSL 编译两次

**范围控制**：只换 `button()` / `primaryButton()` 两处。下拉、分段控件、  
卡片、右下角特效开关、列表移除、3 个输入框背景一律不动。  
按下动效走 `setPressed` + `ValueAnimator`，**不注册 OnTouchListener、  
不改父容器拦截**，所以按住按钮仍可正常翻页（见上一节）。

验证：`tools/VerifyLiquidButton.java`（示例参数逐项对照 + 范围负向检查），  
已并入 `tools/interop/run.sh`。真机观感仍需用户验收。

## 按钮按下放大被裁 / 高光过曝成白块

**症状**：按住按钮放大时，上下变大的部分被切平；同时那一块出现一大团  
"比按钮还宽"的硬核白光。

**这两个现象其实是同一个 bug 的两面**：

1. `scroll` 和 `content` 早就设了 `clipChildren=false`，但按钮的**直接父容器**  
   （`recipeBtns` / `row1` / `row2` / `row()`）都是 `wrap_content` 的  
   LinearLayout，高度刚好等于按钮 44dp，`clipChildren` 默认 true。  
   放大后超出的**上下**被裁掉；**左右**因为父容器足够宽而保留 →  
   变成"上下切平、左右鼓出"的扁块。
2. 按下柔光用了 `BlendMode.PLUS`（示例是亮色壁纸，需要"加亮"；我们深色  
   背景下直接过曝），加上径向光晕半径 `min(w,h)*1.5` 铺满整块、  
   亮边白 38% + 顶部高光叠加 —— 于是那块被裁扁的区域成了一整团白光。

**修复**：

- `LiquidButtonView.onAttachedToWindow()` 沿父链逐级关掉  
  `clipChildren` / `clipToPadding`（不改卡片的 `clipToOutline`，  
  卡片自带 14dp padding 足够容纳 4dp 放大）
- `onDraw` 里加统一 `clipPath(胶囊)`，所有玻璃层都画在按钮内，  
  描边半线宽、径向光晕、Hue 混合层都不可能外溢
- 亮边 38% → 24%、顶部高光 0x30 → 0x1A、按下白叠加 8% → 4.5%、  
  **去掉 PLUS 改回 SRC_OVER**、光晕半径 1.5 → 0.85

按下动效仍走 `setPressed + ValueAnimator`，**不挂 OnTouchListener、  
不动父容器拦截**，所以按住按钮依旧可以正常翻页。

验证已并入 `tools/VerifyLiquidButton.java`（新增裁剪与过曝两组断言）。

## 状态栏那块灰底（新版 vs 老版）

**症状**：老版 WebView 顶部状态栏完全透明、玻璃背景铺满整屏；  
原生版顶部却压着一层半透明灰。

**两层原因，都是原生版自己引入的**：

1. **主因：旧式 translucent flag 与 edge-to-edge 混用**  
   原生版 `themes.xml` 里写了  
   `android:windowTranslucentStatus="true"` /  
   `windowTranslucentNavigation="true"`。这是 API 19 的旧做法，  
   系统会在状态栏位置画一层半透明深色**渐变 scrim**（就是那块灰），  
   而且会阻止内容真正延伸进去，与 `setDecorFitsSystemWindows(false)` 冲突。  
   对照老版 `Theme.TomatoShuffle`：Activity 主题压根没写这两个 flag，  
   连冷启动 `Theme.TomatoShuffle.Launch` 都显式设为 `false`。
2. **次因：漏关状态栏对比度 enforcement**  
   API 30+ 在 `setDecorFitsSystemWindows(false)` + 状态栏透明时，  
   系统会自动加一层半透明对比度 scrim 保证白色图标可见。  
   代码里**只**关了 `setNavigationBarContrastEnforced(false)`，  
   状态栏那半边漏了。老版因为 `windowLightStatusBar=true`  
   走浅色栏路径，系统不加 scrim，所以没暴露这个问题。

**修复**（严格只动这两处，没碰图标配色和事件分发）：

- `themes.xml` 两个 translucent flag 显式改 `false`
- `setupWindow()` 补 `w.setStatusBarContrastEnforced(false)`（API 30+）

现在玻璃背景能真正铺到状态栏下，跟老版一致。

验证：`tools/VerifyStatusBar.java`，同时读**两个工程**的 themes.xml /  
窗口代码做对照，并断言新版没有任何 true 的 translucent flag。  
已并入 `tools/interop/run.sh`。真机观感由用户验收。

## 启动图标：真·透明矢量（尝试透壁纸）

**先更正一个曾经说错的判断**：工程**早就有** `mipmap-anydpi-v26/ic_launcher.xml`  
自适应图标，而且**早就带了 `<monochrome>`**（只是直接复用彩色 PNG 的 alpha）。  
之前说"传统 mipmap PNG / 缺单色层"是错的。

**用户诉求**：系统自带的「第三方图标重绘」能把别的 App 图标画成  
"旁边直接透出壁纸"的无边框样子，想试试我们能不能也这样。

**关键认识**：透不透壁纸**由启动器决定，App 无法强制**。  
`AdaptiveIconDrawable` 会先铺不透明底再合层、并套 OEM 遮罩，所以走  
adaptive 路径一定有底板。能做的只有两件事：

1. 给系统重绘提供**最干净的输入**（透明底矢量前景、规范的纯白剪影）
2. 把 `android:icon` 直接指向**透明矢量**，赌启动器不强制加底板

**这次的改动**

- 新增 `drawable/ic_tomato_transparent.xml`：108dp 矢量，**没有任何  
  铺满画布的矩形 path，背景完全透明**；形状按旧 PNG 复刻  
  （扁圆红果实 + 5 片水平椭圆萼片 + 中间果蒂 + 径向渐变）
- `android:icon` 改指向它；`roundIcon` 仍指向 `@mipmap/ic_launcher`
- adaptive 的 foreground 换成矢量（收进 66dp 安全区，缩放 0.72）
- monochrome 独立成**纯白剪影矢量**（无渐变、无半透明、7 段 pathData  
  与彩色前景逐字一致），主题图标取色更准
- `mipmap-*dpi` 旧 PNG 与不透明深色 background **全部原样保留**

**双形态保底**：主图标赌透明；`roundIcon` 走 adaptive 三层；  
legacy PNG 供设置页/抽屉回退。所以最坏情况是"回到带底板的番茄"，  
不会变成默认机器人，也不会黑底。

**已知风险（真机决定）**：把 `android:icon` 指向 `@drawable` 的矢量属于  
legacy 图标路径，Pixel 类启动器可能给它补一个白色圆底或略微缩小显示。  
若出现，观感与旧版"差不多"；国产 ROM 的「图标重绘 / 无边框图标」  
反而更容易直接贴图形透出壁纸。开关位置因 ROM 而异，通常在  
「设置 → 壁纸与样式 / 桌面设置 → 图标风格 / 主题图标」。

验证：`tools/VerifyTransparentIcon.java`（透明性、三层结构、剪影规范、  
保底资源、署名不变），已并入 `tools/interop/run.sh`。  
另外用 cairosvg 渲染了模拟预览放在 `preview_icons/`，**那不是真机截图**。

## 「选择图片」改为「添加图片」（分批累积）

**症状**：相册单次最多选 100 张，用户想分几次选、全部进**同一个 ZIP**。  
旧实现每次选图都 `clearAll()` + `batchItems.clear()`，第二次选直接把  
第一次的覆盖掉。

**改动**

- 批量模式选图走 `enqueueBatchImport()`：结果 **append** 到 `batchItems`，  
  不清列表、不调 `Processor.clear()`（它会删掉前几批的缓存文件，  
  打包时全丢）
- **批与批串行、批内 2 路并发**：用 `importQueue` + `importRunning`。  
  若各批各开线程池，回调顺序会乱，列表顺序就不再等于选择顺序
- **按 Uri 去重**：分批时很容易和上一批重叠，静默加进去会让 ZIP 多出  
  重复文件。入队时就占位（批内重复也跳过）；导入失败退回占位允许重试；  
  单项「移除」时同步清掉标记，可以再加回来
- `importGeneration` 语义收窄：**只在「清空」时自增**作废在飞结果，  
  追加选图不自增（否则上一批会被误作废）
- 「清空」同时清队列与去重集；导入期间处理/保存按钮置灰，  
  避免只对半批图跑了混淆
- 单图模式换图改 `clearSingleOnly()`：以前调 `clearAll()` 会把批量  
  列表和缓存一起删掉，切回批量就全没了

**文案**：主按钮 / 选择器 / 报错提示统一「添加图片」；空态提示  
「可分批添加，一起打包 ZIP」，底部说明单点 100 张上限的绕法。

**打包 side 不用改**：`saveZip()` 本来就遍历整个 `batchItems`，  
同名条目自动加序号的逻辑也仍在。

验证：`tools/VerifyAppendImport.java`（源码级确认无 clearAll /  
batchItems.clear() 残留在导入路径 + 状态机模拟 100+100+50、  
重叠跳过、失败重试、单项移除、清空作废在飞批次、ZIP 覆盖全部条目），  
已并入 `tools/interop/run.sh`。真机相册分批行为由用户验收。

## 自适应文字对比度（原生版补齐）

老版 WebView 工程那套「按背景亮度切黑白字、完全不要描边」在原生版重写时  
没带过来，文字一直是钉死的白色系。用户装了定稿版后要求补上，**并且要真算  
对比度**，不是拍一个 0.5 阈值。

**两个新类**（刻意拆开，方便离线验证）：

- `Contrast.java` —— **纯 Java、零 Android 依赖**。WCAG 相对亮度 / 对比度、  
  黑白择优、按目标对比度二分反推不透明度、程序化背景 `bg()` 的 Java 镜像
- `AdaptiveText.java` —— Android 侧调度：注册表、表面色估算、迟滞、限频刷新

**与老版做法的三点不同**

1. **按控件所在地采样**，不是整屏 5×5 平均一个值。三团光晕会移动，  
   某张卡片可能正好压在亮斑上，统一色必然有地方看不清
2. **以卡片为采样单位**（anchor = 最近的 `GlassCardView` / 按钮自身），  
   同一块玻璃里的文字共用一个表面色，不会逐字黑白乱跳
3. **真算 WCAG**：纯白 / 纯黑取对比度更高者；层级目标写成  
   `4.5 + (该背景上限 − 4.5) × level`，任意背景都仍有层次且恒 ≥4.5:1。  
   写死"次级必须 5.8:1"会在白字上限只有 4.6 的中等亮背景上不可达，  
   退化成纯白、层级塌缩

**几个踩过的坑**

- `INK` 必须**纯黑**：试过带蓝的 `0xFF0B0E14`，在相对亮度 ≈0.16 那档  
  白字 4.42、深字 4.16，**两者都不到 4.5**，出现怎么选都不够清楚的死区
- 次级文字的淡化轴必须是「与背景同亮度的**中性灰**」，不能直接从彩色  
  背景混到白/黑 —— 后者会把粉紫色相带进文字，正是用户反复嫌的"字发灰"
- 彩色语义字（错误红 / 移除紫）只要求 AA 4.5 就保留原色，别套主文字  
  那套接近纯白的高目标，否则红色会被冲成白
- 玻璃 / 亚克力 / 关三态各自的表面色不同：关走纯色深底、亚克力更雾更亮、  
  Tinted 蓝按钮按 75% 覆盖估算、分段选中项按白玻璃滑块估算。  
  切换特效时 `refreshNow()` 清迟滞立刻重判
- 光晕移动很慢，次级文字每 150ms 只变极小量 —— 通道差 ≤3 就不重设颜色，  
  避免持续微重绘与肉眼可见的呼吸感

**注册方式**：各处 `setTextColor(x)` 统一改成 `AdaptiveText.setDesired(v, x)`，  
`x` 仍表达原来的层级与色相，实际显示色由背景决定；`attach(root)` 兜住  
没显式设过色的 TextView，动态列表项与下拉面板项各自注册。零描边、零投影、  
不改按钮背景与事件分发。

验证：`tools/VerifyAdaptiveText.java` —— 扫描全灰阶证明黑白至少一色 ≥4.5、  
层级/色相/中性轴逐值检查、背景镜像常量对照与 uv 越界、  
源码级确认没有裸 `setTextColor` 残留。已并入 `tools/interop/run.sh`。  
真机观感由用户验收。

## 液态滑块：左右都要 Q 弹（唯一一处刻意不照搬原项目）

**用户实测反馈**：「只有往右有拉长的感觉，往左永远是缩短的」。

翻出原项目 `LiquidBottomTabs.kt` 第 270–272 行核对，发现**原公式本身就是不对称的**：

```kotlin
val velocity = dampedDragAnimation.velocity / 10f   // VelocityTracker，带符号
scaleX /= 1f - (velocity * 0.75f).fastCoerceIn(-0.2f, 0.2f)
scaleY *= 1f - (velocity * 0.25f).fastCoerceIn(-0.2f, 0.2f)
```

|        | scaleX             | scaleY  | 观感               |
| ------ | ------------------ | ------- | ---------------- |
| 往右 v>0 | /0.8 = **1.25 拉长** | ×0.8 压扁 | 液体被拽出去           |
| 往左 v<0 | /1.2 = **0.83 缩短** | ×1.2 鼓起 | 横向变窄；扁胶囊上纵向鼓起不显眼 |

所以往左观感上永远只剩「整体缩小」。原项目另外还有 `pressProgress` 与  
欠阻尼 `scaleX/scaleY` 弹簧（spring 0.6/0.7, 250）提供的方向无关回弹，  
整体看着仍算 Q 弹；我这边形变幅度偏小，不对称就被放大成了「往左没效果」。

**改法**（新增 `LiquidShape.java`，纯 Java 便于 JVM 验证）：

|   |   |   |
| - | - | - |

1. 拉伸量取 **|velocity|**，方向无关 —— 左右都 `scaleX ×1.25`、`scaleY ×0.84`
2. 方向感交给**支点偏移**：往右拖支点偏左（右端被拽长），往左拖支点偏右，  
   速度为 0 时回正中。比整块等比缩放更像液滴被拖走
3. Q 弹仍是欠阻尼速度弹簧（dampingRatio 0.5）：松手后速度过冲反号，  
   |  |  |  
   | --- | --- |  
   |v| 来回震荡 → 拉伸量呼吸式回弹，与方向无关
4. 纵向系数从 0.33 提到 0.8：满速压扁到 0.84，接近原项目 0.8 的观感，  
   否则扁胶囊上几乎看不出形变

`slider.setPivotX/Y` 会让缩放后 bounding box 平移；`GlassCardView` 用  
`getLocationOnScreen` + `getGlobalVisibleRect` 取变换后左上角，offset 会自动跟上。  
shader 内 `uScale` 仍按「中心缩放」近似，满速残余偏差约 0.055×滑块宽（几 px），  
折射里看不出来。

验证：`tools/VerifyLiquidShape.java` —— 任意速度幅值下正负方向 scaleX/scaleY  
严格相等、恒拉长恒压扁、支点镜像且在滑块内、极端速度 clamp 不爆炸、  
欠阻尼弹簧确实过冲（拉伸量震荡 29 次）对照临界阻尼不过冲、源码确认旧公式  
已彻底移除且 `invalidate()` 与长按锁滚动没被碰坏。已并入 `tools/interop/run.sh`。

### 关于 adb 录屏录不到

代码里**没有** `FLAG_SECURE`，也**没有** `SurfaceView` / `TextureView`，  
窗口是普通硬件加速 View，所以不是被系统屏蔽的那种「录不到」。

最可能的两点（真机原因我验不了，沙盒没有设备）：

- 形变只持续拖拽中 + 松手后约 0.3~0.5s，滑块又是低对比的半透明折射玻璃；  
  `screenrecord` 走 VirtualDisplay 合成 + H.264 有损压缩，这种又淡又快的  
  变化最容易被抹平。`screencap` 读真实 display 的原始 framebuffer 且 PNG  
  无损，所以截图一直能看清 —— 这也是前面几轮都用截图沟通的原因
- 部分设备/驱动在 VirtualDisplay 上对 AGSL `RuntimeShader` 的渲染不完整，  
  那层玻璃可能整个变成空白。这一点我没法在真机确认
- 由用户补充：实测因为agsl渲染太底层

想录得清楚可以试：`adb shell screenrecord --bit-rate 20000000 --time-limit 10 /sdcard/liquid.mp4`，  
再开开发者选项的「指针位置」把拖动轨迹一起录进去；或直接用 `screencap` 连拍。  
这版把形变幅度做大了（左右都拉长 1.25、压扁 0.84），客观上也会更好录。  
如果还是录不到，可以加个调试开关把滑块临时画成不透明高对比色。
