package net.kdt.pojavlaunch.mcwtools;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.ViewGroup;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import net.kdt.pojavlaunch.Tools;

/**
 * MC Weather 手机版工具箱界面：用 WebView 承载共享工具箱页面（录屏/音乐/地图/优化/整合包/AI诊断），
 * 通过 McwBridge 调用手机原生能力。
 */
public class McwToolsActivity extends AppCompatActivity {
    private static final int REQ_FILE = 0x4D01;
    private static final int REQ_CAPTURE = 0x4D02;
    private static final int REQ_PERM = 0x4D03;

    private WebView mWebView;
    private ValueCallback<Uri[]> mFileCallback;
    private int mCapFps = 30;
    private String mCapQuality = "medium";
    private String mCapResolution = "original";

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            if (Tools.DIR_GAME_NEW == null && Tools.checkStorageRoot(this)) {
                Tools.initStorageConstants(this);
            }
        } catch (Throwable ignored) {}

        mWebView = new WebView(this);
        mWebView.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mWebView.setBackgroundColor(Color.parseColor("#0e151d"));
        WebSettings ws = mWebView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        if (Build.VERSION.SDK_INT >= 16) ws.setAllowFileAccessFromFileURLs(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        if (Build.VERSION.SDK_INT >= 21) ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        ws.setSupportZoom(false);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);

        mWebView.addJavascriptInterface(new McwBridge(this, this, mWebView), "__mcwNativeCall");
        if (Build.VERSION.SDK_INT >= 23) WebView.setWebContentsDebuggingEnabled(true);

        mWebView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) return false;
                return true;
            }
        });
        mWebView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> filePathCallback, FileChooserParams fileChooserParams) {
                if (mFileCallback != null) mFileCallback.onReceiveValue(null);
                mFileCallback = filePathCallback;
                McwBridge.lastPickedUri = "";
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                try {
                    startActivityForResult(Intent.createChooser(i, "选择文件"), REQ_FILE);
                } catch (Throwable t) {
                    mFileCallback = null;
                    return false;
                }
                return true;
            }
        });

        setContentView(mWebView);
        mWebView.loadUrl("file:///android_asset/mcw_tools/index.html");
        requestRuntimePermissions();
    }

    private void requestRuntimePermissions() {
        if (Build.VERSION.SDK_INT >= 33) {
            java.util.List<String> need = new java.util.ArrayList<>();
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                need.add(Manifest.permission.POST_NOTIFICATIONS);
            if (checkSelfPermission("android.permission.READ_MEDIA_AUDIO") != PackageManager.PERMISSION_GRANTED)
                need.add("android.permission.READ_MEDIA_AUDIO");
            if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), REQ_PERM);
        } else if (Build.VERSION.SDK_INT >= 23 && Build.VERSION.SDK_INT <= 28) {
            if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
                requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_PERM);
        }
    }

    /** 工具箱调用 record.start 时进入：弹出系统录屏授权。 */
    public void requestScreenCapture(int fps, String quality, String resolution) {
        mCapFps = fps;
        mCapQuality = quality;
        mCapResolution = resolution;
        runOnUiThread(() -> {
            try {
                MediaProjectionManager mgr = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
                startActivityForResult(mgr.createScreenCaptureIntent(), REQ_CAPTURE);
            } catch (Throwable t) {
                McwScreenRecorderService.cancelled();
            }
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE) {
            Uri uri = null;
            if (resultCode == RESULT_OK && data != null) {
                uri = data.getData();
                if (uri != null) {
                    McwBridge.lastPickedUri = uri.toString();
                    try {
                        getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    } catch (Throwable ignored) {}
                }
            }
            if (mFileCallback != null) {
                mFileCallback.onReceiveValue(uri == null ? null : new Uri[]{uri});
                mFileCallback = null;
            }
            return;
        }
        if (requestCode == REQ_CAPTURE) {
            if (resultCode == RESULT_OK && data != null) {
                McwScreenRecorderService.start(this, resultCode, data, mCapFps, mCapQuality, mCapResolution);
            } else {
                McwScreenRecorderService.cancelled();
            }
        }
    }

    @Override
    public void onBackPressed() {
        if (mWebView != null && mWebView.canGoBack()) {
            mWebView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        if (mWebView != null) {
            try {
                mWebView.removeJavascriptInterface("__mcwNativeCall");
                mWebView.loadUrl("about:blank");
                mWebView.destroy();
            } catch (Throwable ignored) {}
            mWebView = null;
        }
        super.onDestroy();
    }
}