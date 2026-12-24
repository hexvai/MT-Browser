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

    /** Detailed capture logging is only compiled in for debug builds. */
    public static final boolean DEBUG_CAPTURE = BuildConfig.DEBUG;
    public static final String TAG = "MTCAPTURE";

    public void setSniffer(@Nullable MediaSniffer value) {
        sniffer = value;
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
     * {@code <script>} text/src and {@code <video>} elements, the DOM observer
     * disconnects after a minute, and the MPD poll stops after ~30 seconds. This
     * keeps the script cheap on long-lived pages and avoids a permanent timer.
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
                + "var of=window.fetch;"
                + "if(of){window.fetch=function(i,o){"
                + "var u=(typeof i==='string')?i:(i&&i.url);"
                + "var p=of.apply(this,arguments);"
                + "try{p.then(function(r){try{inspect(r.url||u,r.headers.get('content-type'));}catch(e){}},function(){});}catch(e){}"
                + "return p;};}"
                + "var xo=XMLHttpRequest.prototype.open,xs=XMLHttpRequest.prototype.send;"
                + "XMLHttpRequest.prototype.open=function(m,u){this.__mtu=u;return xo.apply(this,arguments);};"
                + "XMLHttpRequest.prototype.send=function(){var x=this;"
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

                // ---- URL scan: only <script> text/src and <video>/<source> elements ----
                + "function scan(){"
                + "if(cnt>=MAX){return;}"
                + "try{"
                + "var ss=document.getElementsByTagName('script');"
                + "for(var i=0;i<ss.length&&cnt<MAX;i++){"
                + "var el=ss[i];"
                + "if(el.src){inspect(el.src,'');}"
                + "var t=el.textContent;"
                + "if(!t||t.length>2000000){continue;}"
                + "t=norm(t);"
                + "var m,r=/https?:\\/\\/[^\\s\"'`<>\\\\)]{1,1500}?\\.(?:m3u8|mpd|mp4)(?:\\?[^\\s\"'`<>\\\\)]{0,1500})?/gi;"
                + "while(cnt<MAX&&(m=r.exec(t))){inspect(m[0],'');}"
                + "}"
                + "var vs=document.getElementsByTagName('video');"
                + "for(var j=0;j<vs.length&&cnt<MAX;j++){"
                + "media(vs[j]);"
                + "var srcs=vs[j].getElementsByTagName('source');"
                + "for(var k=0;k<srcs.length;k++){inspect(srcs[k].src,'');}"
                + "}"
                + "}catch(e){}}"
                + "window.__mtmScan=scan;"
                + "var scans=0,timer=0;"
                + "function later(ms){setTimeout(scan,ms);}"
                + "document.addEventListener('DOMContentLoaded',scan);"
                + "window.addEventListener('load',function(){scan();later(1500);later(4000);});"
                + "try{"
                + "var mo=new MutationObserver(function(){"
                + "if(timer||scans>12){return;}"
                + "timer=setTimeout(function(){timer=0;scans++;scan();},1200);"
                + "});"
                + "mo.observe(document,{childList:true,subtree:true});"
                + "setTimeout(function(){try{mo.disconnect();}catch(e){}},60000);"
                + "}catch(e){}"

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
                + "var mpdRuns=0;"
                + "function pollMpd(){"
                + "if(mpdRuns>=12){return;}"
                + "mpdRuns++;scanMpdPerf();"
                + "setTimeout(pollMpd,2500);}"
                + "try{"
                + "setTimeout(scanMpdPerf,500);pollMpd();"
                + "if(typeof PerformanceObserver!=='undefined'){"
                + "var po=new PerformanceObserver(function(l){"
                + "try{var it=l.getEntries();"
                + "for(var i=0;i<it.length;i++){var n=it[i]&&it[i].name;"
                + "if(n&&/\\.mpd(\\?|$)/i.test(n)){sendMpd(n);}}}catch(e){}"
                + "});"
                + "try{po.observe({entryTypes:['resource']});}"
                + "catch(e){try{po.observe({type:'resource',buffered:true});}catch(e2){}}"
                + "setTimeout(function(){try{po.disconnect();}catch(e){}},60000);"
                + "}"
                + "}catch(e){}"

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
