package com.xware

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.*
import android.widget.FrameLayout

/**
 * 올바른 WebView 스트림 추출.
 *
 * 핵심 수정사항:
 * - View.GONE → View.INVISIBLE (GONE이면 WebView가 JS 실행 안 함!)
 * - onPageStarted에서 fetch/XHR 오버라이드 주입
 * - ytInitialPlayerResponse 즉시 추출
 * - shouldInterceptRequest 병행
 */
class StreamExtractor(private val activity: MainActivity) {

    private val mainHandler = Handler(Looper.getMainLooper())

    data class Result(val url: String, val title: String = "")

    // JS: fetch와 XHR을 오버라이드해서 googlevideo.com URL 캡처
    private val JS_OVERRIDE = """
        (function() {
            if (window.__xwarePatched) return;
            window.__xwarePatched = true;

            // fetch 오버라이드
            var _fetch = window.fetch;
            window.fetch = function(input) {
                var u = typeof input === 'string' ? input : (input && input.url) || '';
                if (u.indexOf('googlevideo.com') >= 0) {
                    try { window._XW.capture(u); } catch(e){}
                }
                return _fetch.apply(this, arguments);
            };

            // XHR 오버라이드
            var _open = XMLHttpRequest.prototype.open;
            XMLHttpRequest.prototype.open = function(m, u) {
                if (u && u.indexOf('googlevideo.com') >= 0) {
                    try { window._XW.capture(u); } catch(e){}
                }
                return _open.apply(this, arguments);
            };

            // video src 감시
            Object.defineProperty(HTMLVideoElement.prototype, 'src', {
                set: function(v) {
                    if (v && v.indexOf('googlevideo') >= 0) {
                        try { window._XW.capture(v); } catch(e){}
                    }
                    this.setAttribute('src', v);
                }
            });
        })();
    """.trimIndent()

    // JS: ytInitialPlayerResponse에서 즉시 URL 추출
    private val JS_EXTRACT_IMMEDIATE = """
        (function() {
            try {
                var p = window.ytInitialPlayerResponse;
                if (!p || !p.streamingData) { window._XW.log('ytInitialPlayerResponse 없음'); return; }

                var fmts = (p.streamingData.adaptiveFormats || [])
                    .concat(p.streamingData.formats || [])
                    .filter(function(f){ return f.mimeType && f.mimeType.indexOf('audio/')===0 && f.url; });

                fmts.sort(function(a,b){ return (b.bitrate||0)-(a.bitrate||0); });

                if (fmts.length > 0) {
                    window._XW.log('ytInitialPlayerResponse에서 URL 발견: ' + fmts.length + '개');
                    window._XW.capture(fmts[0].url);
                } else {
                    window._XW.log('ytInitialPlayerResponse에 audio URL 없음');
                }

                // 제목도 추출
                var title = p.videoDetails && p.videoDetails.title || '';
                if (title) window._XW.setTitle(title);

            } catch(e) {
                window._XW.log('extract 오류: ' + e.toString());
            }
        })();
    """.trimIndent()

    // JS: autoplay 강제 트리거
    private val JS_AUTOPLAY = """
        (function() {
            // video 태그 강제 play
            var videos = document.querySelectorAll('video');
            videos.forEach(function(v) {
                v.muted = false;
                v.volume = 0.5;
                v.play().catch(function(){});
            });

            // YouTube 플레이어 버튼 클릭
            var playBtn = document.querySelector('.ytp-play-button[data-title-no-tooltip="Play"]')
                       || document.querySelector('button.ytp-play-button')
                       || document.querySelector('[aria-label="Play"]');
            if (playBtn) playBtn.click();

            // YouTube movie_player API
            var mp = document.getElementById('movie_player');
            if (mp && mp.playVideo) { try { mp.playVideo(); } catch(e){} }
        })();
    """.trimIndent()

    @SuppressLint("SetJavaScriptEnabled")
    fun extract(videoId: String, onResult: (Result?) -> Unit) {
        mainHandler.post {
            var captured = false
            var capturedTitle = ""

            val container = FrameLayout(activity)
            // ★ 핵심: INVISIBLE (GONE이면 JS 미실행!)
            container.visibility = View.INVISIBLE

            val rootView = activity.window.decorView as ViewGroup
            // 1×1 픽셀로 레이아웃에 추가 (렌더링은 안 되지만 JS는 실행됨)
            rootView.addView(container, ViewGroup.LayoutParams(1, 1))

            val wv = WebView(activity)
            container.addView(wv, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ))

            // ★ WebView 설정
            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                userAgentString =
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                    "AppleWebKit/537.36 (KHTML, like Gecko) " +
                    "Chrome/124.0.0.0 Safari/537.36"
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                allowFileAccess = false
                cacheMode = WebSettings.LOAD_NO_CACHE
            }

            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(wv, true)
            }

            // ★ JS 인터페이스: Android ↔ WebView 통신
            wv.addJavascriptInterface(object : Any() {

                @JavascriptInterface
                fun capture(url: String) {
                    if (captured || !isAudio(url)) return
                    captured = true
                    android.util.Log.d("XWare/Extract", "✅ URL 캡처: ${url.take(80)}")
                    val finalTitle = capturedTitle
                    cleanup(wv, container, rootView)
                    onResult(Result(url, finalTitle))
                }

                @JavascriptInterface
                fun setTitle(t: String) { capturedTitle = t }

                @JavascriptInterface
                fun log(msg: String) {
                    android.util.Log.d("XWare/Extract", "[JS] $msg")
                    activity.sendToWebView("""{"type":"playerDebug","msg":"[WV] $msg"}""")
                }

            }, "_XW")

            wv.webViewClient = object : WebViewClient() {

                // ★ onPageStarted: 페이지 JS 실행 전에 오버라이드 주입
                override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                    android.util.Log.d("XWare/Extract", "onPageStarted: $url")
                    // fetch/XHR 오버라이드를 최대한 빨리 주입
                    view.evaluateJavascript(JS_OVERRIDE, null)
                    super.onPageStarted(view, url, favicon)
                }

                override fun onPageFinished(view: WebView, url: String) {
                    android.util.Log.d("XWare/Extract", "onPageFinished: $url")

                    // 즉시 추출 시도 (ytInitialPlayerResponse)
                    view.evaluateJavascript(JS_EXTRACT_IMMEDIATE, null)

                    // 자동 재생 트리거
                    view.evaluateJavascript(JS_AUTOPLAY, null)

                    // 2초 후 재시도 (비동기 로드 대비)
                    mainHandler.postDelayed({
                        if (!captured) {
                            view.evaluateJavascript(JS_EXTRACT_IMMEDIATE, null)
                            view.evaluateJavascript(JS_AUTOPLAY, null)
                        }
                    }, 2000)

                    // 5초 후 재시도
                    mainHandler.postDelayed({
                        if (!captured) view.evaluateJavascript(JS_EXTRACT_IMMEDIATE, null)
                    }, 5000)
                }

                // shouldInterceptRequest: 직접 요청 캡처 (일부 요청은 여기서 잡힘)
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? {
                    val url = request.url.toString()
                    if (!captured && isAudio(url)) {
                        captured = true
                        android.util.Log.d("XWare/Extract", "✅ 인터셉트 캡처: ${url.take(80)}")
                        val finalTitle = capturedTitle
                        cleanup(wv, container, rootView)
                        onResult(Result(url, finalTitle))
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError
                ) {
                    if (request.isForMainFrame)
                        android.util.Log.e("XWare/Extract", "Page error: ${error.description}")
                }
            }

            wv.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                    android.util.Log.d("XWare/WV-Console", msg.message())
                    return true
                }
            }

            // 25초 타임아웃
            mainHandler.postDelayed({
                if (!captured) {
                    captured = true
                    android.util.Log.w("XWare/Extract", "⏰ 타임아웃: $videoId")
                    activity.sendToWebView("""{"type":"playerDebug","msg":"⏰ 타임아웃 - 스트림 캡처 실패"}""")
                    cleanup(wv, container, rootView)
                    onResult(null)
                }
            }, 25000)

            android.util.Log.d("XWare/Extract", "🚀 로드 시작: $videoId")
            activity.sendToWebView("""{"type":"playerDebug","msg":"🚀 YouTube 로드 중..."}""")
            wv.loadUrl("https://www.youtube.com/watch?v=$videoId&autoplay=1&hl=ko")
        }
    }

    private fun cleanup(wv: WebView, container: FrameLayout, root: ViewGroup) {
        mainHandler.post {
            try { wv.stopLoading(); wv.destroy() } catch (e: Exception) {}
            try { root.removeView(container) } catch (e: Exception) {}
        }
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
               (url.contains("googlevideo.com") && url.contains("&aitags="))
    }
}
