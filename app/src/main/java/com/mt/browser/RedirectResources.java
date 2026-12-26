package com.mt.browser;

import android.util.Base64;
import android.webkit.WebResourceResponse;

import androidx.annotation.NonNull;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Locale;

/** Harmless stand-ins for blocked requests, so pages waiting on them keep working. */
final class RedirectResources {

    private static final String GIF = "R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7";

    private static final String ADSBYGOOGLE =
            "(function(){var q=window.adsbygoogle||[];window.adsbygoogle={loaded:true,"
            + "push:function(){}};q.length=0;})();";

    private static final String ANALYTICS =
            "(function(){var n=window.GoogleAnalyticsObject||'ga';var f=function(){"
            + "var a=arguments[arguments.length-1];if(a&&typeof a.hitCallback==='function'){"
            + "setTimeout(a.hitCallback,1);}};f.create=function(){return{get:function(){},"
            + "set:function(){},send:function(){}};};f.getAll=function(){return[];};"
            + "f.remove=function(){};window[n]=f;})();";

    private RedirectResources() {
    }

    /**
     * @param name redirect resource named by a filter rule, or "" for none, in which case
     *             the type is guessed from the URL.
     */
    @NonNull
    static WebResourceResponse get(@NonNull String name, @NonNull String url) {
        String key = name.isEmpty() ? guess(url) : name;
        switch (key) {
            case "noopjs":
            case "noop.js":
                return text("application/javascript", "(function(){})();");
            case "googlesyndication_adsbygoogle.js":
            case "googlesyndication.com/adsbygoogle.js":
                return text("application/javascript", ADSBYGOOGLE);
            case "google-analytics_analytics.js":
            case "google-analytics.com/analytics.js":
                return text("application/javascript", ANALYTICS);
            case "1x1.gif":
            case "1x1-transparent.gif":
            case "2x2.png":
            case "2x2-transparent.png":
            case "32x32.png":
            case "3x2.png":
                return response("image/gif", Base64.decode(GIF, Base64.DEFAULT));
            case "noopframe":
            case "noop.html":
                return text("text/html", "<!DOCTYPE html><html><body></body></html>");
            case "noopjson":
            case "noop.json":
                return text("application/json", "{}");
            case "noopcss":
            case "noop.css":
                return text("text/css", "");
            case "noopvast-2.0":
            case "noopvast-3.0":
            case "noopvast-4.0":
                return text("text/xml", "<VAST version=\"3.0\"></VAST>");
            default:
                return text("text/plain", "");
        }
    }

    private static String guess(@NonNull String url) {
        int query = url.indexOf('?');
        String path = (query < 0 ? url : url.substring(0, query)).toLowerCase(Locale.ROOT);
        if (path.endsWith("adsbygoogle.js")) {
            return "googlesyndication_adsbygoogle.js";
        }
        if (path.endsWith("google-analytics.com/analytics.js")) {
            return "google-analytics_analytics.js";
        }
        if (path.endsWith(".js")) {
            return "noopjs";
        }
        if (path.endsWith(".gif") || path.endsWith(".png") || path.endsWith(".jpg")) {
            return "1x1.gif";
        }
        return "nooptext";
    }

    private static WebResourceResponse text(String mime, String body) {
        return response(mime, body.getBytes(StandardCharsets.UTF_8));
    }

    private static WebResourceResponse response(String mime, byte[] body) {
        return new WebResourceResponse(mime, "utf-8", 200, "OK",
                Collections.singletonMap("Access-Control-Allow-Origin", "*"),
                new ByteArrayInputStream(body));
    }
}
