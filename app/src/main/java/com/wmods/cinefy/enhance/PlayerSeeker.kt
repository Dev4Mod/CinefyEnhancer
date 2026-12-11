package com.wmods.cinefy.enhance

import android.webkit.WebChromeClient
import android.webkit.WebView
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * Seeks the fullscreen video through JavaScript.
 *
 * The video may live in a cross-origin iframe, which `evaluateJavascript` can't reach. So the script
 * is registered to run in every frame, and each frame forwards the request to the iframe that is in
 * fullscreen until it gets to the one that holds the video.
 */
class PlayerSeeker(private val appClassLoader: ClassLoader) {

    private val webViews = WeakHashMap<WebChromeClient, WeakReference<WebView>>()
    private val prepared = WeakHashMap<WebView, Boolean>()

    /** Must run before the page loads. Throws if the script can't be registered for all frames. */
    fun attach(webView: WebView, client: WebChromeClient) {
        webViews[client] = WeakReference(webView)
        if (prepared.put(webView, true) != null) return
        appClassLoader.loadClass("androidx.webkit.WebViewCompat")
            .getMethod(
                "addDocumentStartJavaScript",
                WebView::class.java, String::class.java, Set::class.java
            )
            .invoke(null, webView, SCRIPT, setOf("*"))
    }

    /** [onResult] gets "video", "iframe" (forwarded) or "none", as a JSON string. */
    fun seek(client: Any?, seconds: Int, onResult: (String?) -> Unit) {
        val webView = webViews[client]?.get() ?: return onResult("no WebView")
        // The script is included again in case it couldn't be registered at document start.
        webView.evaluateJavascript("$SCRIPT;window.__cinefyEnhancerSeek($seconds)") { onResult(it) }
    }

    private companion object {
        val SCRIPT = """
            (function () {
              if (window.__cinefyEnhancerSeek) return;
              function find(root, tag) {
                if (!root) return null;
                if (root.tagName === tag) return root;
                var found = root.querySelector && root.querySelector(tag);
                return found || find(root.shadowRoot, tag);
              }
              window.__cinefyEnhancerSeek = function (seconds) {
                var root = document.fullscreenElement || document.webkitFullscreenElement;
                var video = find(root, 'VIDEO');
                if (video) {
                  var target = Math.max(0, video.currentTime + seconds);
                  if (isFinite(video.duration)) target = Math.min(target, video.duration);
                  video.currentTime = target;
                  return 'video';
                }
                var frame = find(root, 'IFRAME');
                if (frame && frame.contentWindow) {
                  frame.contentWindow.postMessage({ cinefyEnhancerSeek: seconds }, '*');
                  return 'iframe';
                }
                return 'none';
              };
              window.addEventListener('message', function (event) {
                var seconds = event.data && event.data.cinefyEnhancerSeek;
                if (event.source === window.parent && typeof seconds === 'number' && isFinite(seconds)) {
                  window.__cinefyEnhancerSeek(seconds);
                }
              });
            })()
        """.trimIndent()
    }
}
