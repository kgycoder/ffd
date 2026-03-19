package com.xware

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.*
import android.widget.FrameLayout
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.util.concurrent.TimeUnit

/**
 * YouTube 페이지 HTML을 OkHttp로 직접 가져와서
 * fetch/XHR 오버라이드 스크립트를 <head> 최상단에 주입.
 * → YouTube JS보다 먼저 실행되므로 모든 googlevideo.com 요청 캡처 가능.
 */
class StreamExtractor(private val activity: MainActivity) {

    private val mainHandler = Handler(Looper.getMainLooper())

    private val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                     "AppleWebKit/537.36 (KHTML, like Gecko) " +
                     "Chrome/124.0.0.0 Safari/537.36"

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    // YouTube JS보다 먼저 실행될 스크립트
    private val INJECT_SCRIPT = """
<script>
(function(){
  // fetch 오버라이드
  var _f=window.fetch;
  window.fetch=function(r,o){
    var u=typeof r==='string'?r:(r&&r.url)||'';
    if(u.indexOf('googlevideo.com')>=0||u.indexOf('videoplayback')>=0)
      try{window._XW&&window._XW.cap(u)}catch(e){}
    return _f.apply(this,arguments);
  };
  // XHR 오버라이드
  var _x=XMLHttpRequest.prototype.open;
  XMLHttpRequest.prototype.open=function(m,u){
    var s=String(u||'');
    if(s.indexOf('googlevideo.com')>=0||s.indexOf('videoplayback')>=0)
      try{window._XW&&window._XW.cap(s)}catch(e){}
    return _x.apply(this,arguments);
  };
  // video src 감시
  try{
    var _sd=Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype,'src');
    Object.defineProperty(HTMLMediaElement.prototype,'src',{
      set:function(v){
        var s=String(v||'');
        if(s.indexOf('googlevideo')>=0)try{window._XW&&window._XW.cap(s)}catch(e){}
        _sd.set.call(this,v);
      },get:_sd.get,configurable:true
    });
  }catch(e){}
})();
</script>
""".trimIndent()

    data class Result(val url: String, val title: String = "")

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    fun extract(videoId: String, onResult: (Result?) -> Unit) {
        mainHandler.post {
            var captured = false
            var capturedTitle = ""

            // ★ INVISIBLE (GONE이면 JS 미실행)
            val container = FrameLayout(activity)
            container.visibility = View.INVISIBLE
            val root = activity.window.decorView as ViewGroup
            root.addView(container, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ))

            val wv = WebView(activity)
            container.addView(wv)

            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                userAgentString = UA
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                cacheMode = WebSettings.LOAD_NO_CACHE
                databaseEnabled = true
                allowFileAccess = false
            }

            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(wv, true)
                flush()
            }

            fun cleanup() {
                mainHandler.post {
                    try { wv.stopLoading(); wv.destroy() } catch (e: Exception) {}
                    try { root.removeView(container) } catch (e: Exception) {}
                }
            }

            fun dbg(msg: String) {
                android.util.Log.d("XWare/Extract", msg)
                activity.sendToWebView("""{"type":"playerDebug","msg":"$msg"}""")
            }

            // ★ JS 인터페이스
            wv.addJavascriptInterface(object : Any() {
                @JavascriptInterface
                fun cap(url: String) {
                    if (captured || !isAudio(url)) return
                    captured = true
                    dbg("✅ 스트림 캡처: ${url.take(80)}")
                    val t = capturedTitle
                    cleanup()
                    onResult(Result(url, t))
                }
                @JavascriptInterface
                fun setTitle(t: String) { capturedTitle = t }
                @JavascriptInterface
                fun log(msg: String) = dbg("[JS] $msg")
            }, "_XW")

            wv.webViewClient = object : WebViewClient() {

                // ★ 핵심: YouTube 페이지 HTML에 스크립트를 직접 주입
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? {
                    val url = request.url.toString()

                    // 오디오 스트림 캡처
                    if (!captured && isAudio(url)) {
                        captured = true
                        dbg("✅ 인터셉트 캡처: ${url.take(80)}")
                        val t = capturedTitle
                        cleanup()
                        mainHandler.post { onResult(Result(url, t)) }
                        return null
                    }

                    // YouTube 메인 페이지 HTML에 스크립트 주입
                    if (request.isForMainFrame && isYouTubeWatch(url)) {
                        return injectIntoPage(url)
                    }

                    return null
                }

                override fun onPageFinished(view: WebView, url: String) {
                    dbg("페이지 로드 완료")

                    // ytInitialPlayerResponse 추출 시도
                    view.evaluateJavascript("""
                        (function(){
                          try{
                            var p=window.ytInitialPlayerResponse;
                            if(!p||!p.streamingData){window._XW.log('streamingData 없음');return;}
                            var fmts=(p.streamingData.adaptiveFormats||[])
                              .concat(p.streamingData.formats||[]);
                            var audio=fmts.filter(function(f){
                              return f.mimeType&&f.mimeType.indexOf('audio/')===0&&f.url;
                            });
                            audio.sort(function(a,b){return(b.bitrate||0)-(a.bitrate||0);});
                            if(audio.length>0){window._XW.cap(audio[0].url);return;}
                            window._XW.log('url 없음, signatureCipher 확인: '+
                              (fmts.filter(function(f){return f.signatureCipher;}).length)+'개');
                            var t=p.videoDetails&&p.videoDetails.title||'';
                            if(t)window._XW.setTitle(t);
                          }catch(e){window._XW.log('오류: '+e);}
                        })();
                    """.trimIndent(), null)

                    // ★ 실제 터치 이벤트 시뮬레이션 (사용자 제스처)
                    mainHandler.postDelayed({
                        if (!captured) triggerPlayback(view)
                    }, 1500)
                    mainHandler.postDelayed({
                        if (!captured) triggerPlayback(view)
                    }, 4000)
                }
            }

            wv.webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    request.grant(request.resources)
                }
            }

            // 30초 타임아웃
            mainHandler.postDelayed({
                if (!captured) {
                    captured = true
                    dbg("⏰ 타임아웃")
                    cleanup()
                    onResult(null)
                }
            }, 30000)

            dbg("🚀 YouTube 페이지 로드: $videoId")
            wv.loadUrl("https://www.youtube.com/watch?v=$videoId&autoplay=1&hl=ko&gl=KR")
        }
    }

    /** YouTube 페이지 HTML을 가져와서 스크립트를 <head> 최상단에 주입 */
    private fun injectIntoPage(url: String): WebResourceResponse? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Accept-Language", "ko-KR,ko;q=0.9,en;q=0.8")
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .build()

            val resp = http.newCall(req).execute()
            val html = resp.body?.string() ?: return null
            val mime = resp.header("Content-Type", "text/html") ?: "text/html"
            resp.close()

            // <head> 바로 다음에 스크립트 주입
            val injected = when {
                html.contains("<head>", ignoreCase = true) ->
                    html.replaceFirst(
                        Regex("<head>", RegexOption.IGNORE_CASE),
                        "<head>$INJECT_SCRIPT"
                    )
                html.contains("<html", ignoreCase = true) ->
                    html.replaceFirst(
                        Regex("<html[^>]*>", RegexOption.IGNORE_CASE),
                        "$0$INJECT_SCRIPT"
                    )
                else -> "$INJECT_SCRIPT$html"
            }

            android.util.Log.d("XWare/Extract", "✅ HTML 주입 완료 (${injected.length} bytes)")

            WebResourceResponse(
                "text/html",
                "UTF-8",
                ByteArrayInputStream(injected.toByteArray(Charsets.UTF_8))
            )
        } catch (e: Exception) {
            android.util.Log.e("XWare/Extract", "HTML 주입 실패: ${e.message}")
            null
        }
    }

    /** 재생 버튼 클릭 + 터치 이벤트 시뮬레이션 */
    private fun triggerPlayback(view: WebView) {
        // 1. MotionEvent 시뮬레이션 (사용자 제스처로 인식됨)
        val w = view.width.coerceAtLeast(1).toFloat()
        val h = view.height.coerceAtLeast(1).toFloat()
        val cx = w / 2f
        val cy = h * 0.45f
        val t = android.os.SystemClock.uptimeMillis()
        view.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, cx, cy, 0))
        view.dispatchTouchEvent(MotionEvent.obtain(t, t + 80, MotionEvent.ACTION_UP, cx, cy, 0))

        // 2. JS로 재생 트리거
        view.evaluateJavascript("""
            (function(){
              var v=document.querySelector('video');
              if(v){v.muted=false;v.play().catch(function(){});}
              var b=document.querySelector('.ytp-play-button');
              if(b&&b.title&&b.title.indexOf('재생')>=0)b.click();
              var mp=document.getElementById('movie_player');
              if(mp&&mp.playVideo)try{mp.playVideo();}catch(e){}
            })();
        """.trimIndent(), null)
    }

    private fun isAudio(url: String): Boolean {
        if (!url.contains("googlevideo.com") && !url.contains("videoplayback")) return false
        return url.contains("mime=audio") ||
               url.contains("itag=140") ||
               url.contains("itag=251") ||
               url.contains("itag=250") ||
               url.contains("itag=249") ||
               url.contains("itag=599") ||
               url.contains("itag=600") ||
               (url.contains("aitags=") && url.contains("googlevideo"))
    }

    private fun isYouTubeWatch(url: String) =
        url.contains("youtube.com/watch") && url.contains("v=")
}
