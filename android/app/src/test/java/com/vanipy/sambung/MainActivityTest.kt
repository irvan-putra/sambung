package com.vanipy.sambung

import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.webkit.WebResourceRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/** The screen, the bridge the page calls, and the text another app shares into it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class MainActivityTest {

    private fun activity(intent: Intent? = null): MainActivity =
        if (intent == null) {
            Robolectric.buildActivity(MainActivity::class.java).setup().get()
        } else {
            Robolectric.buildActivity(MainActivity::class.java, intent).setup().get()
        }

    private fun bridgeOf(a: MainActivity): Any =
        shadowOf(a.webView).getJavascriptInterface("SambungBridge")

    private fun call(a: MainActivity, name: String, vararg args: String) {
        val bridge = bridgeOf(a)
        val types = args.map { String::class.java }.toTypedArray()
        bridge.javaClass.getMethod(name, *types).invoke(bridge, *args)
        shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    private fun shareIntent(text: String?, type: String = "text/plain"): Intent =
        Intent(Intent.ACTION_SEND).apply {
            this.type = type
            if (text != null) putExtra(Intent.EXTRA_TEXT, text)
        }

    private fun lastScript(a: MainActivity): String? = shadowOf(a.webView).lastEvaluatedJavascript

    @Test
    fun theScreenLoadsTheBundledAppWithScriptingAndStorage() {
        val a = activity()

        assertEquals(
            "the bundled page is what the screen shows",
            "https://appassets.androidplatform.net/assets/web/index.html",
            shadowOf(a.webView).lastLoadedUrl
        )
        assertTrue("the app is a script", a.webView.settings.javaScriptEnabled)
        assertTrue("and it keeps its state", a.webView.settings.domStorageEnabled)
        assertNotNull("the page calls this name", bridgeOf(a))
    }

    @Test
    fun theClientServesTheBundledPage() {
        val a = activity()
        val request = FakeRequest(
            Uri.parse("https://appassets.androidplatform.net/assets/web/index.html")
        )

        assertNotNull(
            "the bundled page is served from the app's own assets",
            shadowOf(a.webView).webViewClient.shouldInterceptRequest(a.webView, request)
        )
    }

    @Test
    fun aPageThatFailsToLoadIsRecorded() {
        val a = activity()
        val error = org.mockito.Mockito.mock(android.webkit.WebResourceError::class.java)
        org.mockito.Mockito.`when`(error.errorCode).thenReturn(-2)
        org.mockito.Mockito.`when`(error.description).thenReturn("net::ERR_FAILED")

        // Nothing to assert on a log line; the point is that the callback runs without throwing.
        shadowOf(a.webView).webViewClient.onReceivedError(
            a.webView,
            FakeRequest(Uri.parse("https://appassets.androidplatform.net/assets/web/index.html")),
            error
        )
    }

    @Test
    fun copyingFromThePagePutsTheTextOnTheClipboard() {
        val a = activity()

        call(a, "copyText", "hello clipboard")

        val cm = RuntimeEnvironment.getApplication()
            .getSystemService(android.content.Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals("hello clipboard", cm.primaryClip?.getItemAt(0)?.text.toString())
        assertTrue(
            "and the phone says it copied: " + ShadowToast.getTextOfLatestToast(),
            ShadowToast.getTextOfLatestToast() == "copied"
        )
    }

    @Test
    fun sharingFromThePageOpensTheChooserWithTheText() {
        val a = activity()

        call(a, "shareText", "share me", "Send with")

        val started = shadowOf(a).nextStartedActivity
        assertNotNull("the chooser opens", started)
        assertEquals(Intent.ACTION_CHOOSER, started.action)
        val inner = started.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertEquals(Intent.ACTION_SEND, inner?.action)
        assertEquals("share me", inner?.getStringExtra(Intent.EXTRA_TEXT))
    }

    @Test
    fun aTextSharedIntoTheAppIsHandedToThePage() {
        val a = activity(shareIntent("shared words"))

        val script = lastScript(a)
        assertNotNull("the shared text is handed to the page's reply box", script)
        assertTrue("as a quoted JSON string: $script", script!!.contains("\"shared words\""))
        assertTrue("through the page's own entry point", script.contains("sambungReceive"))
    }

    @Test
    fun anotherAppsIntentWithNoTextIsIgnored() {
        val a = activity(shareIntent(null))

        assertNull("nothing to hand over", lastScript(a))
    }

    @Test
    fun aShareOfSomethingThatIsNotTextIsIgnored() {
        val a = activity(shareIntent("a picture", type = "image/png"))

        assertNull("only text shares reach the page", lastScript(a))
    }

    @Test
    fun anOrdinaryLaunchIsNotAShare() {
        val a = activity(Intent(Intent.ACTION_MAIN))

        assertNull("an ordinary launch hands nothing over", lastScript(a))
    }

    @Test
    fun aSecondShareArrivesThroughOnNewIntent() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a = controller.get()

        controller.newIntent(shareIntent("second words"))

        val script = lastScript(a)
        assertNotNull("a share that arrives while the app is open is handed over too", script)
        assertTrue("with its text: $script", script!!.contains("\"second words\""))
    }

    @Test
    fun aPageThatFinishesLoadingWithNothingPendingHandsNothingOver() {
        val a = activity()

        shadowOf(a.webView).webViewClient.onPageFinished(a.webView, "https://appassets.androidplatform.net/assets/web/index.html")

        assertNull("nothing was waiting", lastScript(a))
    }

    /** A request the client can answer: Robolectric does not build these itself. */
    class FakeRequest(private val target: Uri) : WebResourceRequest {
        override fun getUrl(): Uri = target
        override fun isForMainFrame(): Boolean = true
        override fun isRedirect(): Boolean = false
        override fun hasGesture(): Boolean = false
        override fun getMethod(): String = "GET"
        override fun getRequestHeaders(): MutableMap<String, String> = mutableMapOf()
    }

    @Test
    fun aPageThatTookTheTextIsNotAskedAgain() {
        val a = activity(shareIntent("shared words"))

        a.onShareDelivered("ok")

        assertNull("the delivery is done", a.pendingSharedText)
        assertEquals("and the retry count starts over", 0, a.shareDeliveryAttempts)
    }

    @Test
    fun aPageThatIsNotReadyYetIsAskedAgain() {
        val a = activity(shareIntent("shared words"))

        a.onShareDelivered("not-ready")
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertEquals("the text is still waiting", "shared words", a.pendingSharedText)
        assertEquals("and one retry has been spent", 1, a.shareDeliveryAttempts)
    }

    @Test
    fun theRetriesStopAfterTwenty() {
        val a = activity(shareIntent("shared words"))

        repeat(25) {
            a.onShareDelivered("not-ready")
            shadowOf(android.os.Looper.getMainLooper()).idle()
        }

        assertEquals("the page is not asked forever", 20, a.shareDeliveryAttempts)
        assertEquals("and the text is kept for the next share or page", "shared words", a.pendingSharedText)
    }

    @Test
    fun aPageThatAnswersNothingIsAskedAgainToo() {
        val a = activity(shareIntent("shared words"))

        a.onShareDelivered(null)
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertEquals("no answer is not an answer", 1, a.shareDeliveryAttempts)
    }

    @Test
    fun aShareWithNothingInItIsIgnored() {
        val a = activity(shareIntent(""))

        assertNull("an empty share hands nothing over", lastScript(a))
    }

    @Test
    fun anAnswerWithNothingPendingIsIgnored() {
        val a = activity()

        a.onShareDelivered("not-ready")
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertEquals("there is nothing to retry", 0, a.shareDeliveryAttempts)
        assertNull("and no script was run", lastScript(a))
    }

    @Test
    fun theDeliveryCallbackIsTheOneThePageAnswers() {
        val a = activity()
        a.pendingSharedText = "shared text"

        a.deliveryCallback.onReceiveValue("ok")

        assertNull("the page took it", a.pendingSharedText)
        assertEquals("and the attempts are reset", 0, a.shareDeliveryAttempts)
    }

    @Test
    fun theRetryIsWhatThePageNotBeingReadySchedules() {
        val a = activity()
        a.pendingSharedText = "shared text"
        a.shareDeliveryAttempts = 3

        a.retryDelivery.run()

        val delivered = org.robolectric.Shadows.shadowOf(a.webView).lastEvaluatedJavascript
        assertTrue("the retry hands the text over again: " + delivered, delivered.contains("sambungReceive"))
        assertEquals("the text is still pending until the page takes it", "shared text", a.pendingSharedText)
    }
}
