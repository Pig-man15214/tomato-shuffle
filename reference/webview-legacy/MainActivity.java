package com.tomato.shuffle;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.content.res.Configuration;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.webkit.WebViewAssetLoader;

import java.io.File;
import java.io.FileOutputStream;
import java.net.URLDecoder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

/**
 * 小番茄图片混淆 - Android 原生外壳（Java）
 *
 * 1. 网页资源放在 assets，通过 WebViewAssetLoader 以
 *    https://appassets.androidplatform.net/ 提供，页面因此拥有正常的 https 源，
 *    Web Worker / Blob / FileReader / 剪贴板 等能力全部可用（file:// 打开会全废）。
 * 2. 全程离线，不申请任何权限；选图走系统选择器，结果图写进相册 / 下载目录。
 * 3. WebView 不会触发 <a download> 的系统下载，这里接管：
 *    blob: / data: 用 JS 取回数据后由原生落盘。
 */
public class MainActivity extends Activity {

    private static final String TAG = "TomatoShuffle";
    private static final String ASSET_DOMAIN = "appassets.androidplatform.net";
    private static final String START_URL = "https://" + ASSET_DOMAIN + "/assets/index.html";
    private static final String FOLDER_NAME = "TomatoShuffle";

    private static final int REQ_PICK_IMAGE = 1001;

    private WebView webView;
    private WebViewAssetLoader assetLoader;
    private ValueCallback<Uri[]> filePathCallback;

    // 分片保存状态（JS 在 WebView 线程回调，需要加锁）
    // 设计要点：边收边解码，直接写进「最终目标文件」（先写 .part，收完再改名），
    // 全程不把整个文件读进内存，也不做二次拷贝 —— 上百 MB 的批量 ZIP 也能稳稳落盘。
    private final Object saveLock = new Object();
    private String saveName;
    private File saveFinalFile;          // 最终文件名
    private File savePartFile;           // 写入中的临时名（.part）
    private java.io.OutputStream saveOut;
    private String saveRemainder = "";   // 不满 4 字符的 base64 尾巴，跨片拼接
    private long saveBytesWritten;

    // 待打包区：处理完的图片先落在这里，打包完自动删除
    private final Object pendingLock = new Object();
    private File pendingFile;
    private java.io.OutputStream pendingOut;
    private String pendingName;

    // 批量 ZIP 流式打包状态
    private final Object zipLock = new Object();
    private String zipName;
    private File zipFinal;
    private File zipPart;
    private java.util.zip.ZipOutputStream zipOut;
    private int zipTotal;
    private int zipDone;

    /** 沉浸式（edge-to-edge）：让网页内容延伸到状态栏/导航栏之下。
     *  网页侧配合 viewport-fit=cover + env(safe-area-inset-*) 做避让，
     *  这样顶部玻璃背景能铺满整屏，而不是被一条系统色块截断。 */
    private void applyEdgeToEdge() {
        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // API 30+：Window.setDecorFitsSystemWindows(false)
            w.setDecorFitsSystemWindows(false);
        } else {
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                flags |= View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                flags |= View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            }
            w.getDecorView().setSystemUiVisibility(flags);
        }
        // 关掉系统对导航栏的强制对比度，否则透明导航栏会被盖一层灰
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            w.setNavigationBarContrastEnforced(false);
        }
        // 刘海屏：允许内容进入短边缺口区域
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams p = w.getAttributes();
            p.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            w.setAttributes(p);
        }
        // 玻璃背景是深色的，默认用浅色图标
        setDarkSystemBarIcons(false);
    }

    /** 当前系统深色模式状态（null = 还没取过） */
    private Boolean systemDark = null;

    /** 读取系统深色模式。Manifest 声明了 configChanges="uiMode"，
     *  Activity 不会重建，必须自己监听并通知网页，否则页面不会跟着系统切换。 */
    private boolean readSystemDark() {
        int night = getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK;
        return night == Configuration.UI_MODE_NIGHT_YES;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        boolean dark = (newConfig.uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        if (systemDark != null && systemDark == dark) return;
        systemDark = dark;
        pushSystemTheme(dark);
    }

    /** 把系统深浅色推给网页。网页侧会判断：用户手动设置过则不动，
     *  玻璃特效开启时也保持深色。 */
    private void pushSystemTheme(boolean dark) {
        if (webView == null) return;
        final String js = "window.__tomatoSystemTheme && window.__tomatoSystemTheme('"
                + (dark ? "dark" : "light") + "')";
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    webView.evaluateJavascript(js, null);
                } catch (Exception e) {
                    Log.w(TAG, "pushSystemTheme failed", e);
                }
            }
        });
    }

    /** 系统栏图标着色。darkIcons=true 用深色图标（浅色背景），false 用浅色图标（深色背景）。
     *  由网页在切换特效 / 切换亮暗主题时调用。 */
    private void setDarkSystemBarIcons(boolean darkIcons) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        final boolean dark = darkIcons;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                View v = getWindow().getDecorView();
                int f = v.getSystemUiVisibility();
                if (dark) {
                    f |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        f |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    }
                } else {
                    f &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        f &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    }
                }
                v.setSystemUiVisibility(f);
            }
        });
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        setTheme(R.style.Theme_TomatoShuffle);
        super.onCreate(savedInstanceState);
        applyEdgeToEdge();

        assetLoader = new WebViewAssetLoader.Builder()
                .setDomain(ASSET_DOMAIN)
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        webView = new WebView(this);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowContentAccess(true);
        settings.setAllowFileAccess(true);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);
        settings.setSupportZoom(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setTextZoom(100);
        settings.setJavaScriptCanOpenWindowsAutomatically(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setUserAgentString(settings.getUserAgentString() + " TomatoShuffle/1.0");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public android.webkit.WebResourceResponse shouldInterceptRequest(
                    WebView view, WebResourceRequest request) {
                return assetLoader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                if (ASSET_DOMAIN.equals(url.getHost())) {
                    return false;
                }
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, url));
                } catch (Exception ignored) {
                }
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                // 双保险：页面内联的桥若因故未执行，这里再注入一次，避免点了没反应
                injectSaveBridge(view);
                // 同步一次系统深浅色：页面自己只在启动时读 prefers-color-scheme，
                // 而本 Activity 声明了 configChanges="uiMode" 不会重建，
                // 所以由原生主动推更可靠。
                systemDark = readSystemDark();
                pushSystemTheme(systemDark);
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                String accept = "image/*";
                String[] types = params.getAcceptTypes();
                if (types != null && types.length > 0
                        && types[0] != null && !types[0].trim().isEmpty()
                        && !"*".equals(types[0].trim()) && !"*/*".equals(types[0].trim())) {
                    accept = types[0];
                }
                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType(accept);
                boolean multi = params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2) {
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multi);
                }
                try {
                    startActivityForResult(
                            Intent.createChooser(intent, getString(R.string.pick_image_title)),
                            REQ_PICK_IMAGE);
                } catch (Exception e) {
                    filePathCallback = null;
                    callback.onReceiveValue(null);
                    Toast.makeText(MainActivity.this, R.string.no_file_picker, Toast.LENGTH_SHORT).show();
                    return false;
                }
                return true;
            }
        });

        webView.setDownloadListener(new android.webkit.DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                        String mimeType, long contentLength) {
                handleDownload(url, contentDisposition, mimeType);
            }
        });

        webView.addJavascriptInterface(new PageBridge(), "TomatoNative");

        ViewGroup.LayoutParams lp = new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        addContentView(webView, lp);

        if (savedInstanceState == null) {
            webView.loadUrl(START_URL);
        } else {
            webView.restoreState(savedInstanceState);
        }

        requestStorageAccessIfNeeded();
        cleanupOnLaunch();
    }

    // ===================== 文件选择回调 =====================

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_IMAGE) return;
        ValueCallback<Uri[]> callback = filePathCallback;
        filePathCallback = null;
        if (callback == null) return;

        if (resultCode != Activity.RESULT_OK || data == null) {
            callback.onReceiveValue(null);
            return;
        }
        ArrayList<Uri> list = new ArrayList<>();
        if (data.getClipData() != null) {
            int n = data.getClipData().getItemCount();
            for (int i = 0; i < n; i++) {
                list.add(data.getClipData().getItemAt(i).getUri());
            }
        }
        if (list.isEmpty() && data.getData() != null) {
            list.add(data.getData());
        }
        // 多选模式下即使只选了一张，也保持一致返回
        callback.onReceiveValue(list.toArray(new Uri[0]));
    }

    // ===================== JS 桥 =====================

    /** 页面加载完成后确认保存桥已就绪；没就绪就从 assets 里再注入一次 */
    private void injectSaveBridge(final WebView view) {
        view.evaluateJavascript(
                "(typeof window.__tomatoSaveReady === 'boolean') && window.__tomatoSaveReady",
                new ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String value) {
                        if ("true".equals(value)) {
                            Log.d(TAG, "save bridge ready");
                            return;
                        }
                        String js = readAsset("native_save.js");
                        if (js == null) {
                            Log.w(TAG, "native_save.js missing in assets");
                            return;
                        }
                        Log.d(TAG, "injecting save bridge");
                        view.evaluateJavascript(js, null);
                    }
                });
    }

    private String readAsset(String name) {
        try {
            java.io.InputStream in = getAssets().open(name);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            in.close();
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Exception e) {
            Log.e(TAG, "read asset failed: " + name, e);
            return null;
        }
    }

    private final class PageBridge {
        @JavascriptInterface
        public void toast(final String message) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Toast.makeText(MainActivity.this, message, Toast.LENGTH_SHORT).show();
                }
            });
        }

        // ---- 分片直写保存 ----
        // 1) 绕开 evaluateJavascript 返回值的 Binder 1MB 限制；
        // 2) 边收边解码直接写进最终目标文件，不经过临时文件中转、不做二次拷贝，
        //    上百 MB 的批量 ZIP 也能稳稳落盘且不炸内存。

        /** 网页在切换特效 / 亮暗主题时调用，保持系统栏图标与背景对比度 */
        @JavascriptInterface
        public void setDarkSystemBarIcons(boolean dark) {
            MainActivity.this.setDarkSystemBarIcons(dark);
        }

        /* ===== Vulkan compute 引擎（图像处理加速）=====
           像素走 base64 是 WebView bridge 的限制（不支持直接传 ArrayBuffer）。
           但通过「像素常驻原生 + 多 op 内部 ping-pong」，把往返次数从 N 次压到 1 次，
           这样多轮处理不会被传输开销淹没。不可用时 JS 侧自动回退 WebGL。 */

        @JavascriptInterface
        public boolean vkAvailable() {
            try {
                return VkBridge.available();
            } catch (Throwable t) {
                return false;
            }
        }

        @JavascriptInterface
        public String vkDevice() {
            try {
                return VkBridge.deviceName();
            } catch (Throwable t) {
                return "";
            }
        }

        @JavascriptInterface
        public boolean vkUploadPixels(String base64, int bytes) {
            try {
                return VkBridge.uploadPixels(base64, bytes);
            } catch (Throwable t) {
                return false;
            }
        }

        @JavascriptInterface
        public boolean vkUploadTable(String base64, int bytes) {
            try {
                return VkBridge.uploadTable(base64, bytes);
            } catch (Throwable t) {
                return false;
            }
        }

        @JavascriptInterface
        public boolean vkRunGather(int width, int height, int mode,
                                   int blockSize, int gridW,
                                   int usableW, int usableH) {
            try {
                return VkBridge.runGatherStaged(width, height, mode,
                        blockSize, gridW, usableW, usableH);
            } catch (Throwable t) {
                return false;
            }
        }

        @JavascriptInterface
        public boolean vkRunChannel(int width, int height,
                                    int rowShift, int forward) {
            try {
                return VkBridge.runChannelStaged(width, height, rowShift, forward);
            } catch (Throwable t) {
                return false;
            }
        }

        @JavascriptInterface
        public String vkDownload(int bytes) {
            try {
                return VkBridge.downloadPixels(bytes);
            } catch (Throwable t) {
                return null;
            }
        }

        @JavascriptInterface
        public void beginSave(String name, String mime, int base64Length, int totalChunks) {
            String err = null;
            synchronized (saveLock) {
                abortSaveLocked();
                saveName = (name == null || name.trim().isEmpty())
                        ? ("小番茄混淆_" + stamp() + ".png") : name.trim();
                saveRemainder = "";
                saveBytesWritten = 0;
                try {
                    File dir = targetDir(saveName);
                    if (!dir.exists() && !dir.mkdirs()) {
                        throw new Exception("无法创建目录：" + dir.getAbsolutePath());
                    }
                    saveFinalFile = uniqueFile(dir, saveName);
                    savePartFile = new File(dir, saveFinalFile.getName() + ".part");
                    saveOut = new java.io.BufferedOutputStream(
                            new FileOutputStream(savePartFile), 256 * 1024);
                } catch (Exception e) {
                    Log.e(TAG, "beginSave failed", e);
                    err = e.getMessage() == null ? e.toString() : e.getMessage();
                    saveOut = null;
                    savePartFile = null;
                    saveFinalFile = null;
                }
            }
            if (err != null) {
                showToast(getString(R.string.save_failed_reason, err));
                return;
            }
            Log.d(TAG, "beginSave: " + saveName + " chunks=" + totalChunks
                    + " -> " + saveFinalFile.getAbsolutePath());
            showToast(getString(R.string.saving));
        }

        @JavascriptInterface
        public void pushChunk(int index, String data) {
            synchronized (saveLock) {
                if (saveOut == null || data == null) return;
                try {
                    // base64 必须按 4 字符对齐才能独立解码，尾巴留到下一片
                    String pending = saveRemainder + data;
                    int usable = pending.length() - (pending.length() % 4);
                    if (usable > 0) {
                        byte[] bytes = Base64.decode(pending.substring(0, usable), Base64.DEFAULT);
                        saveOut.write(bytes);
                        saveBytesWritten += bytes.length;
                    }
                    saveRemainder = pending.substring(usable);
                } catch (Exception e) {
                    Log.e(TAG, "pushChunk failed at " + index, e);
                    abortSaveLocked();
                }
            }
        }

        @JavascriptInterface
        public void finishSave() {
            File part;
            File target;
            long size;
            String err = null;
            synchronized (saveLock) {
                if (saveOut == null) {
                    showToast(getString(R.string.save_failed_reason, "输出流未就绪"));
                    return;
                }
                try {
                    if (!saveRemainder.isEmpty()) {
                        byte[] tail = Base64.decode(saveRemainder, Base64.DEFAULT);
                        saveOut.write(tail);
                        saveBytesWritten += tail.length;
                    }
                    saveOut.flush();
                    saveOut.close();
                } catch (Exception e) {
                    Log.e(TAG, "finishSave flush failed", e);
                    err = e.getMessage() == null ? e.toString() : e.getMessage();
                }
                saveOut = null;
                part = savePartFile;
                target = saveFinalFile;
                size = saveBytesWritten;
                savePartFile = null;
                saveFinalFile = null;
                saveRemainder = "";
                saveBytesWritten = 0;

                if (err == null && part != null && target != null) {
                    // 写入完成后改名：避免文件管理器看到半个文件
                    if (!part.renameTo(target)) {
                        err = "写入完成但改名失败";
                    } else if (target.length() != size) {
                        err = "文件大小不符：" + target.length() + " ≠ " + size;
                    }
                }
            }

            if (err != null || target == null) {
                if (part != null) part.delete();
                Log.w(TAG, "finishSave failed: " + err);
                showToast(getString(R.string.save_failed_reason,
                        err == null ? "未知错误" : err));
                return;
            }

            final File saved = target;
            Log.d(TAG, "finishSave ok: " + saved.getAbsolutePath() + " (" + size + " bytes)");
            // 让文件管理器/相册立刻能看到
            MediaScannerConnection.scanFile(MainActivity.this,
                    new String[]{saved.getAbsolutePath()}, null, null);
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Toast.makeText(MainActivity.this,
                            getString(R.string.saved_to, saved.getAbsolutePath()),
                            Toast.LENGTH_LONG).show();
                }
            });
        }

        // ---- 批量：处理完一张就落盘，内存里只留占位 ----
        // 290 张 × 5MB 若全攥在页面的 batchItems 里就是 1.45GB，WebView 必崩。
        // 这里每张处理完立刻推过来写成文件，页面随即释放 blob，
        // 内存峰值恒定为「1 张图 + 1 个切片」，与总张数无关。

        @JavascriptInterface
        public void beginPending(String name, int byteSize) {
            synchronized (pendingLock) {
                abortPendingLocked();
                try {
                    File dir = pendingDir();
                    pendingName = (name == null || name.trim().isEmpty())
                            ? ("file_" + System.currentTimeMillis()) : name.trim();
                    pendingFile = new File(dir, pendingName);
                    pendingOut = new java.io.BufferedOutputStream(
                            new FileOutputStream(pendingFile), 256 * 1024);
                } catch (Exception e) {
                    Log.e(TAG, "beginPending failed", e);
                    pendingOut = null;
                    pendingFile = null;
                }
            }
        }

        @JavascriptInterface
        public void pushPendingChunk(String b64) {
            synchronized (pendingLock) {
                if (pendingOut == null || b64 == null) return;
                try {
                    pendingOut.write(Base64.decode(b64, Base64.DEFAULT));
                } catch (Exception e) {
                    Log.e(TAG, "pushPendingChunk failed", e);
                    abortPendingLocked();
                }
            }
        }

        @JavascriptInterface
        public void finishPending() {
            synchronized (pendingLock) {
                if (pendingOut == null) return;
                try {
                    pendingOut.flush();
                    pendingOut.close();
                } catch (Exception e) {
                    Log.e(TAG, "finishPending failed", e);
                }
                pendingOut = null;
                pendingFile = null;
            }
        }

        @JavascriptInterface
        public void cancelPending() {
            Log.w(TAG, "cancelPending");
            abortPendingLocked();
        }

        /** 打包所有已落盘文件：边压边删，峰值只有「ZIP + 剩余未压文件」 */
        @JavascriptInterface
        public void packPending(String zipName) {
            final String name = (zipName == null || zipName.trim().isEmpty())
                    ? ("小番茄混淆_批量_" + stamp() + ".zip") : zipName.trim();
            showToast(getString(R.string.zipping, pendingCount()));
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        packPendingInternal(name);
                    } catch (final Exception e) {
                        Log.e(TAG, "packPending failed", e);
                        final String reason =
                                e.getMessage() == null ? e.toString() : e.getMessage();
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                Toast.makeText(MainActivity.this,
                                        getString(R.string.save_failed_reason, reason),
                                        Toast.LENGTH_LONG).show();
                            }
                        });
                    }
                }
            }).start();
        }

        /** 单张导出：从磁盘搬到公共图片目录 */
        @JavascriptInterface
        public void exportPending(String name) {
            final String n = name;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        File src = new File(pendingDir(), n == null ? "" : n.trim());
                        if (!src.exists()) throw new Exception("文件已不在待打包区");
                        File dir = targetDir(src.getName());
                        if (!dir.exists() && !dir.mkdirs()) {
                            throw new Exception("无法创建目录：" + dir.getAbsolutePath());
                        }
                        final File target = uniqueFile(dir, src.getName());
                        java.io.OutputStream out =
                                new java.io.BufferedOutputStream(new FileOutputStream(target));
                        copyFile(src, out);
                        out.flush();
                        out.close();
                        MediaScannerConnection.scanFile(MainActivity.this,
                                new String[]{target.getAbsolutePath()}, null, null);
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                Toast.makeText(MainActivity.this,
                                        getString(R.string.saved_to, target.getAbsolutePath()),
                                        Toast.LENGTH_LONG).show();
                            }
                        });
                    } catch (final Exception e) {
                        Log.e(TAG, "exportPending failed", e);
                        final String reason =
                                e.getMessage() == null ? e.toString() : e.getMessage();
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                Toast.makeText(MainActivity.this,
                                        getString(R.string.save_failed_reason, reason),
                                        Toast.LENGTH_LONG).show();
                            }
                        });
                    }
                }
            }).start();
        }

        @JavascriptInterface
        public void discardPending(String name) {
            synchronized (pendingLock) {
                if (pendingFile != null && pendingName != null
                        && pendingName.equals(name)) {
                    abortPendingLocked();
                    return;
                }
            }
            if (name == null) return;
            File f = new File(pendingDir(), name.trim());
            if (f.exists()) f.delete();
        }

        @JavascriptInterface
        public void clearPending() {
            synchronized (pendingLock) {
                abortPendingLocked();
            }
            new Thread(new Runnable() {
                @Override
                public void run() {
                    File dir = pendingDir();
                    File[] fs = dir.listFiles();
                    if (fs != null) {
                        for (File f : fs) f.delete();
                    }
                }
            }).start();
        }

        // ---- 批量 ZIP：原生流式打包 ----
        // 页面原方案是把所有图片字节一次性拼成 Blob，上百张就是数百 MB，WebView 必崩。
        // 这里改成一张一张推过来，用 ZipOutputStream 边收边写，内存峰值只有一个切片。

        @JavascriptInterface
        public void beginZip(String name, int count) {
            String err = null;
            synchronized (zipLock) {
                abortZipLocked();
                try {
                    zipName = (name == null || name.trim().isEmpty())
                            ? ("小番茄混淆_批量_" + stamp() + ".zip") : name.trim();
                    File dir = targetDir(zipName);
                    if (!dir.exists() && !dir.mkdirs()) {
                        throw new Exception("无法创建目录：" + dir.getAbsolutePath());
                    }
                    zipFinal = uniqueFile(dir, zipName);
                    zipPart = new File(dir, zipFinal.getName() + ".part");
                    zipOut = new java.util.zip.ZipOutputStream(
                            new java.io.BufferedOutputStream(new FileOutputStream(zipPart), 256 * 1024));
                    zipTotal = count;
                    zipDone = 0;
                } catch (Exception e) {
                    Log.e(TAG, "beginZip failed", e);
                    err = e.getMessage() == null ? e.toString() : e.getMessage();
                    zipOut = null;
                    zipPart = null;
                    zipFinal = null;
                }
            }
            if (err != null) {
                showToast(getString(R.string.save_failed_reason, err));
                return;
            }
            Log.d(TAG, "beginZip: " + count + " -> " + zipFinal.getAbsolutePath());
            showToast(getString(R.string.zipping, count));
        }

        @JavascriptInterface
        public void beginZipEntry(String name, int byteSize) {
            synchronized (zipLock) {
                if (zipOut == null) return;
                try {
                    java.util.zip.ZipEntry entry = new java.util.zip.ZipEntry(
                            (name == null || name.trim().isEmpty()) ? "file" : name.trim());
                    // 不用 CRC/大小预置，边写边算，省一轮读取
                    zipOut.putNextEntry(entry);
                } catch (Exception e) {
                    Log.e(TAG, "beginZipEntry failed: " + name, e);
                }
            }
        }

        @JavascriptInterface
        public void pushZipChunk(String b64) {
            synchronized (zipLock) {
                if (zipOut == null || b64 == null) return;
                try {
                    zipOut.write(Base64.decode(b64, Base64.DEFAULT));
                } catch (Exception e) {
                    Log.e(TAG, "pushZipChunk failed", e);
                    abortZipLocked();
                }
            }
        }

        @JavascriptInterface
        public void endZipEntry() {
            synchronized (zipLock) {
                if (zipOut == null) return;
                try {
                    zipOut.closeEntry();
                    zipDone++;
                } catch (Exception e) {
                    Log.e(TAG, "endZipEntry failed", e);
                }
            }
        }

        @JavascriptInterface
        public void finishZip() {
            File part = null;
            File target = null;
            String err = null;
            synchronized (zipLock) {
                if (zipOut == null) {
                    showToast(getString(R.string.save_failed_reason, "ZIP 输出流未就绪"));
                    return;
                }
                try {
                    zipOut.finish();
                    zipOut.close();
                } catch (Exception e) {
                    Log.e(TAG, "finishZip failed", e);
                    err = e.getMessage() == null ? e.toString() : e.getMessage();
                }
                zipOut = null;
                part = zipPart;
                target = zipFinal;
                zipPart = null;
                zipFinal = null;
                if (err == null && part != null && target != null && !part.renameTo(target)) {
                    err = "ZIP 写入完成但改名失败";
                }
            }
            if (err != null || target == null) {
                if (part != null) part.delete();
                Log.w(TAG, "finishZip failed: " + err);
                showToast(getString(R.string.save_failed_reason, err == null ? "未知错误" : err));
                return;
            }
            final File saved = target;
            Log.d(TAG, "finishZip ok: " + saved.getAbsolutePath()
                    + " (" + saved.length() + " bytes)");
            MediaScannerConnection.scanFile(MainActivity.this,
                    new String[]{saved.getAbsolutePath()}, null, null);
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Toast.makeText(MainActivity.this,
                            getString(R.string.saved_to, saved.getAbsolutePath()),
                            Toast.LENGTH_LONG).show();
                }
            });
        }
    }

    /** 关闭流并丢弃半成品 ZIP（调用方需持锁） */
    private void abortZipLocked() {
        if (zipOut != null) {
            try {
                zipOut.close();
            } catch (Exception ignored) {
            }
            zipOut = null;
        }
        if (zipPart != null) {
            zipPart.delete();
            zipPart = null;
        }
        zipFinal = null;
        zipDone = 0;
    }

    /** 待打包目录：放在 cache 下，打包完即删，不占用用户可见空间 */
    private File pendingDir() {
        File dir = new File(getCacheDir(), "pending");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private int pendingCount() {
        File[] fs = pendingDir().listFiles();
        return fs == null ? 0 : fs.length;
    }

    private void abortPendingLocked() {
        if (pendingOut != null) {
            try {
                pendingOut.close();
            } catch (Exception ignored) {
            }
            pendingOut = null;
        }
        if (pendingFile != null) {
            pendingFile.delete();
            pendingFile = null;
        }
    }

    /** 把待打包区所有文件流式压进 ZIP；每压完一个立刻删除，避免峰值翻倍 */
    private void packPendingInternal(String zipName) throws Exception {
        File dir = pendingDir();
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) {
            throw new Exception("待打包区为空");
        }
        java.util.Arrays.sort(files);   // 保持顺序稳定

        File targetDir = targetDir(zipName);
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw new Exception("无法创建目录：" + targetDir.getAbsolutePath());
        }
        File target = uniqueFile(targetDir, zipName);
        File part = new File(targetDir, target.getName() + ".part");

        java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(
                new java.io.BufferedOutputStream(new FileOutputStream(part), 256 * 1024));
        int ok = 0;
        try {
            for (File f : files) {
                if (!f.isFile() || f.length() <= 0) continue;
                java.util.zip.ZipEntry entry = new java.util.zip.ZipEntry(f.getName());
                zos.putNextEntry(entry);
                java.io.InputStream in = new java.io.FileInputStream(f);
                try {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        zos.write(buf, 0, n);
                    }
                } finally {
                    in.close();
                }
                zos.closeEntry();
                ok++;
                // 压完就删：不额外占用一份完整副本的空间
                f.delete();
            }
            zos.finish();
        } finally {
            zos.close();
        }

        if (!part.renameTo(target)) {
            throw new Exception("ZIP 写入完成但改名失败");
        }
        if (ok == 0) {
            target.delete();
            throw new Exception("没有可打包的文件");
        }

        final File saved = target;
        Log.d(TAG, "packPending ok: " + saved.getAbsolutePath()
                + " (" + saved.length() + " bytes, " + ok + " files)");
        // 数据已进 ZIP，回收 WebView 落盘的 blob 缓存，避免几百 MB 白占"数据"区
        long trimmed = trimWebViewBlobs();
        if (trimmed > 0) {
            Log.d(TAG, "trimmed webview blobs: " + (trimmed / 1048576) + " MB");
        }
        MediaScannerConnection.scanFile(this,
                new String[]{saved.getAbsolutePath()}, null, null);
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(MainActivity.this,
                        getString(R.string.saved_to, saved.getAbsolutePath()),
                        Toast.LENGTH_LONG).show();
            }
        });
    }

    /** 关闭流并丢弃半成品（调用方需持锁） */
    private void abortSaveLocked() {
        if (saveOut != null) {
            try {
                saveOut.close();
            } catch (Exception ignored) {
            }
            saveOut = null;
        }
        if (savePartFile != null) {
            savePartFile.delete();
            savePartFile = null;
        }
        saveFinalFile = null;
        saveRemainder = "";
        saveBytesWritten = 0;
    }

    /** 目标目录：ZIP → 下载/TomatoShuffle，图片 → Pictures/TomatoShuffle */
    private File targetDir(String name) {
        boolean isZip = name.toLowerCase(Locale.US).endsWith(".zip");
        File root = publicRoot();
        if (root == null) {
            // 没拿到公共目录写入能力，退回 App 私有目录（一定可写）
            File base = getExternalFilesDir(
                    isZip ? Environment.DIRECTORY_DOWNLOADS : Environment.DIRECTORY_PICTURES);
            return new File(base, FOLDER_NAME);
        }
        String base = isZip ? Environment.DIRECTORY_DOWNLOADS : Environment.DIRECTORY_PICTURES;
        return new File(new File(root, base), FOLDER_NAME);
    }

    /** 公共存储根目录；没有直接写入能力时返回 null */
    private File publicRoot() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Android 11+：需要"所有文件访问权限"
            return Environment.isExternalStorageManager()
                    ? Environment.getExternalStorageDirectory() : null;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            int granted = checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE);
            return granted == android.content.pm.PackageManager.PERMISSION_GRANTED
                    ? Environment.getExternalStorageDirectory() : null;
        }
        return Environment.getExternalStorageDirectory();
    }

    /** 同名文件自动加后缀，避免覆盖失败 */
    private static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        for (int i = 1; i < 1000; i++) {
            File c = new File(dir, base + "_" + i + ext);
            if (!c.exists()) return c;
        }
        return new File(dir, base + "_" + System.currentTimeMillis() + ext);
    }

    /** 启动时检查并引导授予"所有文件访问权限" */
    private void requestStorageAccessIfNeeded() {
        boolean ok;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ok = Environment.isExternalStorageManager();
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            ok = checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } else {
            ok = true;
        }
        if (ok) return;

        android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(this);
        b.setTitle(R.string.perm_title);
        b.setMessage(R.string.perm_message);
        b.setPositiveButton(R.string.perm_grant,
                new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        try {
                            Intent intent;
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                intent = new Intent(
                                        android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                        Uri.parse("package:" + getPackageName()));
                            } else {
                                intent = new Intent(
                                        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.parse("package:" + getPackageName()));
                            }
                            startActivity(intent);
                        } catch (Exception e) {
                            Log.e(TAG, "open settings failed", e);
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                requestPermissions(new String[]{
                                        android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 2001);
                            }
                        }
                    }
                });
        b.setNegativeButton(R.string.perm_later, null);
        b.show();
    }

    // ===================== 下载接管 =====================

    private void handleDownload(String url, String contentDisposition, String mimeType) {
        final String name = guessFileName(url, contentDisposition, mimeType);
        Log.d(TAG, "download: " + name + " <- " + url);

        if (url.startsWith("blob:")) {
            // 兜底路径：JS 桥接没接住时才会走到这里，同样改用临时文件中转
            fetchBlobAsBase64(url, new Base64Callback() {
                @Override
                public void onResult(String dataUrl) {
                    if (dataUrl == null || dataUrl.isEmpty()) {
                        showToast(getString(R.string.save_failed));
                        return;
                    }
                    try {
                        byte[] bytes = Base64.decode(
                                dataUrl.substring(dataUrl.indexOf("base64,") + 7), Base64.DEFAULT);
                        File tmp = writeTemp(bytes);
                        if (tmp == null) {
                            showToast(getString(R.string.save_failed));
                        } else {
                            saveFile(name, guessMime(name, null), tmp);
                        }
                    } catch (Exception e) {
                        Log.e(TAG, "blob save failed", e);
                        showToast(getString(R.string.save_failed));
                    }
                }
            });
        } else if (url.startsWith("data:")) {
            int idx = url.indexOf("base64,");
            if (idx < 0) {
                showToast(getString(R.string.save_failed));
            } else {
                try {
                    byte[] bytes = Base64.decode(url.substring(idx + 7), Base64.DEFAULT);
                    File tmp = writeTemp(bytes);
                    if (tmp == null) {
                        showToast(getString(R.string.save_failed));
                    } else {
                        saveFile(name, guessMime(name, mimeType), tmp);
                    }
                } catch (Exception e) {
                    Log.e(TAG, "data save failed", e);
                    showToast(getString(R.string.save_failed));
                }
            }
        } else if (url.startsWith("http")) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            } catch (Exception e) {
                showToast(getString(R.string.save_failed));
            }
        } else {
            showToast(getString(R.string.save_failed));
        }
    }

    private interface Base64Callback {
        void onResult(String dataUrl);
    }

    private void fetchBlobAsBase64(String blobUrl, final Base64Callback cb) {
        String js = "(function(){"
                + "return fetch('" + blobUrl + "')"
                + ".then(function(r){return r.blob();})"
                + ".then(function(b){return new Promise(function(resolve){"
                + "  var fr = new FileReader();"
                + "  fr.onloadend = function(){ resolve(fr.result || ''); };"
                + "  fr.onerror = function(){ resolve(''); };"
                + "  fr.readAsDataURL(b);"
                + "});})"
                + ".catch(function(){ return ''; });"
                + "})()";
        webView.evaluateJavascript(js, new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String value) {
                String cleaned = value == null ? "" : value.trim();
                if (cleaned.startsWith("\"") && cleaned.endsWith("\"")) {
                    cleaned = cleaned.substring(1, cleaned.length() - 1);
                }
                cleaned = cleaned.replace("\\\"", "\"")
                        .replace("\\n", "")
                        .replace("\\r", "")
                        .replace("\\\\", "\\");
                cb.onResult(cleaned.startsWith("data:") ? cleaned : "");
            }
        });
    }

    private static String guessFileName(String url, String contentDisposition, String mimeType) {
        if (contentDisposition != null) {
            java.util.regex.Matcher m1 = java.util.regex.Pattern
                    .compile("filename\\*\\s*=\\s*UTF-8''([^;]+)", java.util.regex.Pattern.CASE_INSENSITIVE)
                    .matcher(contentDisposition);
            if (m1.find()) {
                try {
                    return URLDecoder.decode(m1.group(1), "UTF-8");
                } catch (Exception e) {
                    return m1.group(1);
                }
            }
            java.util.regex.Matcher m2 = java.util.regex.Pattern
                    .compile("filename\\s*=\\s*\"([^\"]+)\"", java.util.regex.Pattern.CASE_INSENSITIVE)
                    .matcher(contentDisposition);
            if (m2.find()) {
                return m2.group(1);
            }
        }
        String tail = url.substring(url.lastIndexOf('/') + 1);
        int q = tail.indexOf('?');
        if (q >= 0) tail = tail.substring(0, q);
        if (!tail.isEmpty()) return tail;
        return "小番茄混淆_" + stamp() + "." + extensionOf(mimeType);
    }

    private static String extensionOf(String mimeType) {
        if (mimeType == null) return "png";
        if (mimeType.contains("jpeg")) return "jpg";
        if (mimeType.contains("webp")) return "webp";
        if (mimeType.contains("zip")) return "zip";
        return "png";
    }

    private static String guessMime(String name, String mimeType) {
        if (mimeType != null && !mimeType.trim().isEmpty()) return mimeType;
        String lower = name.toLowerCase(Locale.US);
        if (lower.endsWith(".zip")) return "application/zip";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        return "image/png";
    }

    /** 把内存里的字节先落到临时文件，后续统一走流式落盘 */
    private File writeTemp(byte[] bytes) {
        try {
            File tmp = new File(getCacheDir(), "tomato_tmp_" + System.currentTimeMillis() + ".bin");
            java.io.OutputStream out = new java.io.BufferedOutputStream(new FileOutputStream(tmp));
            out.write(bytes);
            out.flush();
            out.close();
            return tmp;
        } catch (Exception e) {
            Log.e(TAG, "writeTemp failed", e);
            return null;
        }
    }

    /** 兜底路径：把已在内存里的小文件（临时文件）搬到目标目录。同样直接写磁盘，不走 MediaStore。 */
    private void saveFile(final String name, String mimeType, final File src) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    File dir = targetDir(name);
                    if (!dir.exists() && !dir.mkdirs()) {
                        throw new Exception("无法创建目录：" + dir.getAbsolutePath());
                    }
                    final File target = uniqueFile(dir, name);
                    java.io.OutputStream out =
                            new java.io.BufferedOutputStream(new FileOutputStream(target));
                    copyFile(src, out);
                    out.flush();
                    out.close();
                    src.delete();
                    MediaScannerConnection.scanFile(MainActivity.this,
                            new String[]{target.getAbsolutePath()}, null, null);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(MainActivity.this,
                                    getString(R.string.saved_to, target.getAbsolutePath()),
                                    Toast.LENGTH_LONG).show();
                        }
                    });
                } catch (final Exception e) {
                    src.delete();
                    Log.e(TAG, "save failed", e);
                    final String reason = e.getMessage() == null ? e.toString() : e.getMessage();
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(MainActivity.this,
                                    getString(R.string.save_failed_reason, reason),
                                    Toast.LENGTH_LONG).show();
                        }
                    });
                }
            }
        }).start();
    }

    /** 8KB 缓冲拷贝，避免大文件一次性进内存 */
    private static void copyFile(File src, java.io.OutputStream out) throws Exception {
        java.io.InputStream in = new java.io.FileInputStream(src);
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        } finally {
            in.close();
        }
    }

    private void showToast(final String text) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(MainActivity.this, text, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private static String stamp() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA).format(new Date());
    }

    // ===================== 生命周期 =====================

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (webView != null) webView.saveState(outState);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && webView != null && webView.canGoBack()) {
            webView.goBack();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onDestroy() {
        // 退出即清理待打包区：这东西是会话级临时文件，留着只会白占缓存
        boolean packing;
        synchronized (zipLock) {
            packing = zipOut != null;
        }
        if (!packing) {
            clearPendingNow();
        }
        if (webView != null) {
            webView.stopLoading();
            webView.setWebChromeClient(null);
            webView.destroy();
        }
        super.onDestroy();
    }

    /** 清理 WebView 落盘的 blob 缓存。
     *  页面每创建一个 blob URL，Chromium 可能把大块数据落到 app_webview/blob_storage；
     *  290 张跑一轮下来这里能有几百 MB。进了 ZIP 之后这些数据就没用了，可安全删除。
     *  注意不要动 Cache Storage / Local Storage，那是 Service Worker 离线用的。 */
    private long trimWebViewBlobs() {
        long freed = 0;
        try {
            File base = new File(getDataDir(), "app_webview");
            File blobDir = new File(base, "blob_storage");
            if (blobDir.isDirectory()) {
                freed += deleteRecursively(blobDir);
                blobDir.mkdirs();   // 目录本身要保留，否则 WebView 可能报错
            }
        } catch (Exception e) {
            Log.w(TAG, "trimWebViewBlobs failed", e);
        }
        return freed;
    }

    private static long deleteRecursively(File f) {
        long size = 0;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    size += deleteRecursively(c);
                }
            }
        } else if (f.isFile()) {
            size += f.length();
        }
        f.delete();
        return size;
    }

    /** 同步清理待打包区，返回释放的字节数 */
    private long clearPendingNow() {
        long freed = 0;
        try {
            File dir = pendingDir();
            File[] fs = dir.listFiles();
            if (fs != null) {
                for (File f : fs) {
                    if (f.isFile()) {
                        freed += f.length();
                        f.delete();
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "clearPendingNow failed", e);
        }
        return freed;
    }

    /** 启动时兜底：清掉上次没打包完残留的中间文件，并回收 WebView 缓存 */
    private void cleanupOnLaunch() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                // 1) 待打包区：上次会话残留，一律清掉
                long freed = clearPendingNow();
                long mb = freed / 1048576;
                if (freed > 0) {
                    Log.d(TAG, "launch cleanup: freed " + mb + " MB pending");
                }
                // 2) 上次打包中断留下的 .part 半成品
                try {
                    File dl = new File(Environment.getExternalStorageDirectory(),
                            Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER_NAME);
                    File[] parts = dl.listFiles();
                    if (parts != null) {
                        for (File f : parts) {
                            if (f.getName().endsWith(".part")) f.delete();
                        }
                    }
                } catch (Exception ignored) {
                }
                // 3) 提示：占用大的主要来源仍是 WebView 缓存，可在系统设置里清除
                final long freedMb = mb;
                if (freedMb > 0) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(MainActivity.this,
                                    getString(R.string.cleaned_cache, freedMb),
                                    Toast.LENGTH_SHORT).show();
                        }
                    });
                }
            }
        }).start();
    }
}
