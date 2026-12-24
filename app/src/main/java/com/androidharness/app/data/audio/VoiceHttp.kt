package com.androidharness.app.data.audio

import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Cancellable OkHttp execution shared by the voice clients, which each
 * carried an identical private copy: cancelling the coroutine cancels the
 * call, and a response arriving after cancellation is closed, not leaked.
 */
internal suspend fun OkHttpClient.executeCancellable(request: Request): Response =
    newCall(request).executeCancellable()

internal suspend fun Call.executeCancellable(): Response =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { runCatching { cancel() } }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (continuation.isActive) continuation.resume(response)
                else response.close()
            }
        })
    }
