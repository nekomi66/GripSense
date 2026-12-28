package com.gripsense.caller.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudUrlsTest {

    @Test
    fun buildsAndValidatesDownloads() {
        val github = CloudUrls.githubDownloadUrl("v2.19.0", "GripSense-2.19.0.apk")
        assertEquals(
            "https://github.com/nekomi66/GripSense/releases/download/v2.19.0/GripSense-2.19.0.apk",
            github
        )
        val githubUrl = github!!
        assertTrue(CloudUrls.isTrustedDownload(githubUrl))

        val proxy = CloudUrls.proxyDownloadUrl(
            CloudUrls.PROXY_BASE,
            "v2.19.0",
            "GripSense-2.19.0.apk"
        )
        assertEquals(
            "https://gripsense.7319520.xyz/download/v2.19.0/GripSense-2.19.0.apk",
            proxy
        )
        val proxyUrl = proxy!!
        assertTrue(CloudUrls.isTrustedDownload(proxyUrl))
        assertEquals(githubUrl, CloudUrls.toGithubDownload(proxyUrl))
    }

    @Test
    fun rejectsForeignOrMalformedUrls() {
        assertFalse(CloudUrls.isTrustedDownload("https://evil.example/download/x/y.apk"))
        assertFalse(CloudUrls.isTrustedDownload("http://github.com/nekomi66/GripSense/releases/download/v1/a.apk"))
        assertNull(CloudUrls.githubDownloadUrl("../v1", "a.apk"))
        assertNull(CloudUrls.proxyDownloadUrl("https://evil.example", "v1", "a.apk"))
    }
}
