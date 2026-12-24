package com.androidharness.app.local

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class GpuDownloadFailureTest {
    @Test fun unpublishedPackageIsDefinitiveAndNeverAutoRetried() {
        // Publish token unset in CI -> content-addressed asset absent -> 404.
        for (code in listOf(404, 410)) {
            val failure = GpuDownloadFailure.classifyHttp(code)
            assertEquals(GpuDownloadFailure.NOT_PUBLISHED, failure)
            assertFalse("HTTP $code must not auto-retry", failure.autoRetryAllowed)
        }
    }

    @Test fun onlyTransientHttpMayAutoRetry() {
        for (code in listOf(408, 429, 500, 502, 503)) {
            assertEquals(GpuDownloadFailure.TRANSIENT_HTTP, GpuDownloadFailure.classifyHttp(code))
            assertTrue(GpuDownloadFailure.classifyHttp(code).autoRetryAllowed)
        }
        for (code in listOf(400, 401, 403, 422)) {
            assertEquals(GpuDownloadFailure.REJECTED_HTTP, GpuDownloadFailure.classifyHttp(code))
            assertFalse(GpuDownloadFailure.classifyHttp(code).autoRetryAllowed)
        }
    }

    @Test fun storedKindRoundTripsAndUnknownIsAbsent() {
        assertEquals(GpuDownloadFailure.NOT_PUBLISHED, GpuDownloadFailure.fromName("NOT_PUBLISHED"))
        assertNull(GpuDownloadFailure.fromName(null))
        assertNull(GpuDownloadFailure.fromName("from-a-newer-build"))
    }

    @Test fun failedStateCarriesKindAndCodeForLocalizedUi() {
        val state = GpuInstallState(
            GpuInstallPhase.FAILED,
            failure = GpuDownloadFailure.NOT_PUBLISHED,
            httpCode = 404,
        )
        assertFalse(state.busy)
        assertEquals(404, state.httpCode)
        assertNull(GpuInstallState().failure)
    }

    @Test fun automaticConvergeConsultsFailureKind() {
        val managed = File("src/main/java/com/androidharness/app/ManagedComponents.kt").readText()
        assertTrue(managed.contains("gpuState.failure?.autoRetryAllowed != false"))
        val worker = File(
            "src/githubDelivery/java/com/androidharness/app/local/GpuDownloadWorker.kt",
        ).readText()
        // One attempt, definitive failure: WorkManager must never reschedule it.
        assertFalse(worker.contains("Result.retry"))
        assertTrue(worker.contains("\"errorKind\" to e.failure.name"))
    }
}
