package com.mavis.grabber;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.JSObject;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * MainActivity - hosts the Capacitor WebView and exposes native grabber
 * functionality directly through a JavascriptInterface.
 *
 * JS side:
 *   window.GrabberNative.call(method, argsJson, callbackId)
 *     -> dispatches 'grabber:result:<id>' with {ok, data|error}
 *     -> dispatches 'grabber:progress:<id>' for download progress events
 *
 * This bypasses Capacitor's plugin call system (PluginCall) so we don't
 * need a full Capacitor plugin registration — methods are dispatched
 * directly to GrabberBridge.
 */
public class MainActivity extends BridgeActivity {

    private static MainActivity instance;
    private GrabberBridge grabber;
    private WebView wv;

    public static MainActivity get() { return instance; }
    public WebView getWV() { return wv; }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        instance = this;

        wv = this.bridge.getWebView();
        WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setLoadWithOverviewMode(true);
        ws.setUseWideViewPort(true);
        ws.setSupportZoom(false);
        ws.setAllowFileAccess(true);

        wv.addJavascriptInterface(new GrabberNative(), "GrabberNative");

        // Instantiate the bridge directly (not as a Capacitor plugin) so we
        // don't depend on plugin registration order.
        grabber = new GrabberBridge();
        grabber.setActivity(this);

        // Inject a JS shim that exposes the native bridge methods as window.Grabber.bridge.*
        // and translates callback promises into window events.
        final String shim =
            "(function(){\n" +
            "  if (window.Grabber && window.Grabber.native) return;\n" +
            "  window.Grabber = window.Grabber || {};\n" +
            "  window.Grabber.native = true;\n" +
            "  function cbId(){ return 'cb' + Math.random().toString(36).slice(2); }\n" +
            "  function once(ch, cb){\n" +
            "    var h = function(e){ window.removeEventListener(ch, h); cb(JSON.parse(e.detail)); };\n" +
            "    window.addEventListener(ch, h);\n" +
            "  }\n" +
            "  function call(method, args, onEvt){\n" +
            "    return new Promise(function(res, rej){\n" +
            "      var id = cbId();\n" +
            "      if (onEvt) window.addEventListener('grabber:progress:' + id, function(e){\n" +
            "        try { onEvt(JSON.parse(e.detail)); } catch(_){}\n" +
            "      });\n" +
            "      once('grabber:result:' + id, function(d){ d.ok ? res(d.data) : rej(new Error(d.error)); });\n" +
            "      window.GrabberNative.call(method, JSON.stringify(args || {}), id);\n" +
            "    });\n" +
            "  }\n" +
            "  window.Grabber.bridge = {\n" +
            "    fetch:       function(url){ return call('fetch', {url:url}); },\n" +
            "    download:    function(args, onEvt){ return call('download', args, onEvt); },\n" +
            "    share:       function(p){ return call('share', {path:p}); },\n" +
            "    shareUrl:    function(u){ return call('shareUrl', {url:u}); },\n" +
            "    deleteFile:  function(p){ return call('deleteFile', {path:p}); },\n" +
            "    getClipboard:function(){ return call('getClipboard', {}); },\n" +
            "    setClipboard:function(t){ return call('setClipboard', {text:t}); },\n" +
            "    setBackend:  function(a){ return call('setBackend', a); }\n" +
            "  };\n" +
            "})();";
        wv.evaluateJavascript(shim, null);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (wv.canGoBack()) { wv.goBack(); return true; }
        }
        return super.onKeyDown(keyCode, event);
    }

    /** Called by GrabberBridge when a download progress event should be forwarded to JS */
    public void emitProgress(final String callbackId, final String type, final int percent, final String text) {
        runOnUiThread(() -> {
            try {
                StringBuilder sb = new StringBuilder();
                sb.append("window.dispatchEvent(new CustomEvent('grabber:progress:")
                  .append(callbackId).append("',{detail:JSON.stringify({type:'")
                  .append(type).append("'");
                if (percent >= 0) sb.append(",percent:").append(percent);
                sb.append(",text:").append(jsonString(text));
                sb.append("})}))");
                wv.evaluateJavascript(sb.toString(), null);
            } catch (Exception ignored) {}
        });
    }

    /** Called by GrabberBridge to deliver final result/error to JS */
    public void emitResult(final String callbackId, final boolean ok, final String error, final JSObject data) {
        runOnUiThread(() -> {
            try {
                StringBuilder sb = new StringBuilder();
                sb.append("window.dispatchEvent(new CustomEvent('grabber:result:")
                  .append(callbackId).append("',{detail:JSON.stringify({ok:").append(ok);
                if (error != null) sb.append(",error:").append(jsonString(error));
                if (data != null) sb.append(",data:").append(data.toString());
                sb.append("})}))");
                wv.evaluateJavascript(sb.toString(), null);
            } catch (Exception ignored) {}
        });
    }

    /** JavascriptInterface exposed to the WebView */
    public class GrabberNative {
        @JavascriptInterface
        public void call(final String method, final String argsJson, final String callbackId) {
            new Thread(() -> {
                try {
                    JSONObject args = argsJson == null || argsJson.isEmpty() ? new JSONObject() : new JSONObject(argsJson);
                    grabber.dispatch(method, args, callbackId, MainActivity.this);
                } catch (Throwable t) {
                    emitResult(callbackId, false, t.getMessage(), null);
                }
            }).start();
        }
    }

    private static String jsonString(String s) {
        if (s == null) return "\"\"";
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\"";
    }
}
