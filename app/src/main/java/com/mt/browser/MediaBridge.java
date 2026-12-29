package com.mt.browser;

import android.util.Log;
import android.webkit.JavascriptInterface;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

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

    /** Notified (binder thread) when the page has a <video> element. */
    public interface VideoPresenceListener {
        void onVideoPresence(@Nullable String pageUrl);
    }

    @Nullable
    private volatile VideoPresenceListener videoPresenceListener;

    public void setVideoPresenceListener(@Nullable VideoPresenceListener value) {
        videoPresenceListener = value;
    }

    /**
     * Additive signal for the floating button only: page contains a
     * <video> element. Does not affect sniffer detection.
     */
    @JavascriptInterface
    public void reportVideoPresence(String pageUrl) {
        if (pageUrl != null && pageUrl.length() > 4096) {
            return;
        }
        VideoPresenceListener listener = videoPresenceListener;
        if (listener != null) {
            listener.onVideoPresence(pageUrl);
        }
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
    @NonNull
    public static String script() {
        return
                "(function(){"
                + "if(window.__mtm){return;}"
                + "window.__mtm=1;"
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
                + "if(!u||u.length>4096||cnt>=MAX||seen[u]){return;}"
                + "seen[u]=1;cnt++;"
                + "try{B.report(u,k||'',location.href);}catch(e){}}"
                + "function inspect(u,ct){"
                + "var a=u&&abs(u);if(!a||a.indexOf('http')!==0){return;}"
                + "var k=kindOf(a,ct);if(k){send(a,k);}}"
                // Ajax reporting for Page resources: bounded, URL only; the
                // Java side dedupes against shouldInterceptRequest entries.
                + "var ajaxCnt=0;"
                + "function sendAjax(u){"
                + "if(!u||ajaxCnt>=200||!B.reportAjax){return;}"
                + "var a=abs(u);if(!a||a.indexOf('http')!==0||a.length>4096){return;}"
                + "ajaxCnt++;try{B.reportAjax(a);}catch(e){}}"
                + "var of=window.fetch;"
                + "if(of){window.fetch=function(i,o){"
                + "var u=(typeof i==='string')?i:(i&&i.url);"
                + "sendAjax(u);"
                + "var p=of.apply(this,arguments);"
                + "try{p.then(function(r){try{inspect(r.url||u,r.headers.get('content-type'));}catch(e){}},function(){});}catch(e){}"
                + "return p;};}"
                + "var xo=XMLHttpRequest.prototype.open,xs=XMLHttpRequest.prototype.send;"
                + "XMLHttpRequest.prototype.open=function(m,u){this.__mtu=u;return xo.apply(this,arguments);};"
                + "XMLHttpRequest.prototype.send=function(){var x=this;"
                + "sendAjax(x.__mtu);"
                + "x.addEventListener('readystatechange',function(){"
                + "if(x.readyState===2){try{inspect(x.responseURL||x.__mtu,x.getResponseHeader('content-type'));}catch(e){}}});"
                + "return xs.apply(this,arguments);};"
                + "function media(el){"
                + "if(!el||el.tagName!=='VIDEO'){return;}"
                + "var s=el.currentSrc||el.src;"
                + "if(!s||s.indexOf('blob:')===0||s.indexOf('data:')===0){return;}"
                + "var a=abs(s);if(a&&a.indexOf('http')===0){send(a,kindOf(a,'')||'mp4');}}"
                + "['loadstart','loadedmetadata','playing'].forEach(function(n){"
                + "document.addEventListener(n,function(e){media(e.target);},true);});"
                + "function norm(t){return t.replace(/\\\\\\//g,'/').replace(/\\\\u0026/g,'&').replace(/&amp;/g,'&');}"

                // ---- URL scan: only <script> text/src and <video>/<source> ----
                // WeakMap signatures: an element is re-scanned only when its src
                // or text actually changed, so repeat scans on script-heavy pages
                // skip the regex over megabytes of already-seen script text.
                + "var scanned=(typeof WeakMap!=='undefined')?new WeakMap():null;"
                + "function sigOf(el){var t=el.textContent||'';"
                + "return (el.src||'')+'|'+t.length+'|'+t.slice(0,64)+'|'+t.slice(-64);}"
                + "function scan(){"
                + "if(cnt>=MAX){return;}"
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
                + "if(vs.length&&window.__mtmVidUrl!==location.href){"
                + "window.__mtmVidUrl=location.href;"
                + "try{B.reportVideoPresence(location.href);}catch(e){}}"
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
                + "if(scanQueued||cnt>=MAX){return;}"
                + "scanQueued=1;"
                + "var run=function(){scanQueued=0;scan();};"
                + "if(window.requestIdleCallback){"
                + "try{requestIdleCallback(run,{timeout:2000});return;}catch(e){}}"
                + "setTimeout(run,50);}"
                + "window.__mtmScan=queueScan;"
                + "function later(ms){setTimeout(queueScan,ms);}"
                + "document.addEventListener('DOMContentLoaded',queueScan);"
                + "window.addEventListener('load',function(){queueScan();later(1500);later(4000);});"

                // ---- MPD capture: PerformanceObserver (non-invasive), bounded polling ----
                + "var seenMpd={},mpdCnt=0;"
                + "function sendMpd(u){"
                + "if(!u||u.length>4096||mpdCnt>=60||seenMpd[u]){return;}"
                + "seenMpd[u]=1;mpdCnt++;"
                + "try{B.reportMpd(u);}catch(e){}}"
                + "function scanMpdPerf(){"
                + "try{if(!window.performance||!performance.getEntriesByType){return;}"
                + "var e=performance.getEntriesByType('resource');"
                + "for(var i=0;i<e.length;i++){var n=e[i]&&e[i].name;"
                + "if(n&&/\\.mpd(\\?|$)/i.test(n)){sendMpd(n);}}}catch(e){}}"
                + "var mpdRuns=0,mpdTimer=0;"
                + "function pollMpd(){"
                + "mpdTimer=0;"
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
                + "if(mo||po){return;}"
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
                + "function restartObservers(){"
                + "var now=Date.now();"
                + "if(now-lastRestart<1000){queueScan();return;}"
                + "lastRestart=now;"
                + "stopObservers();startObservers();queueScan();later(1500);}"
                + "window.__mtmRestart=restartObservers;"
                + "try{setTimeout(scanMpdPerf,500);}catch(e){}"
                + "startObservers();"
                // SPA navigation hooks: pushState/replaceState are invisible to
                // the DOM observer budget once the first window expires.
                + "try{"
                + "['pushState','replaceState'].forEach(function(name){"
                + "var orig=history[name];"
                + "if(typeof orig!=='function'||orig.__mtm){return;}"
                + "var wrapped=function(){var r=orig.apply(this,arguments);"
                + "restartObservers();return r;};"
                + "wrapped.__mtm=1;history[name]=wrapped;});"
                + "window.addEventListener('popstate',restartObservers);"
                + "window.addEventListener('hashchange',restartObservers);"
                + "}catch(e){}"
                // A video starting to play is the strongest late-video signal.
                + "document.addEventListener('play',function(e){"
                + "try{B.reportVideoPresence(location.href);}catch(err){}"
                + "media(e.target);"
                + "try{var v=e.target;var s=v&&(v.currentSrc||v.src);"
                + "if(s&&s.indexOf('http')===0&&B.reportPlaying){B.reportPlaying(s);}}catch(err){}"
                + "restartObservers();},true);"

                // ---- KID / KEY capture (stealth, same as extension) ----
                + "var HX=function(b){var s='';for(var i=0;i<b.length;i++){var h=b[i].toString(16);"
                + "if(h.length<2)h='0'+h;s+=h;}return s;};"
                + "var PSSH=function(initData){var out=[];try{"
                + "if(!initData||!initData.length){return out;}"
                + "var b=ArrayBuffer.isView(initData)?new Uint8Array(initData.buffer,initData.byteOffset,initData.byteLength):new Uint8Array(initData);"
                + "var dv=new DataView(b.buffer,b.byteOffset,b.byteLength);var off=0;"
                + "while(off+8<=b.length){"
                + "var size=dv.getUint32(off);"
                + "var type=String.fromCharCode(b[off+4],b[off+5],b[off+6],b[off+7]);"
                + "if(size<8||off+size>b.length){break;}"
                + "if(type==='pssh'){var ver=b[off+8];"
                + "if(ver>0){var kidCountPos=off+12+16+4;var n=dv.getUint32(kidCountPos);"
                + "var kp=kidCountPos+4;"
                + "for(var i=0;i<n&&kp+16<=off+size;i++,kp+=16){out.push(HX(b.subarray(kp,kp+16)));}}"
                + "else{var sysIdLen=16;var dataStart=off+12+sysIdLen;"
                + "if(dataStart+16<=off+size){out.push(HX(b.subarray(dataStart,dataStart+16)));}}"
                + "}off+=size;}}catch(e){}return out;};"
                + "var TENC=function(initData){var out=[];try{"
                + "var b=ArrayBuffer.isView(initData)?new Uint8Array(initData.buffer,initData.byteOffset,initData.byteLength):new Uint8Array(initData);"
                + "var lim=Math.min(b.length,1048576);"
                + "for(var i=0;i+8<=lim;i++){"
                + "if(b[i]===0x74&&b[i+1]===0x65&&b[i+2]===0x6e&&b[i+3]===0x63){"
                + "var kp=i+4+1+3+1+1+1;if(kp+16<=b.length){out.push(HX(b.subarray(kp,kp+16)));}break;}}"
                + "}catch(e){}return out;};"
                + "var b64u=function(s){try{var b=atob(s.replace(/-/g,'+').replace(/_/g,'/'));"
                + "var h='';for(var i=0;i<b.length;i++){var x=b.charCodeAt(i).toString(16);"
                + "if(x.length<2)x='0'+x;h+=x;}return h;}catch(e){return '';}};"
                + "var sendKid=function(kids){if(!kids||!kids.length){return;}"
                + "for(var i=0;i<kids.length;i++){try{B.reportKid(kids[i]);}catch(e){}}};"
                + "var sendCaptured=function(kid,key){try{B.reportCaptured(kid,key);}catch(e){}};"
                + "var wrap=function(orig,name,arity,after){"
                + "var f=function(){var ret;try{ret=orig.apply(this,arguments);}catch(e){throw e;}"
                + "try{after(this,arguments,ret);}catch(e){}return ret;};"
                + "try{Object.defineProperty(f,'name',{value:name,configurable:true});}catch(e){}"
                + "try{Object.defineProperty(f,'length',{value:arity,configurable:true});}catch(e){}"
                + "var ts='function '+name+'() { [native code] }';"
                + "try{Object.defineProperty(f,'toString',{value:function(){return ts;},configurable:true});}catch(e){}"
                + "try{delete f.prototype;}catch(e){}"
                + "return f;};"
                // generateRequest -> KIDs
                + "try{"
                + "var gp=MediaKeySession.prototype.generateRequest;"
                + "MediaKeySession.prototype.generateRequest=wrap(gp,'generateRequest',2,"
                + "function(self,args,ret){"
                + "try{var d=args[1];var k=PSSH(d);if(!k.length)k=TENC(d);"
                + "if(k.length){sendKid(k);}}catch(e){}"
                + "try{ret&&ret.catch&&ret.catch(function(){});}catch(e){}"
                + "});"
                + "}catch(e){}"
                // update -> ClearKey JWK OR raw 16-byte key
                + "try{"
                + "var up=MediaKeySession.prototype.update;"
                + "MediaKeySession.prototype.update=wrap(up,'update',1,"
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
                + "});"
                + "}catch(e){}"
                // SourceBuffer.appendBuffer fallback: scan init segment for KIDs
                + "try{"
                + "if(typeof SourceBuffer!=='undefined'&&SourceBuffer.prototype&&SourceBuffer.prototype.appendBuffer){"
                + "var ab=SourceBuffer.prototype.appendBuffer;"
                + "SourceBuffer.prototype.appendBuffer=wrap(ab,'appendBuffer',1,"
                + "function(self,args){"
                + "try{var d=args[0];var k=TENC(d);if(!k.length)k=PSSH(d);"
                + "if(k.length){sendKid(k);}}catch(e){}"
                + "});"
                + "}"
                + "}catch(e){}"
                + "})();";
    }
}
