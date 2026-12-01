package com.f1uke76.teleprompter;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

/**
 * 提词器安卓版：把单文件网页装进 WebView。
 *
 * 页面本体在 assets/www/index.html（与 GitHub Pages 在线版同源），通过
 * shouldInterceptRequest 映射到虚拟域名 https://appassets.androidplatform.net/assets/，
 * 这样 localStorage / 相对路径 fetch（演示稿 docx）都能在 https 语境下正常工作。
 *
 * 与浏览器的差异处理：
 *  - WebView 内核不带 Web Speech API → 点「在线跟读」时注入脚本接管，引导用 Chrome
 *    打开 GitHub Pages 在线版跟读（离线的 vosk 识别仍可在 App 内用，需麦克风权限）；
 *  - 打开 .docx/.txt → onShowFileChooser 接系统文件选择器；
 *  - Wake Lock 在 WebView 里不可用 → Activity 级 FLAG_KEEP_SCREEN_ON 常亮。
 */
public class MainActivity extends Activity {

    private static final String START_URL =
            "https://appassets.androidplatform.net/assets/index.html";
    private static final String ONLINE_URL =
            "https://f1uke76.github.io/teleprompter/";
    private static final int REQ_FILE_CHOOSER = 101;
    private static final int REQ_MIC = 102;

    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private PermissionRequest pendingPermission;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 提词器使用场景：朗读时屏幕必须常亮（页面里的 Wake Lock 在 WebView 不可用）
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        web = new WebView(this);
        WebSettings st = web.getSettings();
        st.setJavaScriptEnabled(true);
        st.setDomStorageEnabled(true);          // localStorage（设置/绑定全靠它）
        st.setDatabaseEnabled(true);
        st.setLoadWithOverviewMode(true);
        st.setUseWideViewPort(true);
        st.setMediaPlaybackRequiresUserGesture(false);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if ("appassets.androidplatform.net".equals(u.getHost())
                        && u.getPath() != null && u.getPath().startsWith("/assets/")) {
                    try {
                        String path = u.getPath().substring("/assets/".length());
                        String mime = guessMime(path);
                        WebResourceResponse resp =
                                new WebResourceResponse(mime, null, getAssets().open(path));
                        resp.setResponseHeaders(java.util.Collections
                                .singletonMap("Access-Control-Allow-Origin", "*"));
                        return resp;
                    } catch (Exception e) {
                        return null;   // 404 走默认
                    }
                }
                return null;           // 其它请求（vosk 模型等 CDN）正常联网
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                injectAppHooks(view);
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                        "text/plain"});
                try {
                    startActivityForResult(Intent.createChooser(i, "选择讲稿文件"), REQ_FILE_CHOOSER);
                } catch (Exception e) {
                    fileCallback = null;
                    Toast.makeText(MainActivity.this, "找不到可用的文件选择器", Toast.LENGTH_SHORT).show();
                    return false;
                }
                return true;
            }

            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                                == PackageManager.PERMISSION_GRANTED) {
                            request.grant(request.getResources());
                        } else {
                            pendingPermission = request;
                            requestPermissions(
                                    new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                        }
                    }
                });
            }
        });

        web.addJavascriptInterface(new Bridge(), "TeleprompterApp");
        setContentView(web);
        web.loadUrl(START_URL);
    }

    /** WebView 没有 Web Speech API：把「在线跟读」按钮换成跳 Chrome 的入口 */
    private void injectAppHooks(WebView view) {
        String js =
            "(function(){try{" +
            "window.TeleprompterAppInfo={app:true};" +
            "var b=document.getElementById('micBtn'); if(!b) return;" +
            "if(window.SpeechRecognition||window.webkitSpeechRecognition) return;" +
            "b.onclick=function(){" +
            "  if(window.confirm('App 内置的 WebView 不带语音识别引擎，无法在应用内在线跟读。\\n\\n" +
            "点「确定」用 Chrome 打开在线版跟读（离线的「离线跟读」仍可在本应用内使用）；" +
            "点「取消」就只用自动滚动。')){" +
            "    window.TeleprompterApp.openExternal('" + ONLINE_URL + "');" +
            "  }" +
            "};" +
            "b.textContent='🎤 Chrome 跟读';" +
            "}catch(e){}})()";
        view.evaluateJavascript(js, null);
    }

    private static String guessMime(String path) {
        if (path.endsWith(".html")) return "text/html";
        if (path.endsWith(".js"))   return "application/javascript";
        if (path.endsWith(".css"))  return "text/css";
        if (path.endsWith(".png"))  return "image/png";
        if (path.endsWith(".jpg") || path.endsWith(".jpeg")) return "image/jpeg";
        if (path.endsWith(".svg"))  return "image/svg+xml";
        if (path.endsWith(".docx")) return
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        if (path.endsWith(".txt"))  return "text/plain";
        return "application/octet-stream";
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_FILE_CHOOSER && fileCallback != null) {
            Uri[] out = null;
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                out = new Uri[]{ data.getData() };
            }
            fileCallback.onReceiveValue(out);
            fileCallback = null;
        } else {
            super.onActivityResult(requestCode, resultCode, data);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        if (requestCode == REQ_MIC && pendingPermission != null) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
                pendingPermission.grant(pendingPermission.getResources());
            } else {
                pendingPermission.deny();
                Toast.makeText(this, "没给麦克风权限：「离线跟读」用不了，自动滚动不受影响", Toast.LENGTH_LONG).show();
            }
            pendingPermission = null;
        } else {
            super.onRequestPermissionsResult(requestCode, permissions, results);
        }
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (web != null) web.destroy();
        super.onDestroy();
    }

    /** 暴露给页面的最小桥：跳外部浏览器 */
    class Bridge {
        @JavascriptInterface
        public void openExternal(String url) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            } catch (Exception e) {
                Toast.makeText(MainActivity.this, "没有能打开网页的应用", Toast.LENGTH_SHORT).show();
            }
        }
    }
}
