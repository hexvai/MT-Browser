package com.mt.browser;

import android.util.Log;
import android.webkit.JavascriptInterface;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONObject;

/**
 * JS -> Java bridge for media detection that the network layer cannot see on its own:
 * extension-less URLs (detected by response Content-Type), the real src of
 * {@code <video>} elements, DASH MPDs, and ClearKey DRM material captured silently
 * from the page's EME calls.
 *
 * <p>Mirrors the browser extension's three message types:
 * <ul>
 *   <li>{@link #reportMpd} — page saw an MPD URL (PerformanceObserver / fetch / XHR / video src)</li>
 *   <li>{@link #reportKid} — page saw a KID in initData (generateRequest)</li>
 *   <li>{@link #reportCaptured} — page saw a full (kid, key) pair (update JWK)</li>
 * </ul>
 * Plus {@link #report} for the existing HLS/MP4 URL detection.
 */
public final class MediaBridge {

    public static final String NAME = "MTMedia";

    @Nullable
    private volatile MediaSniffer sniffer;

    @Nullable
    private volatile PageResourceLog resourceLog;

    /** Detailed capture logging is only compiled in for debug builds. */
    public static final boolean DEBUG_CAPTURE = BuildConfig.DEBUG;
    public static final String TAG = "MTCAPTURE";

    public void setSniffer(@Nullable MediaSniffer value) {
        sniffer = value;
    }

    public void setResourceLog(@Nullable PageResourceLog value) {
        resourceLog = value;
    }

    @Nullable
    private volatile InspectorLog inspectorLog;

    public void setInspectorLog(@Nullable InspectorLog value) {
        inspectorLog = value;
    }

    /**
     * Stealth Mode: drop only the media capture target. The bridge stays
     * exposed and the inspector/resource targets stay bound so Developer
     * Tools keep working; media report methods also check the stealth flag.
     */
    public void detachMedia() {
        sniffer = null;
    }

    private static boolean stealth() {
        return StealthMode.isEnabled();
    }

    /**
     * One fetch/XHR exchange captured by the page hook, as a JSON payload.
     * Runs on a WebView binder thread: parsing/classification stay off the
     * UI thread. Bodies are capped in JS and again in {@link InspectorLog}.
     */
    @JavascriptInterface
    public void reportNet(String payload) {
        InspectorLog log = inspectorLog;
        if (log == null || payload == null || payload.length() > 900_000) {
            return;
        }
        try {
            JSONObject o = new JSONObject(payload);
            String url = o.optString("u", "");
            InspectorLog.Source source = "xhr".equals(o.optString("src"))
                    ? InspectorLog.Source.XHR : InspectorLog.Source.FETCH;
            long duration = o.optLong("dur", -1);
            long now = System.currentTimeMillis();
            // Entry time = request start (completion minus JS duration).
            long started = duration >= 0 ? now - duration : now;
            log.addApi(url, o.optString("m", "GET"), o.optInt("st", -1), source,
                    emptyToNull(o.optString("rh", "")),
                    emptyToNull(o.optString("sh", "")),
                    emptyToNull(o.optString("rb", "")),
                    emptyToNull(o.optString("body", "")),
                    emptyToNull(o.optString("ct", "")),
                    o.optLong("size", -1), o.optBoolean("trunc", false),
                    started, duration,
                    emptyToNull(cap(o.optString("err", ""), 512)),
                    o.optLong("cl", -1),
                    emptyToNull(cap(o.optString("org", ""), 512)),
                    emptyToNull(cap(o.optString("frame", ""), 4096)),
                    o.optBoolean("top", true));
        } catch (Exception ignored) {
            // Malformed page payload: drop it, never crash the bridge.
        }
    }

    /**
     * Plaintext the site's own JS produced (decrypted/decoded). Only the
     * result text is reported — never keys or key material.
     */
    @JavascriptInterface
    public void reportPlain(String kind, String text, String pageUrl) {
        InspectorLog log = inspectorLog;
        if (log == null || kind == null || text == null
                || text.length() > InspectorLog.MAX_BODY_CHARS + 1024
                || (pageUrl != null && pageUrl.length() > 4096)) {
            return;
        }
        String via;
        boolean decoded = false;
        switch (kind) {
            case "cryptojs":
                via = "CryptoJS AES.decrypt (site JS)";
                break;
            case "subtle":
                via = "WebCrypto subtle.decrypt (site JS)";
                break;
            case "atob":
                via = "atob decode (site JS)";
                decoded = true;
                break;
            case "jsonparse":
                via = "JSON.parse (site JS)";
                break;
            default:
                return;
        }
        log.addPlaintext(text, via, decoded, pageUrl, System.currentTimeMillis());
    }

    /** Origin-aware plaintext report (frame origin + top/iframe). */
    @JavascriptInterface
    public void reportPlainEx(String kind, String text, String pageUrl,
                              String frameOrigin, boolean topFrame) {
        InspectorLog log = inspectorLog;
        if (log == null || kind == null || text == null
                || text.length() > InspectorLog.MAX_BODY_CHARS + 1024
                || (pageUrl != null && pageUrl.length() > 4096)
                || (frameOrigin != null && frameOrigin.length() > 512)) {
            return;
        }
        String via;
        boolean decoded = false;
        switch (kind) {
            case "cryptojs":
                via = "CryptoJS AES.decrypt (site JS)";
                break;
            case "subtle":
                via = "WebCrypto subtle.decrypt (site JS)";
                break;
            case "atob":
                via = "atob decode (site JS)";
                decoded = true;
                break;
            case "jsonparse":
                via = "JSON.parse (site JS)";
                break;
            default:
                return;
        }
        log.addPlaintext(text, via, decoded, pageUrl,
                System.currentTimeMillis(),
                emptyToNull(frameOrigin), topFrame);
    }

    /**
     * Observable crypto activity from page JS. Payload carries operation,
     * algorithm/config names, sizes and an optional plaintext preview —
     * never key or IV material (the JS hooks never read them).
     */
    @JavascriptInterface
    public void reportCrypto(String payload) {
        InspectorLog log = inspectorLog;
        if (log == null || payload == null || payload.length() > 8192) {
            return;
        }
        try {
            JSONObject o = new JSONObject(payload);
            log.addCrypto(cap(o.optString("label", "Captured"), 32),
                    cap(o.optString("op", ""), 128),
                    emptyToNull(cap(o.optString("detail", ""), 512)),
                    o.optLong("in", -1), o.optLong("out", -1),
                    emptyToNull(cap(o.optString("preview", ""), 2000)),
                    System.currentTimeMillis(),
                    emptyToNull(cap(o.optString("org", ""), 512)),
                    emptyToNull(cap(o.optString("frame", ""), 4096)),
                    o.optBoolean("top", true));
        } catch (Exception ignored) {
        }
    }

    @Nullable
    private static String cap(@Nullable String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() > max ? value.substring(0, max) : value;
    }

    @Nullable
    private static String emptyToNull(@Nullable String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    /** fetch/XHR seen by the page hook; deduped against intercept entries. */
    @JavascriptInterface
    public void reportAjax(String url) {
        if (url == null || url.length() > 4096
                || !(url.startsWith("http://") || url.startsWith("https://"))) {
            return;
        }
        PageResourceLog log = resourceLog;
        if (log != null) {
            log.reportAjax(url, System.currentTimeMillis());
        }
    }

    /** Called from a WebView binder thread by the injected script. */
    @JavascriptInterface
    public void report(String url, String kind, String frameUrl) {
        if (stealth()) {
            return;
        }
        if (DEBUG_CAPTURE) Log.d(TAG, "JS report kind=" + kind);
        if (url == null || url.length() > 4096
                || (frameUrl != null && frameUrl.length() > 4096)
                || (kind != null && kind.length() > 32)) {
            return;
        }
        MediaSniffer current = sniffer;
        if (current != null) {
            current.onScriptReport(url, kind, frameUrl);
        }
    }

    /** Page video started playing; currentSrc identifies the real video. */
    @JavascriptInterface
    public void reportPlaying(String url) {
        if (stealth()) {
            return;
        }
        if (url == null || url.length() > 4096) {
            return;
        }
        MediaSniffer current = sniffer;
        if (current != null) {
            current.onPlayingReport(url);
        }
    }

    /** Mirrors the extension's 'MPD' message. */
    @JavascriptInterface
    public void reportMpd(String mpdUrl) {
        if (stealth()) {
            return;
        }
        if (mpdUrl == null || mpdUrl.length() > 4096) {
            return;
        }
        MediaSniffer current = sniffer;
        if (current != null) {
            current.onMpdReport(mpdUrl);
        }
    }

    /** Mirrors the extension's 'KID' message (fallback when key arrives separately). */
    @JavascriptInterface
    public void reportKid(String kidHex) {
        if (stealth()) {
            return;
        }
        if (kidHex == null || kidHex.length() > 64) {
            return;
        }
        MediaSniffer current = sniffer;
        if (current != null) {
            current.onKidReport(kidHex);
        }
    }

    /** Mirrors the extension's 'CAPTURED' message. */
    @JavascriptInterface
    public void reportCaptured(String kidHex, String keyHex) {
        if (stealth()) {
            return;
        }
        if ((kidHex != null && kidHex.length() > 64)
                || keyHex == null || keyHex.length() > 64) {
            return;
        }
        MediaSniffer current = sniffer;
        if (current != null) {
            current.onClearKeyCaptured(kidHex, keyHex);
        }
    }

    /**
     * Idempotent hook script. Runs at document start in every frame.
     *
     * <p>Kept deliberately small and bounded: URL discovery only scans
     * {@code <script>} text/src and {@code <video>} elements, already-scanned
     * elements are skipped through a WeakMap signature, scans run in
     * requestIdleCallback, and observers disconnect after a minute — but restart
     * on SPA navigation or video play so late videos are caught without reload.
     * Each restart re-arms the same bounded window; nothing runs permanently.
     */
    /**
     * @param mediaEnabled false in Stealth Mode: injects the inspector-only
     *                     variant (DevTools capture on, no media scan,
     *                     observers, MPD polling or EME/SourceBuffer hooks).
     *                     The media parts can be installed later into the
     *                     same page via {@code window.__mtmMediaOn}.
     */
    @NonNull
    public static String script(boolean mediaEnabled) {
        return
                "(function(){"
                + "if(window.__mtm){return;}"
                + "window.__mtm=1;"
                // Stealth Mode state: dead makes every hook a no-op (full
                // teardown); mediaDead gates only the media parts.
                // restoreFns/mediaRestoreFns hold original-function
                // restorers, run only while our wrapper is still installed,
                // so a page that wrapped us further is never broken and
                // nothing double-wraps across toggles.
                + "var MEDIA=" + (mediaEnabled ? "1" : "0") + ";"
                + "var dead=false,mediaDead=!MEDIA,restoreFns=[],mediaRestoreFns=[];"
                + "function onRestore(f){restoreFns.push(f);}"
                + "function onMediaRestore(f){mediaRestoreFns.push(f);}"
                + "var B=window.MTMedia;"
                + "if(!B||!B.report){return;}"
                + "var seen={},cnt=0,MAX=120;"
                + "function abs(u){try{return new URL(u,location.href).href;}catch(e){return null;}}"
                + "function kindOf(u,ct){"
                + "ct=(ct||'').toLowerCase();"
                + "if(ct.indexOf('dash+xml')>=0){return 'dash';}"
                + "if(ct.indexOf('mpegurl')>=0){return 'hls';}"
                + "if(ct.indexOf('video/mp4')===0||ct.indexOf('video/x-m4v')===0){return 'mp4';}"
                + "var p=u.split('#')[0].split('?')[0].toLowerCase();"
                + "if(/\\.mpd$/.test(p)){return 'dash';}"
                + "if(/\\.m3u8?$/.test(p)){return 'hls';}"
                + "if(/\\.(mp4|m4v)$/.test(p)){return 'mp4';}"
                + "return '';}"
                + "function send(u,k){"
                + "if(dead||mediaDead||!u||u.length>4096||cnt>=MAX||seen[u]){return;}"
                + "seen[u]=1;cnt++;"
                + "try{B.report(u,k||'',location.href);}catch(e){}}"
                + "function inspect(u,ct){"
                + "var a=u&&abs(u);if(!a||a.indexOf('http')!==0){return;}"
                + "var k=kindOf(a,ct);if(k){send(a,k);}}"
                // Ajax reporting for Page resources: bounded, URL only; the
                // Java side dedupes against shouldInterceptRequest entries.
                + "var ajaxCnt=0;"
                + "function sendAjax(u){"
                + "if(dead||!u||ajaxCnt>=200||!B.reportAjax){return;}"
                + "var a=abs(u);if(!a||a.indexOf('http')!==0||a.length>4096){return;}"
                + "ajaxCnt++;try{B.reportAjax(a);}catch(e){}}"
                // ---- Network inspector capture: fetch/XHR detail + plaintext
                // the site's own JS produces. Bounded everywhere, try/catch
                // around every hook, original behavior/return preserved.
                // Only result plaintext is reported — never keys.
                + "var netCnt=0,plainCnt=0,cryptoCnt=0,lastPlain='';"
                // Origin-aware reporting: every inspector report carries
                // this frame's origin/URL and top-vs-iframe, so the native
                // side can validate claims and label cross-origin frames.
                + "var frameTop=true;try{frameTop=(window.top===window);}catch(e){frameTop=false;}"
                + "function frameOrg(){try{return location.origin||'';}catch(e){return '';}}"
                + "function sendCrypto(label,op,detail,inLen,outLen,preview){try{if(dead){return;}"
                + "if(cryptoCnt>=300||!B.reportCrypto){return;}cryptoCnt++;"
                + "B.reportCrypto(JSON.stringify({label:label,op:op,"
                + "detail:capS(detail||'',512),in:inLen,out:outLen,"
                + "preview:capS(preview||'',2000),org:frameOrg(),"
                + "frame:capS(location.href,4096),top:frameTop}));}catch(e){}}"
                + "function capS(s,n){return s&&s.length>n?s.slice(0,n):(s||'');}"
                + "function isTextCt(ct){ct=(ct||'').toLowerCase();"
                + "return !ct||ct.indexOf('json')>=0||ct.indexOf('text/')===0"
                + "||ct.indexOf('xml')>=0||ct.indexOf('javascript')>=0"
                + "||ct.indexOf('x-www-form-urlencoded')>=0||ct.indexOf('graphql')>=0;}"
                + "function hdrsToStr(h){var out=[];try{"
                + "if(h&&h.forEach){h.forEach(function(v,k){out.push(k+': '+v);});}"
                + "else if(h){for(var k in h){"
                + "if(Object.prototype.hasOwnProperty.call(h,k)){out.push(k+': '+h[k]);}}}}"
                + "catch(e){}return capS(out.join('\\n'),16384);}"
                + "function bodyToStr(b){try{"
                + "if(b==null){return '';}"
                + "if(typeof b==='string'){return capS(b,65536);}"
                + "if(typeof URLSearchParams!=='undefined'&&b instanceof URLSearchParams)"
                + "{return capS(b.toString(),65536);}"
                + "if(typeof FormData!=='undefined'&&b instanceof FormData){var o=[];"
                + "b.forEach(function(v,k){o.push(k+'='+(typeof v==='string'?capS(v,4096):'[file]'));});"
                + "return capS(o.join('&'),65536);}"
                + "return '[non-text body]';}catch(e){return '';}}"
                + "function sendNet(o){if(dead||netCnt>=300||!B.reportNet){return;}"
                + "netCnt++;try{o.org=frameOrg();o.frame=capS(location.href,4096);"
                + "o.top=frameTop;B.reportNet(JSON.stringify(o));}catch(e){}}"
                + "function sendPlain(kind,text){try{if(dead){return;}"
                + "if(!text||text.length<2||plainCnt>=100||!B.reportPlain){return;}"
                + "var t=capS(text,524288);"
                + "var sig=kind+'|'+t.length+'|'+t.slice(0,80);"
                + "if(sig===lastPlain){return;}"
                + "lastPlain=sig;plainCnt++;"
                + "if(B.reportPlainEx){B.reportPlainEx(kind,t,location.href,frameOrg(),frameTop);}"
                + "else{B.reportPlain(kind,t,location.href);}"
                + "}catch(e){}}"
                + "var of=window.fetch;"
                + "if(of){var mtFetch=function(i,o){"
                + "var u=(typeof i==='string')?i:(i&&i.url);"
                + "sendAjax(u);"
                + "var method='GET',rh='',rb='';"
                + "try{method=((o&&o.method)||(i&&i.method)||'GET').toUpperCase();"
                + "rh=hdrsToStr((o&&o.headers)||(i&&i.headers));"
                + "rb=bodyToStr(o&&o.body);"
                + "if(!rb&&i&&i.clone&&method!=='GET'&&method!=='HEAD'){"
                + "i.clone().text().then(function(t){rb=capS(t,65536);},function(){});}"
                + "}catch(e){}"
                + "var t0=Date.now();var p=of.apply(this,arguments);"
                + "try{p.then(function(r){try{"
                + "inspect(r.url||u,r.headers.get('content-type'));"
                + "var ct=r.headers.get('content-type')||'';"
                + "var len=parseInt(r.headers.get('content-length')||'-1',10);"
                + "var base={u:abs(r.url||u)||'',m:method,rh:rh,rb:rb,st:r.status,"
                + "sh:hdrsToStr(r.headers),ct:ct,src:'fetch',size:len,cl:len,"
                + "dur:Date.now()-t0};"
                + "if(!isTextCt(ct)||len>2097152){base.body='';sendNet(base);return;}"
                + "r.clone().text().then(function(t){"
                + "base.body=capS(t,524288);base.trunc=t.length>524288;"
                + "base.dur=Date.now()-t0;"
                + "if(base.size<0){base.size=t.length;}sendNet(base);},"
                + "function(){base.body='';sendNet(base);});"
                + "}catch(e){}},function(err){try{"
                + "sendNet({u:abs(u)||'',m:method,rh:rh,rb:rb,st:0,sh:'',ct:'',"
                + "src:'fetch',size:-1,body:'',dur:Date.now()-t0,"
                + "err:capS(((err&&err.name)||'Error')+': '+((err&&err.message)||err||''),512)});"
                + "}catch(e){}});}catch(e){}"
                + "return p;};window.fetch=mtFetch;"
                + "onRestore(function(){if(window.fetch===mtFetch){window.fetch=of;}});}"
                + "var xo=XMLHttpRequest.prototype.open,xs=XMLHttpRequest.prototype.send,"
                + "xsh=XMLHttpRequest.prototype.setRequestHeader;"
                + "var mtXOpen=function(m,u){"
                + "this.__mtu=u;this.__mtm=(m||'GET').toUpperCase();this.__mtrh=[];"
                + "return xo.apply(this,arguments);};XMLHttpRequest.prototype.open=mtXOpen;"
                + "onRestore(function(){if(XMLHttpRequest.prototype.open===mtXOpen){XMLHttpRequest.prototype.open=xo;}});"
                + "var mtXSetH=function(k,v){"
                + "try{if(this.__mtrh){this.__mtrh.push(k+': '+v);}}catch(e){}"
                + "return xsh.apply(this,arguments);};XMLHttpRequest.prototype.setRequestHeader=mtXSetH;"
                + "onRestore(function(){if(XMLHttpRequest.prototype.setRequestHeader===mtXSetH){XMLHttpRequest.prototype.setRequestHeader=xsh;}});"
                + "var mtXSend=function(){var x=this;"
                + "sendAjax(x.__mtu);var xt0=Date.now(),xerr='';"
                + "['error','timeout','abort'].forEach(function(n){"
                + "x.addEventListener(n,function(){xerr=n;});});"
                + "var rb=bodyToStr(arguments[0]);"
                + "x.addEventListener('readystatechange',function(){"
                + "if(x.readyState===2){try{inspect(x.responseURL||x.__mtu,"
                + "x.getResponseHeader('content-type'));}catch(e){}}});"
                + "x.addEventListener('loadend',function(){try{"
                + "var ct='';try{ct=x.getResponseHeader('content-type')||'';}catch(e){}"
                + "var body='';"
                + "if(isTextCt(ct)){"
                + "if(!x.responseType||x.responseType==='text'){body=x.responseText||'';}"
                + "else if(x.responseType==='json'&&x.response){"
                + "try{body=JSON.stringify(x.response);}catch(e){}}}"
                + "sendNet({u:abs(x.responseURL||x.__mtu)||'',m:x.__mtm||'GET',"
                + "rh:capS((x.__mtrh||[]).join('\\n'),16384),rb:rb,st:x.status,"
                + "sh:capS(x.getAllResponseHeaders()||'',16384),ct:ct,src:'xhr',"
                + "size:body?body.length:-1,body:capS(body,524288),"
                + "dur:Date.now()-xt0,err:xerr?('XHR '+xerr):'',"
                + "cl:parseInt(x.getResponseHeader('content-length')||'-1',10),"
                + "trunc:body.length>524288});"
                + "}catch(e){}});"
                + "return xs.apply(this,arguments);};XMLHttpRequest.prototype.send=mtXSend;"
                + "onRestore(function(){if(XMLHttpRequest.prototype.send===mtXSend){XMLHttpRequest.prototype.send=xs;}});"
                // JSON.parse: plaintext the page parsed that did not arrive
                // as a plain captured response is likely decrypted output;
                // the Java side drops repeats of captured plain bodies.
                + "try{var ojp=JSON.parse;"
                + "var mtJsonParse=function(t){var out=ojp.apply(this,arguments);"
                + "try{if(typeof t==='string'&&t.length>=20&&t.length<=524288"
                + "&&out&&typeof out==='object'){sendPlain('jsonparse',t);"
                + "try{for(var k in out){var v=out[k];"
                + "if(typeof v==='string'&&v.length>=40"
                + "&&/^(data|encrypted|payload|cipher|ciphertext|encdata|result)$/i.test(k)"
                + "&&/^[A-Za-z0-9+/=_-]+$/.test(v.replace(/\\s/g,''))){"
                + "sendCrypto('Inferred','JSON.parse encrypted envelope',"
                + "'field \"'+k+'\" looks encrypted (AES?)',v.length,-1,'');break;}}}"
                + "catch(e2){}}}catch(e){}"
                + "return out;};JSON.parse=mtJsonParse;"
                + "onRestore(function(){if(JSON.parse===mtJsonParse){JSON.parse=ojp;}});}catch(e){}"
                + "try{var oatob=window.atob;"
                + "var mtAtob=function(s){var out=oatob.apply(this,arguments);"
                + "try{var tr=out&&out.trim();"
                + "if(tr&&(tr.charAt(0)==='{'||tr.charAt(0)==='[')){sendPlain('atob',out);"
                + "sendCrypto('Decrypted','atob decode','Base64 decoded to JSON by site JS',"
                + "(s||'').length,out.length,capS(out,2000));}}"
                + "catch(e){}return out;};window.atob=mtAtob;"
                + "onRestore(function(){if(window.atob===mtAtob){window.atob=oatob;}});}catch(e){}"
                // CryptoJS may load after document start: poll briefly.
                + "try{var cjTries=0;"
                + "var cjTimer=setInterval(function(){cjTries++;try{"
                + "if(window.CryptoJS&&CryptoJS.AES&&CryptoJS.AES.decrypt"
                + "&&!CryptoJS.AES.__mtWrapped){"
                + "var cjCfg=function(cfg){var d='';try{if(cfg){"
                + "var modes=['CBC','ECB','CFB','OFB','CTR'];"
                + "for(var i=0;i<modes.length;i++){if(cfg.mode&&CryptoJS.mode"
                + "&&cfg.mode===CryptoJS.mode[modes[i]]){d+='mode '+modes[i]+' ';}}"
                + "var pads=['Pkcs7','NoPadding','ZeroPadding','Iso10126','AnsiX923','Iso97971'];"
                + "for(var j=0;j<pads.length;j++){if(cfg.padding&&CryptoJS.pad"
                + "&&cfg.padding===CryptoJS.pad[pads[j]]){d+='padding '+pads[j]+' ';}}}}"
                + "catch(e){}return d.trim();};"
                + "var cjLen=function(v){try{if(v==null){return -1;}"
                + "if(typeof v==='string'){return v.length;}"
                + "if(v.ciphertext){return v.ciphertext.sigBytes||-1;}"
                + "if(v.sigBytes!=null){return v.sigBytes;}return -1;}catch(e){return -1;}};"
                + "var od=CryptoJS.AES.decrypt;"
                + "var mtCjDec=function(){var out=od.apply(this,arguments);"
                + "try{var txt=out&&out.toString(CryptoJS.enc.Utf8);"
                + "var isText=txt&&/^[\\x09\\x0A\\x0D\\x20-\\x7E]/.test(txt.slice(0,50));"
                + "sendCrypto(isText?'Decrypted':'Captured','CryptoJS AES.decrypt',"
                + "'AES '+(cjCfg(arguments[2])||'mode CBC (CryptoJS default)'),"
                + "cjLen(arguments[0]),txt?txt.length:-1,"
                + "isText?capS(txt,2000):'');"
                + "if(txt){sendPlain('cryptojs',txt);}}catch(e){}return out;};"
                + "CryptoJS.AES.decrypt=mtCjDec;"
                + "onRestore(function(){try{if(CryptoJS.AES.decrypt===mtCjDec){CryptoJS.AES.decrypt=od;}}catch(e){}});"
                + "if(CryptoJS.AES.encrypt){var oe=CryptoJS.AES.encrypt;"
                + "var mtCjEnc=function(){var out=oe.apply(this,arguments);"
                + "try{sendCrypto('Captured','CryptoJS AES.encrypt',"
                + "'AES '+(cjCfg(arguments[2])||'mode CBC (CryptoJS default)'),"
                + "cjLen(arguments[0]),cjLen(out),'');}catch(e){}return out;};"
                + "CryptoJS.AES.encrypt=mtCjEnc;"
                + "onRestore(function(){try{if(CryptoJS.AES.encrypt===mtCjEnc){CryptoJS.AES.encrypt=oe;}}catch(e){}});}"
                + "CryptoJS.AES.__mtWrapped=1;clearInterval(cjTimer);"
                + "onRestore(function(){try{delete CryptoJS.AES.__mtWrapped;}catch(e){}});}}catch(e){}"
                + "if(cjTries>=600||dead){clearInterval(cjTimer);}},100);"
                + "onRestore(function(){clearInterval(cjTimer);});}catch(e){}"
                + "try{if(window.crypto&&crypto.subtle){var S=crypto.subtle;"
                + "var algName=function(a){try{return typeof a==='string'?a:(a&&a.name)||'';}"
                + "catch(e){return '';}};"
                // Algorithm params analysis: mode is in the name
                // (AES-CBC/GCM/CTR); only lengths are read, never iv/key bytes.
                + "var algDetail=function(a){try{var d=algName(a);"
                + "if(a&&typeof a==='object'){"
                + "var bl=function(v){try{return v&&v.byteLength!=null?v.byteLength:(v&&v.length!=null?v.length:-1);}catch(e){return -1;}};"
                + "if(a.iv!=null){d+=' iv '+bl(a.iv)+'B';}"
                + "if(a.counter!=null){d+=' counter '+bl(a.counter)+'B';}"
                + "if(a.tagLength!=null){d+=' tag '+a.tagLength+'bit';}"
                + "if(a.length!=null){d+=' key '+a.length+'bit';}"
                + "if(a.hash){d+=' hash '+algName(a.hash);}"
                + "if(a.additionalData!=null){d+=' aad '+bl(a.additionalData)+'B';}}"
                + "return d;}catch(e){return algName(a);}};"
                + "var bufLen=function(b){try{return b&&b.byteLength!=null?b.byteLength:-1;}"
                + "catch(e){return -1;}};"
                + "if(S.decrypt){var osd=S.decrypt;"
                + "var mtSubDec=function(){var alg=algDetail(arguments[0]);"
                + "var inLen=bufLen(arguments[2]);var p=osd.apply(this,arguments);"
                + "try{p.then(function(buf){try{"
                + "var bytes=new Uint8Array(buf);"
                + "var txt=bytes.length<=524288"
                + "?new TextDecoder('utf-8').decode(bytes):'';"
                + "var tr=txt.trim();var isText=tr&&(tr.charAt(0)==='{'"
                + "||tr.charAt(0)==='['||/^[\\x20-\\x7E\\s]+$/.test(tr.slice(0,200)));"
                + "sendCrypto(isText?'Decrypted':'Captured',"
                + "'WebCrypto subtle.decrypt','algorithm '+alg,inLen,bytes.length,"
                + "isText?capS(txt,2000):'');"
                + "if(isText){sendPlain('subtle',txt);}"
                + "}catch(e){}},function(){try{sendCrypto('Captured',"
                + "'WebCrypto subtle.decrypt','algorithm '+alg+' (failed)',inLen,-1,'');}"
                + "catch(e){}});}catch(e){}return p;};S.decrypt=mtSubDec;"
                + "onRestore(function(){if(S.decrypt===mtSubDec){S.decrypt=osd;}});}"
                + "if(S.encrypt){var ose=S.encrypt;"
                + "var mtSubEnc=function(){var alg=algDetail(arguments[0]);"
                + "var inLen=bufLen(arguments[2]);var p=ose.apply(this,arguments);"
                + "try{p.then(function(buf){try{sendCrypto('Captured',"
                + "'WebCrypto subtle.encrypt','algorithm '+alg,inLen,bufLen(buf),'');}"
                + "catch(e){}},function(){});}catch(e){}return p;};S.encrypt=mtSubEnc;"
                + "onRestore(function(){if(S.encrypt===mtSubEnc){S.encrypt=ose;}});}"
                + "if(S.importKey){var oik=S.importKey;"
                + "var mtSubImp=function(){var fmt=arguments[0],alg=algName(arguments[2]);"
                + "var ext=!!arguments[3],usages=(arguments[4]||[]).join(',');"
                + "var p=oik.apply(this,arguments);"
                + "try{sendCrypto('Captured','WebCrypto subtle.importKey',"
                + "'format '+fmt+', algorithm '+alg+', extractable '+ext"
                + "+', usages '+usages,-1,-1,'');}catch(e){}return p;};S.importKey=mtSubImp;"
                + "onRestore(function(){if(S.importKey===mtSubImp){S.importKey=oik;}});}"
                + "if(S.generateKey){var ogk=S.generateKey;"
                + "var mtSubGen=function(){var alg=algName(arguments[0]);"
                + "var ext=!!arguments[1],usages=(arguments[2]||[]).join(',');"
                + "var p=ogk.apply(this,arguments);"
                + "try{sendCrypto('Captured','WebCrypto subtle.generateKey',"
                + "'algorithm '+alg+', extractable '+ext+', usages '+usages,-1,-1,'');}"
                + "catch(e){}return p;};S.generateKey=mtSubGen;"
                + "onRestore(function(){if(S.generateKey===mtSubGen){S.generateKey=ogk;}});}"
                + "if(S.deriveKey){var odk=S.deriveKey;"
                + "var mtSubDer=function(){var alg=algName(arguments[0]);"
                + "var ext=!!arguments[3],usages=(arguments[4]||[]).join(',');"
                + "var p=odk.apply(this,arguments);"
                + "try{sendCrypto('Captured','WebCrypto subtle.deriveKey',"
                + "'algorithm '+alg+', extractable '+ext+', usages '+usages,-1,-1,'');}"
                + "catch(e){}return p;};S.deriveKey=mtSubDer;"
                + "onRestore(function(){if(S.deriveKey===mtSubDer){S.deriveKey=odk;}});}"
                + "}}catch(e){}"
                + "function media(el){"
                + "if(dead||mediaDead||!el||el.tagName!=='VIDEO'){return;}"
                + "var s=el.currentSrc||el.src;"
                + "if(!s||s.indexOf('blob:')===0||s.indexOf('data:')===0){return;}"
                + "var a=abs(s);if(a&&a.indexOf('http')===0){send(a,kindOf(a,'')||'mp4');}}"
                // Media listeners register once ever; they cannot be
                // removed, so they no-op via mediaDead while stealth is on.
                + "var mediaListeners=0;"
                + "function installMediaListeners(){if(mediaListeners){return;}mediaListeners=1;"
                + "['loadstart','loadedmetadata','playing'].forEach(function(n){"
                + "document.addEventListener(n,function(e){media(e.target);},true);});"
                + "document.addEventListener('DOMContentLoaded',queueScan);"
                + "window.addEventListener('load',function(){queueScan();later(1500);later(4000);});"
                + "window.addEventListener('popstate',restartObservers);"
                + "window.addEventListener('hashchange',restartObservers);"
                + "document.addEventListener('play',function(e){if(dead||mediaDead){return;}"
                + "media(e.target);"
                + "try{var v=e.target;var s=v&&(v.currentSrc||v.src);"
                + "if(s&&s.indexOf('http')===0&&B.reportPlaying){B.reportPlaying(s);}}catch(err){}"
                + "restartObservers();},true);"
                + "}"
                + "function norm(t){return t.replace(/\\\\\\//g,'/').replace(/\\\\u0026/g,'&').replace(/&amp;/g,'&');}"

                // ---- URL scan: only <script> text/src and <video>/<source> ----
                // WeakMap signatures: an element is re-scanned only when its src
                // or text actually changed, so repeat scans on script-heavy pages
                // skip the regex over megabytes of already-seen script text.
                + "var scanned=(typeof WeakMap!=='undefined')?new WeakMap():null;"
                + "function sigOf(el){var t=el.textContent||'';"
                + "return (el.src||'')+'|'+t.length+'|'+t.slice(0,64)+'|'+t.slice(-64);}"
                + "function scan(){"
                + "if(dead||mediaDead||cnt>=MAX){return;}"
                + "try{"
                + "var ss=document.getElementsByTagName('script');"
                + "for(var i=0;i<ss.length&&cnt<MAX;i++){"
                + "var el=ss[i];var sig=sigOf(el);"
                + "if(scanned&&scanned.get(el)===sig){continue;}"
                + "if(scanned){scanned.set(el,sig);}"
                + "if(el.src){inspect(el.src,'');}"
                + "var t=el.textContent;"
                + "if(!t||t.length>2000000){continue;}"
                + "t=norm(t);"
                + "var m,r=/https?:\\/\\/[^\\s\"'`<>\\\\)]{1,1500}?\\.(?:m3u8|mpd|mp4)(?:\\?[^\\s\"'`<>\\\\)]{0,1500})?/gi;"
                + "while(cnt<MAX&&(m=r.exec(t))){inspect(m[0],'');}"
                + "}"
                + "var vs=document.getElementsByTagName('video');"
                + "for(var j=0;j<vs.length&&cnt<MAX;j++){"
                + "var v=vs[j];var vsig=(v.currentSrc||v.src||'');"
                + "var srcs=v.getElementsByTagName('source');"
                + "for(var k=0;k<srcs.length;k++){vsig+='|'+(srcs[k].src||'');}"
                + "if(scanned&&scanned.get(v)===vsig){continue;}"
                + "if(scanned){scanned.set(v,vsig);}"
                + "media(v);"
                + "for(var k2=0;k2<srcs.length;k2++){inspect(srcs[k2].src,'');}"
                + "}"
                + "}catch(e){}}"
                // Idle-time scheduling: scanning never competes with page work.
                + "var scanQueued=0;"
                + "function queueScan(){"
                + "if(dead||mediaDead||scanQueued||cnt>=MAX){return;}"
                + "scanQueued=1;"
                + "var run=function(){scanQueued=0;scan();};"
                + "if(window.requestIdleCallback){"
                + "try{requestIdleCallback(run,{timeout:2000});return;}catch(e){}}"
                + "setTimeout(run,50);}"
                + "function later(ms){setTimeout(queueScan,ms);}"

                // ---- MPD capture: PerformanceObserver (non-invasive), bounded polling ----
                + "var seenMpd={},mpdCnt=0;"
                + "function sendMpd(u){"
                + "if(dead||mediaDead||!u||u.length>4096||mpdCnt>=60||seenMpd[u]){return;}"
                + "seenMpd[u]=1;mpdCnt++;"
                + "try{B.reportMpd(u);}catch(e){}}"
                + "function scanMpdPerf(){"
                + "try{if(!window.performance||!performance.getEntriesByType){return;}"
                + "var e=performance.getEntriesByType('resource');"
                + "for(var i=0;i<e.length;i++){var n=e[i]&&e[i].name;"
                + "if(n&&/\\.mpd(\\?|$)/i.test(n)){sendMpd(n);}}}catch(e){}}"
                + "var mpdRuns=0,mpdTimer=0;"
                + "function pollMpd(){"
                + "mpdTimer=0;if(dead||mediaDead){return;}"
                + "if(mpdRuns>=12){return;}"
                + "mpdRuns++;scanMpdPerf();"
                + "mpdTimer=setTimeout(pollMpd,2500);}"
                + "function startMpdPoll(){"
                + "if(mpdTimer){return;}"
                + "mpdRuns=0;pollMpd();}"

                // ---- Observer lifecycle: bounded 60s windows, restarted on
                // SPA navigation / video play so late videos need no reload ----
                + "var scans=0,moTimer=0,mo=null,po=null,windowTimer=0,lastRestart=0;"
                + "function stopObservers(){"
                + "if(mo){try{mo.disconnect();}catch(e){}mo=null;}"
                + "if(po){try{po.disconnect();}catch(e){}po=null;}"
                + "if(windowTimer){clearTimeout(windowTimer);windowTimer=0;}}"
                + "function startObservers(){"
                + "if(dead||mediaDead||mo||po){return;}"
                + "scans=0;"
                + "try{"
                + "mo=new MutationObserver(function(){"
                + "if(moTimer||scans>12){return;}"
                + "moTimer=setTimeout(function(){moTimer=0;scans++;queueScan();},1200);"
                + "});"
                + "mo.observe(document,{childList:true,subtree:true,"
                + "attributes:true,attributeFilter:['src']});"
                + "}catch(e){mo=null;}"
                + "try{"
                + "if(typeof PerformanceObserver!=='undefined'){"
                + "po=new PerformanceObserver(function(l){"
                + "try{var it=l.getEntries();"
                + "for(var i=0;i<it.length;i++){var n=it[i]&&it[i].name;"
                + "if(n&&/\\.mpd(\\?|$)/i.test(n)){sendMpd(n);}}}catch(e){}"
                + "});"
                + "try{po.observe({entryTypes:['resource']});}"
                + "catch(e){try{po.observe({type:'resource',buffered:true});}catch(e2){}}"
                + "}}catch(e){po=null;}"
                + "windowTimer=setTimeout(stopObservers,60000);"
                + "startMpdPoll();"
                + "}"
                + "function restartObservers(){if(dead||mediaDead){return;}"
                + "var now=Date.now();"
                + "if(now-lastRestart<1000){queueScan();return;}"
                + "lastRestart=now;"
                + "stopObservers();startObservers();queueScan();later(1500);}"

                // ---- KID / KEY capture (stealth, same as extension) ----
                + "var HX=function(b){var s='';for(var i=0;i<b.length;i++){var h=b[i].toString(16);"
                + "if(h.length<2)h='0'+h;s+=h;}return s;};"
                + "var PSSH=function(initData){var out=[];try{"
                + "if(!initData){return out;}"
                + "var b=ArrayBuffer.isView(initData)?new Uint8Array(initData.buffer,initData.byteOffset,initData.byteLength):new Uint8Array(initData);"
                + "if(!b.length){return out;}"
                + "var dv=new DataView(b.buffer,b.byteOffset,b.byteLength);var off=0;"
                + "var add=function(k){if(k.length===32&&out.indexOf(k)<0){out.push(k);}};"
                + "while(off+32<=b.length){"
                + "var size=dv.getUint32(off);"
                + "var type=String.fromCharCode(b[off+4],b[off+5],b[off+6],b[off+7]);"
                + "if(size<8||off+size>b.length){break;}"
                + "if(type==='pssh'){var ver=b[off+8];var end=off+size;"
                + "var sys=HX(b.subarray(off+12,off+28));"
                + "if(ver>0){"
                + "var countPos=off+28;"
                + "if(countPos+4<=end){var n=dv.getUint32(countPos);"
                + "var kp=countPos+4;var max=Math.min(n,Math.floor((end-kp)/16));"
                + "for(var j=0;j<max;j++,kp+=16){add(HX(b.subarray(kp,kp+16)));}}}"
                + "else{var ds=off+28;var dlen=end-ds;"
                + "if(dlen>=16){"
                + "if(sys==='edef8ba979d64acea3c827dcd51d21ed'){"
                + "for(var p=ds;p+18<=end;p++){"
                + "if(b[p]===0x12&&b[p+1]===0x10){add(HX(b.subarray(p+2,p+18)));p+=17;}}}"
                + "else if(sys==='e2719d58a985b3c9781ab030af78d30e'){"
                + "if(b[ds]!==0x7b&&b[ds]!==0x5b){add(HX(b.subarray(ds,ds+16)));}}"
                + "else if(dlen===16){add(HX(b.subarray(ds,ds+16)));}}}"
                + "}off+=size;}}catch(e){}return out;};"
                // TENC box: type(4) + version/flags(4) + reserved(1) + pattern(1)
                // + isProtected(1) + IV size(1) -> default_KID starts at i+12.
                + "var TENC=function(initData){var out=[];try{"
                + "var b=ArrayBuffer.isView(initData)?new Uint8Array(initData.buffer,initData.byteOffset,initData.byteLength):new Uint8Array(initData);"
                + "var lim=Math.min(b.length,1048576);"
                + "for(var i=0;i+28<=lim;i++){"
                + "if(b[i]===0x74&&b[i+1]===0x65&&b[i+2]===0x6e&&b[i+3]===0x63){"
                + "var kp=i+12;if(kp+16<=b.length){out.push(HX(b.subarray(kp,kp+16)));}break;}}"
                + "}catch(e){}return out;};"
                + "var b64u=function(s){try{s=String(s).replace(/-/g,'+').replace(/_/g,'/');"
                + "while(s.length%4){s+='=';}var b=atob(s);"
                + "var h='';for(var i=0;i<b.length;i++){var x=b.charCodeAt(i).toString(16);"
                + "if(x.length<2)x='0'+x;h+=x;}return h;}catch(e){return '';}};"
                // ClearKey EME "keyids" initData is JSON: {"kids":["base64url",...]}.
                + "var JKEY=function(initData){var out=[];try{"
                + "var b=ArrayBuffer.isView(initData)?new Uint8Array(initData.buffer,initData.byteOffset,initData.byteLength):new Uint8Array(initData);"
                + "if(b.length<2||b.length>8192||b[0]!==0x7b){return out;}"
                + "var s='';for(var i=0;i<b.length;i++){s+=String.fromCharCode(b[i]);}"
                + "var j=JSON.parse(s);var ks=(j&&j.kids)||[];"
                + "for(var i=0;i<ks.length;i++){var h=b64u(ks[i]);"
                + "if(h.length===32&&out.indexOf(h)<0){out.push(h);}}"
                + "}catch(e){}return out;};"
                + "var sendKid=function(kids){if(dead||mediaDead||!kids||!kids.length){return;}"
                + "for(var i=0;i<kids.length;i++){try{B.reportKid(kids[i]);}catch(e){}}};"
                + "var sendCaptured=function(kid,key){if(dead||mediaDead){return;}try{B.reportCaptured(kid,key);}catch(e){}};"
                + "var wrap=function(orig,name,arity,after){"
                + "var f=function(){var ret;try{ret=orig.apply(this,arguments);}catch(e){throw e;}"
                + "try{after(this,arguments,ret);}catch(e){}return ret;};"
                + "try{Object.defineProperty(f,'name',{value:name,configurable:true});}catch(e){}"
                + "try{Object.defineProperty(f,'length',{value:arity,configurable:true});}catch(e){}"
                + "var ts='function '+name+'() { [native code] }';"
                + "try{Object.defineProperty(f,'toString',{value:function(){return ts;},configurable:true});}catch(e){}"
                + "try{delete f.prototype;}catch(e){}"
                + "return f;};"
                // ---- Media install / Stealth toggle ----
                // installMedia (re)installs only the media parts; the
                // inspector wrappers above are never touched by a toggle,
                // so DevTools capture has no gap and nothing double-wraps.
                + "var histWrapped={},mtGenReq=null,mtMksUpdate=null,mtAppend=null;"
                + "function installMedia(){"
                + "window.__mtmScan=queueScan;window.__mtmRestart=restartObservers;"
                + "installMediaListeners();"
                + "try{setTimeout(scanMpdPerf,500);}catch(e){}"
                + "startObservers();"
                // SPA navigation hooks: pushState/replaceState are invisible to
                // the DOM observer budget once the first window expires.
                + "try{"
                + "['pushState','replaceState'].forEach(function(name){"
                + "var orig=history[name];"
                + "if(typeof orig!=='function'||orig.__mtm||histWrapped[name]===orig){return;}"
                + "var wrapped=function(){var r=orig.apply(this,arguments);"
                + "restartObservers();return r;};"
                + "wrapped.__mtm=1;histWrapped[name]=wrapped;history[name]=wrapped;"
                + "(function(nm,origFn,wrapFn){onMediaRestore(function(){"
                + "if(history[nm]===wrapFn){history[nm]=origFn;}});})(name,orig,wrapped);});"
                + "}catch(e){}"
                // generateRequest -> KIDs
                + "try{"
                + "var gp=MediaKeySession.prototype.generateRequest;"
                + "if(gp===mtGenReq){}else{mtGenReq=wrap(gp,'generateRequest',2,"
                + "function(self,args,ret){"
                + "try{var d=args[1];var k=PSSH(d);if(!k.length){k=TENC(d);}"
                + "if(!k.length){k=JKEY(d);}"
                + "if(k.length){sendKid(k);}}catch(e){}"
                + "try{ret&&ret.catch&&ret.catch(function(){});}catch(e){}"
                + "});MediaKeySession.prototype.generateRequest=mtGenReq;}"
                + "onMediaRestore(function(){try{if(MediaKeySession.prototype.generateRequest===mtGenReq)"
                + "{MediaKeySession.prototype.generateRequest=gp;}}catch(e){}});"
                + "}catch(e){}"
                // update -> ClearKey JWK OR raw 16-byte key
                + "try{"
                + "var up=MediaKeySession.prototype.update;"
                + "if(up===mtMksUpdate){}else{mtMksUpdate=wrap(up,'update',1,"
                + "function(self,args,ret){"
                + "try{var r=args[0];if(!r||!r.byteLength){return;}"
                + "var view=r instanceof ArrayBuffer?new Uint8Array(r):(ArrayBuffer.isView(r)?new Uint8Array(r.buffer,r.byteOffset,r.byteLength):new Uint8Array(r));"
                // Raw 16-byte key path: no { } wrapper, not UTF-8 JSON
                + "if(view.length===16){"
                + "var hx=HX(view);sendCaptured('',hx);return;}"
                // JSON JWK path
                + "var s='';for(var i=0;i<view.length;i++)s+=String.fromCharCode(view[i]);"
                + "var j=null;try{j=JSON.parse(s);}catch(e){}"
                + "if(!j||!j.keys)return;"
                + "for(var i=0;i<j.keys.length;i++){"
                + "var k=j.keys[i];if(!k||!k.k)continue;"
                + "var keyHex=b64u(k.k);if(keyHex.length!==32)continue;"
                + "var kidHex=k.kid?b64u(k.kid):'';"
                + "sendCaptured(kidHex,keyHex);}"
                + "}catch(e){}"
                + "try{ret&&ret.catch&&ret.catch(function(){});}catch(e){}"
                + "});MediaKeySession.prototype.update=mtMksUpdate;}"
                + "onMediaRestore(function(){try{if(MediaKeySession.prototype.update===mtMksUpdate)"
                + "{MediaKeySession.prototype.update=up;}}catch(e){}});"
                + "}catch(e){}"
                // SourceBuffer.appendBuffer fallback: scan init segment for KIDs
                + "try{"
                + "if(typeof SourceBuffer!=='undefined'&&SourceBuffer.prototype&&SourceBuffer.prototype.appendBuffer){"
                + "var ab=SourceBuffer.prototype.appendBuffer;"
                + "if(ab===mtAppend){}else{mtAppend=wrap(ab,'appendBuffer',1,"
                + "function(self,args){"
                + "try{var d=args[0];var k=TENC(d);if(!k.length)k=PSSH(d);"
                + "if(k.length){sendKid(k);}}catch(e){}"
                + "});SourceBuffer.prototype.appendBuffer=mtAppend;}"
                + "onMediaRestore(function(){try{if(SourceBuffer.prototype.appendBuffer===mtAppend)"
                + "{SourceBuffer.prototype.appendBuffer=ab;}}catch(e){}});"
                + "}"
                + "}catch(e){}"
                + "}"
                // Media kill-switch: stop media observers/timers, restore
                // EME/SourceBuffer/history originals, drop media markers.
                // Inspector wrappers/markers stay; unremovable media
                // listeners no-op via mediaDead.
                + "function killMedia(){mediaDead=true;"
                + "try{stopObservers();}catch(e){}"
                + "try{if(mpdTimer){clearTimeout(mpdTimer);mpdTimer=0;}}catch(e){}"
                + "try{if(moTimer){clearTimeout(moTimer);moTimer=0;}}catch(e){}"
                + "for(var i=mediaRestoreFns.length-1;i>=0;i--){try{mediaRestoreFns[i]();}catch(e){}}"
                + "mediaRestoreFns.length=0;seen={};seenMpd={};cnt=0;mpdCnt=0;"
                + "try{delete window.__mtmScan;}catch(e){window.__mtmScan=undefined;}"
                + "try{delete window.__mtmRestart;}catch(e){window.__mtmRestart=undefined;}"
                + "}"
                + "window.__mtmKillMedia=killMedia;"
                + "window.__mtmMediaOn=function(){if(dead||!mediaDead){return;}"
                + "mediaDead=false;installMedia();queueScan();};"
                // Full teardown (not used by Stealth, which keeps DevTools
                // on): restore everything, drop all markers.
                + "window.__mtmKill=function(){dead=true;killMedia();"
                + "for(var i=restoreFns.length-1;i>=0;i--){try{restoreFns[i]();}catch(e){}}"
                + "restoreFns.length=0;"
                + "try{delete window.__mtmKillMedia;}catch(e){window.__mtmKillMedia=undefined;}"
                + "try{delete window.__mtmMediaOn;}catch(e){window.__mtmMediaOn=undefined;}"
                + "try{delete window.__mtm;}catch(e){window.__mtm=undefined;}"
                + "try{delete window.__mtmKill;}catch(e){window.__mtmKill=undefined;}"
                + "};"
                + "if(MEDIA){installMedia();}"
                + "})();";
    }
}
