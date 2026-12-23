package com.androidharness.app.data.env

import com.androidharness.app.IHarnessService
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class CancellableServiceCommandTest {
    private class Runner {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = AtomicInteger()
        @Volatile var progressFailure = false
        val progressPolls = AtomicInteger()
        val globalStops = AtomicInteger()
        val commands = ConcurrentHashMap<String, Thread>()
        private val ids = AtomicInteger()
        val service = Proxy.newProxyInstance(IHarnessService::class.java.classLoader,
            arrayOf(IHarnessService::class.java)) { _, method, args ->
            when (method.name) {
                "registerCommand" -> ids.incrementAndGet().toString()
                "execRegistered" -> {
                    val id = args!![0] as String
                    commands[id] = Thread.currentThread()
                    started.countDown()
                    try { release.await(10, TimeUnit.SECONDS); "exit=0\ntimeout=0\nok" }
                    catch (_: InterruptedException) { "exit=-130\ntimeout=0\ncancelled" }
                    finally { commands.remove(id); Thread.interrupted() }
                }
                "cancelCommand" -> { cancelled.incrementAndGet(); commands[args!![0]]?.interrupt(); null }
                "commandProgress" -> {
                    progressPolls.incrementAndGet()
                    if (progressFailure) error("unknown transaction")
                    "pid=4242;outputBytes=1024;lastOutputAgeMs=500;cpuTicks=${1000 + progressPolls.get() * 100};alive=1"
                }
                "cancelActive" -> { globalStops.incrementAndGet(); 0 }
                else -> error("Unexpected service call: ${method.name}")
            }
        } as IHarnessService
    }

    @Test(timeout = 10_000) fun `cancellation interrupts a blocking service call without stopping other commands`() = runBlocking {
        val runner = Runner()
        val job = launch(Dispatchers.Default) {
            runner.service.execCancellable(arrayOf("sh"), null, null, 1024, 60_000)
        }
        try {
            assertTrue(runner.started.await(3, TimeUnit.SECONDS))
            withTimeout(2_000) { job.cancelAndJoin() }
            assertTrue(job.isCancelled)
            assertTrue(runner.commands.isEmpty())
            assertTrue(runner.cancelled.get() > 0)
            assertEquals(0, runner.globalStops.get())
        } finally { runner.release.countDown(); job.cancelAndJoin() }
    }

    @Test(timeout = 10_000) fun `successful service calls keep their result and release the reservation`() = runBlocking {
        val runner = Runner()
        runner.release.countDown()
        assertEquals("exit=0\ntimeout=0\nok", runner.service.execCancellable(arrayOf("sh"), null, null, 1024, 60_000))
        assertTrue(runner.commands.isEmpty())
        assertTrue(runner.cancelled.get() > 0)
        assertEquals(0, runner.globalStops.get())
    }

    @Test(timeout = 10_000) fun `progress polls report pid output and cpu while exec blocks`() = runBlocking {
        val runner = Runner()
        val polls = java.util.Collections.synchronizedList(mutableListOf<ServiceProgressPoll>())
        val job = launch(Dispatchers.Default) {
            runner.service.execCancellable(arrayOf("sh"), null, null, 1024, 60_000,
                onProgress = { polls += it }, progressIntervalMs = 50)
        }
        try {
            assertTrue(runner.started.await(3, TimeUnit.SECONDS))
            val deadline = System.currentTimeMillis() + 3_000
            while (polls.size < 2 && System.currentTimeMillis() < deadline) delay(25)
            assertTrue("expected progress polls, got $polls", polls.size >= 2)
            assertEquals(4242, polls.first().progress?.pid)
            assertEquals(1024L, polls.first().progress?.outputBytes)
            assertTrue(polls.last().progress!!.cpuTicks!! > polls.first().progress!!.cpuTicks!!)
            assertNull(polls.first().limitation)
        } finally { runner.release.countDown(); job.join() }
    }

    @Test(timeout = 10_000) fun `old runner progress failure names the limitation once`() = runBlocking {
        val runner = Runner()
        runner.progressFailure = true
        val polls = java.util.Collections.synchronizedList(mutableListOf<ServiceProgressPoll>())
        val job = launch(Dispatchers.Default) {
            runner.service.execCancellable(arrayOf("sh"), null, null, 1024, 60_000,
                onProgress = { polls += it }, progressIntervalMs = 50)
        }
        try {
            assertTrue(runner.started.await(3, TimeUnit.SECONDS))
            val deadline = System.currentTimeMillis() + 3_000
            while (polls.isEmpty() && System.currentTimeMillis() < deadline) delay(25)
            delay(200)
            assertEquals(1, polls.size)
            assertNull(polls.single().progress)
            assertTrue(polls.single().limitation!!.contains("older runner"))
        } finally { runner.release.countDown(); job.join() }
    }
}
