package com.androidharness.app.llm

import com.androidharness.app.agent.keepaliveFailureDetail
import com.androidharness.app.agent.keepaliveStopErrorFields
import com.androidharness.app.agent.keepaliveStopToken
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderErrorCaptureTest {

    @Test
    fun `nested error json parses code type param message`() {
        val captured = ProviderErrorCapture.capture(
            """HTTP 400: {"error":{"message":"Unknown parameter: 'prompt_cache_retention'.","type":"invalid_request_error","param":"prompt_cache_retention","code":"unknown_parameter"}}""")
        assertEquals(400, captured.httpCode)
        assertEquals("invalid_request_error", captured.type)
        assertEquals("unknown_parameter", captured.code)
        assertEquals("prompt_cache_retention", captured.param)
        assertEquals("Unknown parameter: 'prompt_cache_retention'.", captured.message)
        val rendered = captured.render()
        assertTrue(rendered, rendered.startsWith(
            "HTTP 400 type=invalid_request_error code=unknown_parameter " +
                "param=prompt_cache_retention message=Unknown parameter"))
    }

    @Test
    fun `null code is recorded as code null not dropped or stringified`() {
        // The device shape behind pingFailedNotRetriedHttp400ErrorCodeNullMessageM.
        val detail = keepaliveFailureDetail(
            """HTTP 400: {"error":{"message":"Invalid value for tools: function name too long for this endpoint","type":"invalid_request_error","param":"tools","code":null}}""",
            dedupedCount = 0, recovered = false)
        assertTrue(detail, detail.contains("code=null"))
        assertTrue(detail, detail.contains("type=invalid_request_error"))
        assertTrue(detail, detail.contains("param=tools"))
        assertTrue(detail, detail.contains(
            "message=Invalid value for tools: function name too long for this endpoint"))
        // Identity token names the failure structurally, no mid-word cut.
        assertEquals("pingFailedHttp400InvalidRequestError", keepaliveStopToken(detail))
        val fields = keepaliveStopErrorFields(detail, "")
        assertTrue(fields.toString(), fields.contains("keepaliveStopHttp=400"))
        assertTrue(fields.toString(), fields.contains("keepaliveStopErrorCode=null"))
        assertTrue(fields.toString(), fields.any {
            it.startsWith("keepaliveStopMessage=invalidValueForTools") &&
                it.contains("functionNameTooLongForThisEndpoint")
        })
    }

    @Test
    fun `gateway metadata raw nesting unwraps inner error`() {
        val captured = ProviderErrorCapture.capture(
            """HTTP 400: {"error":{"message":"Provider returned error","code":400,"metadata":{"provider_name":"Meta","raw":"{\"error\":{\"message\":\"messages.3.content: tool_use ids must be unique\",\"type\":\"invalid_request_error\",\"param\":\"messages.3\",\"code\":null}}"}} }""")
        assertEquals("invalid_request_error", captured.type)
        assertEquals("messages.3", captured.param)
        assertTrue(captured.codeWasNull)
        assertTrue(captured.message, captured.message.contains("tool_use ids must be unique"))
    }

    @Test
    fun `long message caps at 500 chars with the head intact`() {
        val long = "word ".repeat(300).trim()
        val rendered = ProviderErrorCapture.capture(
            """HTTP 400: {"error":{"message":"$long","type":"invalid_request_error","code":null}}"""
        ).render()
        assertTrue(rendered.length.toString(), rendered.length <= 500)
        assertTrue(rendered, rendered.contains("message=word word word"))
        assertTrue(rendered, rendered.endsWith("…"))
        // Far past the old ~48-char identity truncation.
        assertTrue(rendered.length > 400)
    }

    @Test
    fun `secrets and item ids are redacted before persisting`() {
        val detail = keepaliveFailureDetail(
            """HTTP 401: {"error":{"message":"bad key sk-liveSecretValue123456 Bearer abcdef1234567890 api_key=supersecretvalue rs_itemid123456 https://x.example/v1?key=querysecret","type":"authentication_error","code":"invalid_api_key"}}""",
            dedupedCount = 0, recovered = false)
        for (secret in listOf("sk-liveSecretValue123456", "abcdef1234567890",
            "supersecretvalue", "rs_itemid123456", "querysecret")) {
            assertFalse("$secret leaked in $detail", detail.contains(secret))
        }
        assertTrue(detail, detail.contains("[redacted"))
        assertTrue(detail, detail.contains("code=invalid_api_key"))
    }

    @Test
    fun `plain non-json failure still renders sanitized`() {
        val detail = keepaliveFailureDetail(
            "HTTP 400 Duplicate item found with id rs_secret123", 1, recovered = true)
        assertFalse(detail.contains("rs_secret123"))
        assertTrue(detail, detail.contains("[item id]"))
        assertTrue(detail, detail.contains("deduped 1"))
        assertNull(ProviderErrorCapture.parseRendered("new user turn"))
    }

    @Test
    fun `error fields survive into identity allowlist from prior detail`() {
        val failure = keepaliveFailureDetail(
            """HTTP 400: {"error":{"message":"prompt_cache_key exceeds maximum length of 64 characters","type":"invalid_request_error","param":"prompt_cache_key","code":null}}""",
            dedupedCount = 0, recovered = false)
        // After a new turn the failure sits in priorDetail; identity
        // diagnostics must still surface the full reason.
        val identity = CacheDiagnostics.sanitizeIdentityDetail(
            (listOf("keepaliveState=stopped", "keepalivePings=0",
                "keepalivePriorStop=${keepaliveStopToken(failure)}") +
                keepaliveStopErrorFields("new user turn", failure))
                .joinToString(";"))!!
        assertTrue(identity, identity.contains(
            "keepalivePriorStop=pingFailedHttp400InvalidRequestError"))
        assertTrue(identity, identity.contains("keepaliveStopHttp=400"))
        assertTrue(identity, identity.contains(
            "keepaliveStopErrorParam=promptCacheKey"))
        assertTrue(identity, identity.contains(
            "keepaliveStopMessage=promptCacheKeyExceedsMaximumLengthOf64Characters"))
    }
}
