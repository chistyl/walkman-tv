package com.walkman.tv.source.js

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ScriptHttpClientTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `request honors the script timeout option`() {
        server.enqueue(
            MockResponse()
                .setHeadersDelay(500, TimeUnit.MILLISECONDS)
                .setBody("ok"),
        )
        val completion = CountDownLatch(1)
        val error = AtomicReference<String?>()

        ScriptHttpClient(OkHttpClient()).send(
            requestKey = "slow-request",
            url = server.url("/slow").toString(),
            options = JSONObject().put("timeout", 50),
        ) { message, _ ->
            error.set(message)
            completion.countDown()
        }

        assertTrue("request did not finish", completion.await(2, TimeUnit.SECONDS))
        assertNotNull("request ignored options.timeout", error.get())
    }
    @Test
    fun formDataUsesMultipartBodyWithBoundary() {
        server.enqueue(MockResponse().setBody("{}"))
        val completion = CountDownLatch(1)

        ScriptHttpClient(OkHttpClient()).send(
            requestKey = "multipart-request",
            url = server.url("/upload").toString(),
            options = JSONObject()
                .put("method", "POST")
                .put("formData", JSONObject().put("songId", "abc123")),
        ) { _, _ -> completion.countDown() }

        assertTrue("multipart request did not finish", completion.await(2, TimeUnit.SECONDS))
        val request = server.takeRequest()
        assertTrue(request.getHeader("Content-Type").orEmpty().startsWith("multipart/form-data; boundary="))
        val body = request.body.readUtf8()
        assertTrue(body.contains("name=\"songId\""))
        assertTrue(body.contains("abc123"))
    }

    @Test
    fun jsonStringBodyMatchesLxFetchSerialization() {
        server.enqueue(MockResponse().setBody("{}"))
        val completion = CountDownLatch(1)

        ScriptHttpClient(OkHttpClient()).send(
            requestKey = "json-string-request",
            url = server.url("/json").toString(),
            options = JSONObject()
                .put("method", "POST")
                .put("body", "hello"),
        ) { _, _ -> completion.countDown() }

        assertTrue("JSON request did not finish", completion.await(2, TimeUnit.SECONDS))
        val request = server.takeRequest()
        assertEquals("\"hello\"", request.body.readUtf8())
        assertTrue(request.getHeader("Content-Type").orEmpty().contains("application/json"))
    }
}
