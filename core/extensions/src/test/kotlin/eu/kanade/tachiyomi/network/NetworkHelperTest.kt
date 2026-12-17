package eu.kanade.tachiyomi.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkHelperTest {
    @Test
    fun keepsSupportedAcceptEncodingValues() {
        assertNull(supportedAcceptEncoding(null))
        assertEquals("gzip", supportedAcceptEncoding("gzip"))
        assertEquals("identity", supportedAcceptEncoding("identity"))
    }

    @Test
    fun stripsEncodingsOkHttpDoesNotDecode() {
        assertNull(supportedAcceptEncoding("gzip, deflate, br"))
        assertNull(supportedAcceptEncoding("gzip, zstd"))
    }

    @Test
    fun dataSaverAddsAdvisoryHintsForImageRequests() {
        assertTrue(dataSaverRequestHeaders(false, "/page.jpg", null).isEmpty())
        assertEquals(
            mapOf(
                "Save-Data" to "on",
                "Accept" to "image/webp,image/*,*/*;q=0.8",
            ),
            dataSaverRequestHeaders(true, "/chapter/page.jpg", "*/*"),
        )
        assertEquals(
            mapOf("Save-Data" to "on"),
            dataSaverRequestHeaders(true, "/image?id=123", null),
        )
    }

    @Test
    fun dataSaverPreservesAnExtensionSpecificAcceptHeader() {
        assertEquals(
            mapOf("Save-Data" to "on"),
            dataSaverRequestHeaders(true, "/page.png", "image/png"),
        )
    }

    @Test
    fun replacesNonBrowserDefaultUserAgents() {
        assertTrue(shouldReplaceHttpAgent(null))
        assertTrue(shouldReplaceHttpAgent(""))
        assertTrue(shouldReplaceHttpAgent("Tankobun Android"))
        assertTrue(shouldReplaceHttpAgent("Dalvik/2.1.0 (Linux; U; Android 16)"))
    }

    @Test
    fun keepsBrowserLikeDefaultUserAgent() {
        assertFalse(
            shouldReplaceHttpAgent(
                "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 Chrome/125.0.0.0 Mobile Safari/537.36",
            ),
        )
    }

    @Test
    fun defaultClientMatchesBundledSourceInterceptorContract() {
        val client = NetworkHelper().client
        val applicationInterceptors = client.interceptors.mapNotNull { it::class.simpleName }
        val networkInterceptors = client.networkInterceptors.mapNotNull { it::class.simpleName }

        assertTrue("UserAgentInterceptor" in applicationInterceptors)
        assertTrue("UncaughtExceptionInterceptor" in applicationInterceptors)
        assertTrue("CloudflareInterceptor" in applicationInterceptors)
        assertTrue("DataSaverInterceptor" in applicationInterceptors)
        assertFalse("IgnoreGzipInterceptor" in networkInterceptors)
        assertFalse("BrotliInterceptor" in networkInterceptors)
    }

    @Test
    fun networkHelpersShareConnectionsCookiesAndDiskCache() {
        assertSame(NetworkHelper().client, NetworkHelper().client)
    }
}
