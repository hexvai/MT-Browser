package com.mt.browser;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Lightweight readability extraction. The injected script returns structured
 * text blocks as JSON (never page HTML); {@link ReaderHtml} escapes and
 * renders them. No JS bridge is exposed to the page.
 */
final class ReaderExtractor {

    static final int MIN_TEXT_CHARS = 200;
    static final int MAX_TEXT_CHARS = 500_000;

    // Heuristic: prefer article/main, else the container scoring best on
    // paragraph text discounted by link density. Clutter subtrees are skipped.
    static final String SCRIPT = """
            (function(){
              function txt(el){return el?(el.innerText||el.textContent||'').replace(/\\s+/g,' ').trim():'';}
              function meta(sel){var m=document.querySelector(sel);return m?(m.getAttribute('content')||'').trim():'';}
              var skip={SCRIPT:1,STYLE:1,NOSCRIPT:1,NAV:1,ASIDE:1,FOOTER:1,HEADER:1,FORM:1,
                IFRAME:1,BUTTON:1,INPUT:1,SELECT:1,TEXTAREA:1,SVG:1,VIDEO:1,AUDIO:1};
              function clutter(el){
                var s=((el.className||'')+' '+(el.id||'')).toLowerCase();
                return /(^|[-_ ])(ad|ads|advert|banner|cookie|popup|modal|sidebar|share|social|related|recommend|newsletter|subscribe|promo|comment|toolbar|breadcrumb|pagination)([-_ ]|$)/.test(s);
              }
              function score(el){
                var ps=el.querySelectorAll('p'),text=0,links=0,i;
                for(i=0;i<ps.length;i++){text+=txt(ps[i]).length;}
                var as=el.querySelectorAll('a');
                for(i=0;i<as.length;i++){links+=txt(as[i]).length;}
                if(text<200)return 0;
                var density=text>0?links/text:1;
                return text*(1-Math.min(density,0.9));
              }
              var root=document.querySelector('article')||document.querySelector('main')
                ||document.querySelector('[role="main"]');
              if(!root||score(root)<200){
                var best=null,bestScore=0;
                var cands=document.querySelectorAll('div,section,article,main,td');
                for(var i=0;i<cands.length;i++){
                  var s=score(cands[i]);
                  if(s>bestScore){bestScore=s;best=cands[i];}
                }
                root=best||document.body;
              }
              var blocks=[],total=0,seen={};
              function push(type,text,src,alt){
                text=(text||'').trim();
                if(type!=='img'&&text.length<2)return;
                if(total>500000)return;
                var key=type+'|'+(text||src);
                if(seen[key])return;
                seen[key]=1;
                total+=text.length;
                blocks.push({t:type,text:text.substring(0,20000),src:src||'',alt:alt||''});
              }
              function walk(node){
                if(!node||total>500000)return;
                if(node.nodeType!==1)return;
                var tag=node.tagName;
                if(skip[tag]||clutter(node))return;
                if(tag==='P'){push('p',txt(node));return;}
                if(tag==='H2'){push('h2',txt(node));return;}
                if(tag==='H3'||tag==='H4'){push('h3',txt(node));return;}
                if(tag==='LI'){push('li',txt(node));return;}
                if(tag==='BLOCKQUOTE'){push('quote',txt(node));return;}
                if(tag==='PRE'){push('pre',(node.innerText||node.textContent||'').trim());return;}
                if(tag==='IMG'){
                  var src=node.currentSrc||node.src||'';
                  var w=node.naturalWidth||node.width||0,h=node.naturalHeight||node.height||0;
                  if(src&&w>=200&&h>=100)push('img','',src,(node.alt||'').trim());
                  return;
                }
                if(tag==='FIGURE'){
                  var img=node.querySelector('img');
                  var cap=node.querySelector('figcaption');
                  if(img&&(img.currentSrc||img.src)){
                    push('img','',img.currentSrc||img.src,txt(cap)||(img.alt||'').trim());
                  }
                  return;
                }
                for(var i=0;i<node.children.length;i++)walk(node.children[i]);
              }
              walk(root);
              var h1=document.querySelector('h1');
              var time=document.querySelector('time');
              return JSON.stringify({
                title:meta('meta[property="og:title"]')||txt(h1)||document.title||'',
                byline:meta('meta[name="author"]')||meta('meta[property="article:author"]')
                  ||txt(document.querySelector('[rel="author"]'))
                  ||txt(document.querySelector('[itemprop="author"]'))
                  ||txt(document.querySelector('.byline,.author-name,.post-author')),
                date:(time&&(time.getAttribute('datetime')||txt(time)))||
                  meta('meta[property="article:published_time"]')||
                  meta('meta[name="date"]')||meta('meta[itemprop="datePublished"]'),
                hero:meta('meta[property="og:image"]'),
                blocks:blocks
              });
            })();
            """;

    /** Visible-text fallback for pages with no clear article structure. */
    static final String FALLBACK_SCRIPT = """
            (function(){
              var clone=document.body?document.body.cloneNode(true):null;
              if(!clone)return JSON.stringify({title:document.title||'',text:''});
              var junk=clone.querySelectorAll(
                'script,style,noscript,nav,header,footer,aside,form,iframe,button,svg');
              for(var i=0;i<junk.length;i++)junk[i].remove();
              var text=(clone.innerText||clone.textContent||'').substring(0,500000);
              var h1=document.querySelector('h1');
              return JSON.stringify({
                title:(h1?(h1.innerText||'').trim():'')||document.title||'',
                text:text});
            })();
            """;

    private ReaderExtractor() {
    }

    /** Parses the fallback script result; null when still not enough text. */
    @Nullable
    static ReaderHtml.Article parseFallback(@Nullable String result,
                                            @NonNull String pageUrl,
                                            @NonNull String domain) {
        if (result == null || result.equals("null") || result.isEmpty()) {
            return null;
        }
        try {
            String json = new org.json.JSONTokener(result).nextValue().toString();
            JSONObject object = new JSONObject(json);
            return ReaderLogic.fallbackArticle(object.optString("title", ""),
                    pageUrl, domain, object.optString("text", ""));
        } catch (Exception e) {
            return null;
        }
    }

    /** Parses the evaluateJavascript result (a JSON-encoded JSON string). */
    @Nullable
    static ReaderHtml.Article parse(@Nullable String result, @NonNull String pageUrl,
                                    @NonNull String domain) {
        if (result == null || result.equals("null") || result.isEmpty()) {
            return null;
        }
        try {
            String json = new org.json.JSONTokener(result).nextValue().toString();
            JSONObject object = new JSONObject(json);
            ReaderHtml.Article article = new ReaderHtml.Article();
            article.title = object.optString("title", "").trim();
            article.byline = object.optString("byline", "").trim();
            article.date = object.optString("date", "").trim();
            if (article.date.length() > 10 && article.date.contains("T")) {
                article.date = article.date.substring(0, 10);
            }
            article.heroImage = object.optString("hero", "").trim();
            article.url = pageUrl;
            article.domain = domain;
            JSONArray blocks = object.optJSONArray("blocks");
            int total = 0;
            if (blocks != null) {
                for (int i = 0; i < blocks.length() && total <= MAX_TEXT_CHARS; i++) {
                    JSONObject block = blocks.optJSONObject(i);
                    if (block == null) {
                        continue;
                    }
                    String text = block.optString("text", "");
                    total += text.length();
                    article.blocks.add(new ReaderHtml.Block(
                            block.optString("t", "p"), text,
                            block.optString("src", ""), block.optString("alt", "")));
                }
            }
            return article.textLength() >= MIN_TEXT_CHARS ? article : null;
        } catch (Exception e) {
            return null;
        }
    }
}
