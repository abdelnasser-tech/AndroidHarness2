package com.androidharness.app.core

import kotlinx.coroutines.CancellationException

/**
 * runCatching for suspend work that must not swallow cancellation:
 * a cancelled coroutine stays cancelled (structured concurrency),
 * every other failure is contained exactly as runCatching contained it.
 */
suspend inline fun <T> runCatchingSuspend(block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }
