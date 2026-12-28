package com.androidharness.app.ui.chat

import com.androidharness.app.agent.pendingToolSchemaIdentityDetail
import com.androidharness.app.data.db.UsageEventEntity
import com.androidharness.app.llm.CacheDiagnostics
import com.androidharness.app.llm.ModelsDev
import org.junit.Assert.*
import org.junit.Test

class CacheUsageTest {
    private fun row(input: Long, cached: Long, reported: Boolean = true, writes: Long = 0, model: String = "m") =
        UsageEventEntity(sessionId = "s", providerName = "p", model = model, inputTokens = input,
            outputTokens = 50, cachedTokens = cached, cacheWriteTokens = writes, createdAt = 1,
            turnId = "t", cacheReported = reported)

    @Test fun `invalid provider counts are unavailable instead of clamped into a fake full hit`() {
        val rows = listOf(row(100, 101), row(100, -1), row(100, 80, writes = 30))
        assertNull(cacheUsageSummary(rows).rate)
        assertEquals(3, cacheUsageSummary(rows).unknown)
        rows.forEach { assertNull(cacheReadCost(it, ModelsDev.CachePrices(2.0, 0.5, 2.5))) }
    }

    @Test fun `nemotron no cache support is expected not a problem or miss`() {
        val rows = listOf(row(252_000, 0, model = "nvidia/nemotron-3-ultra:free"))
        val summary = cacheUsageSummary(rows)
        assertEquals("No cache support \u00b7 expected", summary.label)
        assertEquals(0, summary.misses)
        assertEquals(1, summary.noSupport)
        assertTrue(cacheProblemKinds(rows[0]).isEmpty())
        assertNull(cacheProblemSummary(rows))
        // Meta stays strict.
        val meta = listOf(row(252_000, 0, model = "muse-ember-1.1"))
        assertEquals(1, cacheUsageSummary(meta).misses)
        assertTrue(cacheProblemKinds(meta[0]).isNotEmpty())
    }

    @Test fun `healthy append history at high hit is not a problem`() {
        val healthy = row(100_000, 97_720, model = "muse-ember-1.1")
            .copy(firstDiff = "msg[223](TOOL)+msgCount(238->241)")
        assertTrue(cacheProblemKinds(healthy).isEmpty())
        val low = row(100_000, 50_000, model = "muse-ember-1.1")
            .copy(firstDiff = "msg[223](TOOL)+msgCount(238->241)")
        assertTrue("history" in cacheProblemKinds(low))
        val early = row(100_000, 97_720, model = "muse-ember-1.1")
            .copy(firstDiff = "msg[2](TOOL)+msgCount(238->241)")
        assertTrue("history" in cacheProblemKinds(early))
        val system = row(100_000, 97_720, model = "muse-ember-1.1")
            .copy(firstDiff = "system[0]+msg[223](TOOL)+msgCount(238->241)")
        assertTrue(cacheProblemKinds(system).isNotEmpty())
    }

    @Test fun `near full and tiny cache hits are never rounded to complete hit or miss`() {
        assertEquals("Cache hit · 99.94%", cacheUsageSummary(listOf(row(125260, 125184))).label)
        assertEquals("Cache hit · 99.99%", cacheUsageSummary(listOf(row(1000000, 999999))).label)
        assertEquals("Cache partial · <0.01%", cacheUsageSummary(listOf(row(1000000, 1))).label)
        assertEquals("Cache hit · 100%", cacheUsageSummary(listOf(row(100, 100))).label)
    }

    @Test fun `one cached token of 300k is a partial never a hit`() {
        val tiny = cacheUsageSummary(listOf(row(300000, 1)))
        assertEquals(0, tiny.hits)
        assertEquals(1, tiny.partials)
        assertEquals(0, tiny.misses)
        assertEquals("Cache partial · <0.01%", tiny.label)
        // Boundary: exactly 90 percent is a hit, just under is partial,
        // zero is a miss; counts always sum to the known requests.
        val mixed = cacheUsageSummary(listOf(
            row(1000, 900), row(1000, 899), row(1000, 0), row(1000, 0, reported = false)))
        assertEquals(1, mixed.hits)
        assertEquals(1, mixed.partials)
        assertEquals(1, mixed.misses)
        assertEquals(1, mixed.unknown)
        assertEquals("1 hits (\u226590%) · 1 partial · 1 misses · 1 unreported", mixed.countsLabel)
        assertTrue(isCacheHit(900, 1000))
        assertTrue(isCachePartial(899, 1000))
        assertFalse(isCacheHit(0, 1000))
        assertFalse(isCachePartial(0, 1000))
        assertFalse(isCacheHit(10, 0))
    }

    @Test fun `missing explicit cache rates are not guessed`() {
        val price = ModelsDev.CachePrices(10.0, null, null)
        assertNull(cacheReadCost(row(100, 80), price))
        assertNull(cacheMissCost(row(100, 0, writes = 100), price))
        assertEquals(0.001, cacheMissCost(row(100, 0), price)!!, 0.00001)
    }

    @Test fun `catalog entry without cache rates gives footer unknown not invented`() {
        val catalog = """
        {"acme": {"id": "acme", "name": "Acme", "models": {
          "acme-nocache-1": {"id": "acme-nocache-1", "cost": {"input": 2.0, "output": 4.0}}
        }}}
        """.trimIndent()
        ModelsDev.replaceForTesting(ModelsDev.parse(catalog).entries)
        try {
            val price = cachePricesFor(row(1000000, 500000, model = "acme-nocache-1"))!!
            assertEquals(2.0, price.input, 0.0)
            assertNull(price.read)
            assertNull(price.write)
            // Cached row cannot be priced; uncached row still can.
            assertNull(totalInputCost(row(1000000, 500000, model = "acme-nocache-1"), price))
            assertEquals(2.0, totalInputCost(row(1000000, 0, model = "acme-nocache-1"), price)!!, 1e-9)
        } finally {
            ModelsDev.replaceForTesting(emptyMap())
        }
    }

    @Test fun `live indicator follows hit then miss while completion combines both`() {
        val hit = listOf(row(100, 80))
        assertEquals("Cache partial · 80%", cacheIndicatorSummary(hit, running = true).label)
        val mixed = hit + row(100, 0)
        assertEquals("Cache missed", cacheIndicatorSummary(mixed, running = true).label)
        assertEquals("Cache partial · 40%", cacheIndicatorSummary(mixed, running = false).label)
        assertEquals(80, cacheUsageSummary(mixed).cached.toInt())
    }

    @Test fun `live indicator follows miss then hit without averaging the latest hit`() {
        val mixed = listOf(row(900, 0), row(100, 80))
        assertEquals("Cache partial · 80%", cacheIndicatorSummary(mixed, running = true).label)
        assertEquals("Cache partial · 8%", cacheIndicatorSummary(mixed, running = false).label)
    }

    @Test fun `latest unreported usage cannot leave a stale hit or invent a miss`() {
        val rows = listOf(row(100, 80), row(100, 0, reported = false))
        assertEquals("Cache unavailable", cacheIndicatorSummary(rows, running = true).label)
        assertEquals("Cache partial · 80% · partial data", cacheIndicatorSummary(rows, running = false).label)
        assertNull(cacheIndicatorSummary(emptyList(), running = true).rate)
    }

    @Test fun `rate weights tokens across requests and counts writes as misses`() {
        val result = cacheUsageSummary(listOf(row(100, 80), row(900, 0, writes = 900)))
        assertEquals(8.0, result.rate!!, 0.00001)
        assertEquals(0, result.hits)
        assertEquals(1, result.partials)
        assertEquals(1, result.misses)
        assertEquals("Cache partial · 8%", result.label)
    }

    @Test fun `missing usage is not a miss or part of the denominator`() {
        val result = cacheUsageSummary(listOf(row(100, 80), row(900, 0, reported = false)))
        assertEquals(80.0, result.rate!!, 0.00001)
        assertEquals(0, result.misses)
        assertEquals(1, result.unknown)
        assertTrue(result.label.contains("partial"))
        assertEquals("Cache unavailable", cacheUsageSummary(listOf(row(100, 0, false))).label)
        assertEquals("Cache missed", cacheUsageSummary(listOf(row(100, 0))).label)
    }

    @Test fun `miss cost includes uncached input and cache writes without output`() {
        val price = ModelsDev.CachePrices(input = 10.0, read = 2.0, write = 12.5)
        assertEquals(11.25, cacheMissCost(row(1000000, 0, writes = 500000), price)!!, 0.00001)
        assertNull(cacheMissCost(row(100, 0, false), price))
        assertNull(cacheMissCost(row(100, 0), null))
    }

    @Test fun `cost includes only cached reads at that models read price`() {
        val price = ModelsDev.CachePrices(input = 10.0, read = 2.0, write = 12.5)
        assertEquals(0.4, cacheReadCost(row(1000000, 200000, writes = 500000), price)!!, 0.00001)
        assertNull(cacheReadCost(row(100, 80), null))
        assertNull(cacheReadCost(row(100, 0, false), price))
        assertEquals(0.0, cacheReadCost(row(100, 0), null)!!, 0.0)
        assertEquals(0.0, cacheReadCost(row(100, 80), price.copy(read = 0.0))!!, 0.0)
    }

    @Test fun `total input cost includes uncached cached and writes plus savings`() {
        val price = ModelsDev.CachePrices(input = 10.0, read = 2.0, write = 12.5)
        val r = row(1000000, 200000, writes = 500000)
        assertEquals(0.4 + 3.0 + 6.25, totalInputCost(r, price)!!, 0.00001)
        assertEquals(1.6, cacheSavings(r, price)!!, 0.00001)
        assertNull(totalInputCost(r, price.copy(write = null)))
        assertNull(totalInputCost(r, null))
    }

    @Test fun `meta prices exact and unknown model no fake estimate`() {
        assertEquals(0.15, metaCachePrices("muse-spark-1.3", 100)!!.read!!, 0.0)
        assertEquals(0.002, metaCachePrices("muse-ember-1.1", 400000)!!.read!!, 0.0)
        assertEquals(0.30, metaCachePrices("muse-ember-1.0", 300000)!!.input, 0.0)
        assertEquals(0.10, metaCachePrices("muse-ember-1.0", 100000)!!.input, 0.0)
        assertEquals(4.00, metaCachePrices("muse-wonder-1.0", 100)!!.input, 0.0)
        assertNull(metaCachePrices("muse-spark-9.9", 100))
        assertNull(cachePricesFor(row(100, 80, model = "totally-unknown-model-xyz")))
        val ember = row(4301103, 3902204, model = "muse-ember-1.1")
        assertEquals(0.0357, totalInputCost(ember, cachePricesFor(ember))!!, 0.0001)
    }

    @Test fun `miss reason names prefix change versus idle eviction`() {
        fun low(diff: String?, cls: String? = "main") =
            row(300000, 4084).copy(firstDiff = diff, cacheClass = cls)
        assertTrue(cacheMissReason(low("system"))!!.contains("System prefix changed"))
        assertTrue(cacheMissReason(low("tools"))!!.contains("Tool set changed"))
        // A low stable-prefix row must not claim the uncached share is
        // only the new tail and rounding: part of the old prefix missed.
        assertFalse(cacheMissReason(low("none"))!!.contains("idle eviction"))
        assertTrue(cacheMissReason(low("none"))!!.contains("part of the old prefix also missed"))
        assertFalse(cacheMissReason(low("none"))!!.contains("uncached share is the new tail"))
        assertFalse(cacheMissReason(low("msg[42](USER(tail))"))!!.contains("idle eviction"))
        assertTrue(cacheMissReason(low("msg[42](USER(tail))"))!!.contains("part of the prior prefix also missed"))
        assertTrue(cacheMissReason(low("firstRequestNewChat"))!!.contains("new chat"))
        assertTrue(cacheMissReason(low("firstRequestRestart"))!!.contains("since app restart"))
        assertTrue(cacheMissReason(low("firstRequestProviderSwitch"))!!.contains("protocol or model changed"))
        assertTrue(cacheMissReason(low("firstRequestPrefixChanged"))!!.contains("prefix changed while away"))
        assertTrue(cacheMissReason(low("firstRequest"))!!.contains("since app restart or snapshot reset"))
        assertFalse(cacheMissReason(low("firstRequest"))!!.contains("in this session"))
        assertTrue(cacheMissReason(low("none", "keepalive"))!!.startsWith("Keepalive ping:"))
        // High hits and missing diagnostics show no reason.
        assertNull(cacheMissReason(row(300000, 290000).copy(firstDiff = "system")))
        // A low main row with no recorded diff is attributed as unknown,
        // never left unexplained.
        assertTrue(cacheMissReason(low(null))!!.contains("no recorded prefix diff"))
        assertTrue(cacheMissReason(low(null))!!.contains("cause is unknown"))
    }

    @Test fun `system change wording separates intentional rebuild from deferred volatile`() {
        fun low(diff: String, identity: String? = null) =
            row(303094, 0).copy(firstDiff = diff, cacheClass = "main",
                cacheIdentity = identity)
        // In-session: volatile skill/worldbook/file churn is deferred
        // while pinned, so it must not be named as the cause.
        val inSession = cacheMissReason(low("system[0]"))!!
        assertTrue(inSession.contains("intentional non-volatile rebuild"))
        assertTrue(inSession.contains("deferred while pinned"))
        assertFalse(inSession.contains("(skills, settings, agent or worldbook)"))
        // Device row shape: restart + system[0], processAgeMin=0. A
        // snapshot adopted after restart may have picked up deferred
        // volatile content; exact input stays unrecorded.
        val restart = cacheMissReason(low(
            "firstRequestRestart+system[0]+msg[8](TOOL)+msgCount(180->186)",
            "system=changed;tools=same;history=changed;processAgeMin=0;" +
                "divergenceClass=systemChanged"))!!
        assertTrue(restart.contains("adopted after restart"))
        assertTrue(restart.contains("exact input not recorded"))
        assertTrue(restart.contains("not routine volatile churn"))
        assertFalse(restart.contains("(skills, settings, agent or worldbook)"))
        // App update names the version step as the intentional rebuild.
        val updated = cacheMissReason(low("system",
            "system=changed;appVersion=121->122;divergenceClass=systemChanged"))!!
        assertTrue(updated.contains("app updated 121->122"))
        // Section-count form keeps counts and the same distinction.
        val counted = cacheMissReason(low("systemCount(2->3)"))!!
        assertTrue(counted.contains("System section count changed (2->3)"))
        assertTrue(counted.contains("intentional non-volatile rebuild"))
    }

    @Test fun `headline excludes aux classes but cost totals keep them`() {
        val main = row(1000, 900).copy(cacheClass = "main")
        val compaction = row(5000, 0).copy(cacheClass = "compaction", firstDiff = "compaction")
        val subagent = row(2000, 100).copy(cacheClass = "subagent")
        val vision = row(1000, 0).copy(cacheClass = "vision")
        val rows = listOf(compaction, main, subagent, vision)
        // Headline is the main request alone, not dragged to 1000/9000.
        val summary = cacheUsageSummary(rows)
        assertEquals(1000, summary.input)
        assertEquals(900, summary.cached)
        assertEquals(90.0, summary.rate!!, 0.00001)
        assertEquals(0, summary.misses)
        assertEquals(0, summary.unknown)
        // While running, a later aux row does not replace the main rate.
        assertEquals("Cache hit · 90%", cacheIndicatorSummary(rows, running = true).label)
        // Cost still counts every row.
        val price = ModelsDev.CachePrices(input = 10.0, read = 1.0, write = 10.0)
        val total = rows.sumOf { totalInputCost(it, price)!! }
        assertEquals(totalInputCost(main, price)!! + totalInputCost(compaction, price)!! +
            totalInputCost(subagent, price)!! + totalInputCost(vision, price)!!, total, 0.00001)
        assertTrue(total > totalInputCost(main, price)!!)
        // An unreported aux row does not make the headline partial.
        val withUnknownAux = listOf(main, row(5000, 0, reported = false).copy(cacheClass = "compaction"))
        assertEquals("Cache hit · 90%", cacheUsageSummary(withUnknownAux).label)
        // Code and chat share the main headline; legacy null rows too.
        val mixed = listOf(row(100, 50).copy(cacheClass = "code"), row(100, 50),
            row(10000, 0).copy(cacheClass = "subagent"))
        assertEquals(50.0, cacheUsageSummary(mixed).rate!!, 0.00001)
    }

    @Test fun `aux only footer headlines its own rows`() {
        val aside = listOf(row(100, 80).copy(cacheClass = "aside"), row(100, 0).copy(cacheClass = "aside"))
        assertEquals("Cache partial · 40%", cacheUsageSummary(aside).label)
        assertEquals("Cache missed", cacheIndicatorSummary(aside, running = true).label)
    }

    @Test fun `aux rows are labeled and explained as their own class`() {
        assertEquals("Compaction", cacheClassLabel(row(1, 0).copy(cacheClass = "compaction")))
        assertEquals("Subagent", cacheClassLabel(row(1, 0).copy(cacheClass = "subagent")))
        assertEquals("Vision", cacheClassLabel(row(1, 0).copy(cacheClass = "vision")))
        assertNull(cacheClassLabel(row(1, 0).copy(cacheClass = "main")))
        assertNull(cacheClassLabel(row(1, 0)))
        // Warm compaction is a main-prefix replay, never explained away
        // as its own class. Cold compaction states the exact reason.
        val warm = cacheMissReason(row(350000, 19060).copy(
            cacheClass = "compaction", firstDiff = "compactionWarmNoSnapshot"))!!
        assertTrue(warm.contains("Warm compaction replayed"))
        assertTrue(warm.contains("No persisted prefix snapshot"))
        assertTrue(warm.contains("only the shared head"))
        assertFalse(warm.contains("own cache class"))
        // Zero cached is not a head hit: nothing served, so the wording
        // must say divergence at the start, cold routing, or full eviction.
        val zero = cacheMissReason(row(350000, 0).copy(
            cacheClass = "compaction", firstDiff = "compactionWarmNoSnapshot"))!!
        assertTrue(zero.contains("served nothing from cache"))
        assertFalse(zero.contains("only the shared head"))
        assertFalse(zero.contains("reconstructed"))
        val cold = cacheMissReason(row(5000, 0).copy(
            cacheClass = "compaction", firstDiff = "compactionColdDifferentModel"))!!
        assertTrue(cold.contains("summary model differs"))
        val legacy = cacheMissReason(row(5000, 0).copy(cacheClass = "compaction"))!!
        assertTrue(legacy.contains("predates warm/cold recording"))
        val stripped = cacheMissReason(row(350000, 19060).copy(
            cacheClass = "compaction", firstDiff = "compactionWarm", downgradeLevel = 1))!!
        assertTrue(stripped.contains("retention field was stripped"))
        val sub = cacheMissReason(row(5000, 10).copy(cacheClass = "subagent", firstDiff = "system"))!!
        assertTrue(sub.startsWith("Subagent request:"))
        val vis = cacheMissReason(row(5000, 0).copy(cacheClass = "vision"))!!
        assertTrue(vis.contains("Vision request under its own cache class"))
    }

    @Test fun `append and known rewrites get truthful wording`() {
        fun low(diff: String) = row(300000, 4084).copy(firstDiff = diff, cacheClass = "main")
        val append = cacheMissReason(low("append"))!!
        assertTrue(append.contains("Only new messages were appended"))
        assertTrue(append.contains("part of the old prefix also missed"))
        assertFalse(append.contains("uncached share is that new"))
        assertFalse(append.contains("idle eviction"))
        assertFalse(append.contains("History changed"))
        assertTrue(cacheMissReason(low("toolsAppend"))!!.contains("appended to the tool list"))
        assertTrue(cacheMissReason(low("compaction"))!!.contains("compacted into a summary"))
        assertTrue(cacheMissReason(low("shrink"))!!.contains("stepped hygiene batch"))
        assertTrue(cacheMissReason(low("imageEvicted"))!!.contains("images were evicted"))
        assertTrue(cacheMissReason(low("msgCount"))!!.contains("History got shorter"))
    }

    @Test fun `composite diff components each earn their reason`() {
        fun low(diff: String, cls: String? = "main", downgrade: Int = 0) =
            row(300000, 4084).copy(firstDiff = diff, cacheClass = cls, downgradeLevel = downgrade)
        val composite = cacheMissReason(low("system[1]+tools[2]+msg[3](USER)+key"))!!
        assertTrue(composite.contains("System prefix changed at system[1]"))
        val folded = cacheMissReason(low(
            "firstRequestPrefixChanged+compaction+system[0]+msg[0](SYSTEM)+key"))!!
        assertTrue(folded.contains("unavoidable cold start"))
        assertTrue(folded.contains(
            "intentional non-volatile rebuild on top of the folded-history"))
        assertTrue(folded.contains(
            "avoidable routing change on top of the folded-history cold start"))
        assertTrue(composite.contains("tool set changed at tools[2]"))
        assertTrue(composite.contains("history changed at msg[3](USER)"))
        assertTrue(composite.contains("cache routing key changed"))
        val restartAppend = cacheMissReason(low("firstRequestRestart+append(+2)"))!!
        assertTrue(restartAppend.contains("since app restart"))
        assertTrue(restartAppend.lowercase().contains("only new messages were appended (+2)"))
        assertFalse(restartAppend.contains("prefix unchanged"))
        val prefixChanged = cacheMissReason(low("firstRequestPrefixChanged+systemCount(2->3)"))!!
        assertTrue(prefixChanged.contains("since app restart"))
        assertTrue(prefixChanged.lowercase().contains("system section count changed (2->3)"))
        val compaction = cacheMissReason(low("compaction+msg[0](SYSTEM)+msgCount(3->2)"))!!
        assertTrue(compaction.contains("compacted into a summary"))
        assertTrue(compaction, compaction.contains("history got shorter at the fold (3->2)"))
        assertTrue(compaction, compaction.contains(
            "fold summary replaced the earlier history head at msg[0](SYSTEM)"))
        assertTrue(compaction, compaction.contains("not the system prompt"))
        val toolsAppend = cacheMissReason(low("toolsAppend(4->7)+params"))!!
        assertTrue(toolsAppend.contains("appended to the tool list (4->7)"))
        assertTrue(toolsAppend.contains("request parameters changed"))
        val stripOnly = cacheMissReason(low("append(+1)+strip", cls = "subagent"))!!
        assertTrue(stripOnly.startsWith("Subagent request:"))
        assertTrue(stripOnly.contains("strip level changed"))
        // Warm compaction keeps its headline and names the underlying diff.
        val warm = cacheMissReason(low("compactionWarm+system[1]", cls = "compaction"))!!
        assertTrue(warm.contains("Warm compaction replayed"))
        assertTrue(warm.contains("system prefix changed at system[1]"))
    }

    @Test fun `main row strip level is its own miss reason`() {
        fun low(diff: String?, downgrade: Int, cls: String? = "main") =
            row(300000, 4084).copy(firstDiff = diff, cacheClass = cls, downgradeLevel = downgrade)
        // Stable prefix plus a recorded downgrade: both truths show.
        val stable = cacheMissReason(low("none", downgrade = 2))!!
        assertTrue(stable.contains("part of the old prefix also missed"))
        assertFalse(stable.contains("uncached share is the new tail"))
        assertTrue(stable.contains("Cache routing key and cache-lifetime (retention) field were stripped"))
        assertTrue(stable.contains("strip level 2"))
        // No diff recorded at all: the strip still explains the miss.
        val unrecorded = cacheMissReason(low(null, downgrade = 1))!!
        assertTrue(unrecorded.contains("cache-lifetime (retention) field was stripped"))
        assertTrue(unrecorded.contains("strip level 1"))
        val level3 = cacheMissReason(low("append(+1)+strip", downgrade = 3))!!
        assertTrue(level3.contains("reasoning summary were stripped"))
        assertFalse(level3.contains("strip level changed"))
        // Legacy null-class rows are main rows; aux rows get no strip
        // sentence beyond their own component phrase.
        assertTrue(cacheMissReason(low(null, downgrade = 2, cls = null))!!
            .contains("were stripped by a recorded provider downgrade"))
        assertFalse(cacheMissReason(low(null, downgrade = 2, cls = "subagent"))!!
            .contains("recorded provider downgrade"))
        // A high hit shows no reason, stripped or not.
        assertNull(cacheMissReason(row(300000, 290000).copy(
            firstDiff = "none", cacheClass = "main", downgradeLevel = 2)))
    }

    @Test fun `explicit free variant rows price at zero in the dashboard path`() {
        val free = row(1_000_000, 800_000, model = "deepseek-v4.1-flash:free")
        val price = cachePricesFor(free)!!
        assertEquals(0.0, price.input, 0.0)
        assertEquals(0.0, totalInputCost(free, price)!!, 0.0)
        assertEquals(0.0, cacheSavings(free, price)!!, 0.0)
        // A saved exact-endpoint price still wins over the free-variant zero.
        val saved = free.copy(inputPrice = 0.05, cacheReadPrice = 0.01, cacheWritePrice = 0.05)
        assertEquals(0.05, cachePricesFor(saved)!!.input, 0.0)
    }

    @Test fun `per request detail shows denominator uncached writes and percent`() {
        val d = cacheRequestDetail(row(201234, 179700, writes = 1000))!!
        assertEquals(201234, d.totalInput)
        assertEquals(21534, d.notCached)
        assertEquals(20534, d.uncached)
        assertEquals(1000, d.cacheWrite)
        assertEquals("89.3%", d.percentLabel)
        assertNull(d.appendedMessages)
        val line = cacheRequestDetailLine(row(201234, 179700, writes = 1000))!!
        assertTrue(line.contains("179,700 of 201,234 input tokens cached (89.3% this request)"))
        assertTrue(line.contains("21,534 not cached: 20,534 uncached, 1,000 cache write"))
        // Cold zero is real and shown, full hit is exactly 100.
        assertEquals("0%", cacheRequestDetail(row(100, 0))!!.percentLabel)
        assertEquals("100%", cacheRequestDetail(row(100, 100))!!.percentLabel)
        assertEquals(0, cacheRequestDetail(row(100, 100))!!.notCached)
    }

    @Test fun `append detail names message count and uncached as proxy not measured batch`() {
        val r = row(200000, 180000).copy(firstDiff = "append(+3)", cacheClass = "main")
        assertEquals(3, cacheRequestDetail(r)!!.appendedMessages)
        val line = cacheRequestDetailLine(r)!!
        assertTrue(line.contains("appended +3 messages"))
        assertTrue(line.contains("appended tokens are not reported separately"))
        assertTrue(line.contains("uncached count is the new-batch proxy"))
        // Composite diffs still find the append count.
        val composite = row(200000, 180000).copy(firstDiff = "firstRequestRestart+append(+2)")
        assertEquals(2, cacheRequestDetail(composite)!!.appendedMessages)
    }

    @Test fun `missing or invalid usage omits detail instead of fake zeros`() {
        assertNull(cacheRequestDetail(row(100, 80, reported = false)))
        assertNull(cacheRequestDetailLine(row(100, 80, reported = false)))
        assertNull(cacheRequestDetail(row(0, 0)))
        assertNull(cacheRequestDetail(row(100, 101)))
        assertNull(cacheRequestDetail(row(100, 80, writes = 30)))
        // Legacy row without diagnostics still gets its numbers.
        val legacy = cacheRequestDetailLine(row(1000, 900))!!
        assertTrue(legacy.contains("900 of 1,000"))
        assertFalse(legacy.contains("appended"))
    }

    @Test fun `last request detail follows headline rows and never reuses stale hit`() {
        val rows = listOf(
            row(1000, 500).copy(cacheClass = "main"),
            row(2000, 1900).copy(cacheClass = "main"),
            row(5000, 0).copy(cacheClass = "compaction"),
        )
        assertEquals("95%", lastCacheRequestDetail(rows)!!.percentLabel)
        val unreportedLast = listOf(row(1000, 900), row(1000, 0, reported = false))
        assertNull(lastCacheRequestDetail(unreportedLast))
        assertNull(lastCacheRequestDetail(emptyList()))
    }

    @Test fun `healthy append stays compact at any percent, problem is event based`() {
        // On device: append +2 at 89.33 percent (large new batch), and
        // append rows at 96.96 / 98.2 percent. None is a problem.
        val lowAppend = row(113186, 101108).copy(firstDiff = "append(+2)", cacheClass = "main")
        val midAppend = row(293584, 284660).copy(firstDiff = "append(+2)", cacheClass = "main")
        val highAppend = row(295346, 290036).copy(firstDiff = "append(+3)", cacheClass = "main")
        val none = row(100000, 50000).copy(firstDiff = "none", cacheClass = "main")
        val tail = row(100000, 50000).copy(firstDiff = "msg[9](USER(tail))", cacheClass = "main")
        val newChat = row(50000, 0).copy(firstDiff = "firstRequestNewChat", cacheClass = "main")
        listOf(lowAppend, midAppend, highAppend, newChat).forEach {
            assertTrue(cacheProblemKinds(it).isEmpty())
        }
        // Stable prefix ("none" or tail-only, no append batch) at 50%:
        // part of the prior prefix missed with no recorded local cause.
        // That is a problem with attribution, not a healthy row.
        assertEquals(listOf("shortfall"), cacheProblemKinds(none))
        assertEquals(listOf("shortfall"), cacheProblemKinds(tail))
        assertTrue(cacheProblemSummary(listOf(none))!!.contains("stable-prefix shortfall"))
        // A low main row with no recorded diff at all is unknown, and an
        // aux row at the same numbers stays expected under its own class.
        assertEquals(listOf("unknown"),
            cacheProblemKinds(row(100000, 50000).copy(cacheClass = "main")))
        assertTrue(cacheProblemKinds(
            row(100000, 50000).copy(cacheClass = "vision")).isEmpty())
        assertNull(cacheProblemSummary(listOf(lowAppend, midAppend, highAppend)))
        // Compact line: numbers only, no proxy explanation paragraph.
        val compact = cacheRequestCompactLine(lowAppend)!!
        assertTrue(compact.contains("101,108 of 113,186 cached (89.33%)"))
        assertTrue(compact.contains("12,078 uncached"))
        assertTrue(compact.contains("appended +2"))
        assertFalse(compact.contains("proxy"))
        assertFalse(compact.contains("not reported separately"))
    }

    @Test fun `healthy runs collapse to one summary line, problems never group`() {
        // On device Requests 75-79: healthy appends at 94.44-97.59
        // percent each rendered a full row. They collapse to one line.
        fun append(input: Long, cached: Long) =
            row(input, cached).copy(firstDiff = "append(+2)", cacheClass = "main")
        // Cached counts rise with the growing prefix; only the percent
        // dips when a large batch appends.
        val healthy = listOf(append(300000, 292770), append(305000, 297000),
            append(310000, 302500), append(320000, 303000), append(325000, 307000))
        val problem = row(300000, 290000).copy(firstDiff = "system", cacheClass = "main")
        val rows = healthy + problem + append(300000, 295000)
        val kinds = cacheProblemKindsByRow(rows)
        val groups = cacheRequestDisplayGroups(rows, kinds)
        assertEquals(listOf(0..4, 5..5, 6..6), groups)
        val label = cacheHealthyGroupLabel(rows, 0..4)
        assertTrue(label.startsWith("Requests 1-5 healthy append"))
        assertTrue(label.contains("94.5-97.6%"))
        assertTrue(label.contains("tap to expand"))
        // A lone healthy request is one compact line too.
        val single = cacheHealthyGroupLabel(rows, 6..6)
        assertTrue(single.startsWith("Request 7 healthy append"))
        assertTrue(single.contains("98.3%"))
        // Auxiliary healthy rows do not merge into a main run, and a
        // non-append healthy run is not labeled append.
        val mixed = listOf(
            append(300000, 290000),
            row(5000, 0).copy(cacheClass = "vision"),
            row(300000, 295000).copy(firstDiff = "none", cacheClass = "main"),
        )
        val mixedGroups = cacheRequestDisplayGroups(mixed, cacheProblemKindsByRow(mixed))
        assertEquals(listOf(0..0, 1..1, 2..2), mixedGroups)
        assertTrue(cacheHealthyGroupLabel(mixed, 1..1).contains("Vision healthy"))
        assertFalse(cacheHealthyGroupLabel(mixed, 2..2).contains("append"))
    }

    @Test fun `warm restart and provider switch collapse, cold low and changed stay problems`() {
        // On device Request 1: first since app restart, 394,484 of
        // 399,008 cached (98.87 percent), appended +4, flagged problem
        // "restart/provider switch" with an idle-eviction explanation
        // even though the prefix stayed warm. Requests 2-4 were healthy
        // appends at 97.7-99.9 percent and collapsed correctly.
        val warmRestart = row(399008, 394484).copy(
            firstDiff = "firstRequestRestart+append(+4)", cacheClass = "main")
        assertTrue(cacheProblemKinds(warmRestart).isEmpty())
        // 97.39% restart append with a cached-token drop versus a
        // larger previous request is healthy, not a problem.
        val healthy9739 = row(100000, 97390).copy(
            firstDiff = "firstRequestRestart+append(+2)", cacheClass = "main")
        assertTrue(cacheProblemKinds(healthy9739,
            previousMainCached = 200000, previousMainInput = 205000).isEmpty())
        val rows = listOf(
            warmRestart,
            row(405000, 396000).copy(firstDiff = "append(+2)", cacheClass = "main"),
            row(410000, 408000).copy(firstDiff = "append(+2)", cacheClass = "main"),
            row(412000, 411500).copy(firstDiff = "append(+1)", cacheClass = "main"),
        )
        assertNull(cacheProblemSummary(rows))
        val kinds = cacheProblemKindsByRow(rows)
        assertTrue(kinds.all { it.isEmpty() })
        // The warm restart groups with the following healthy appends,
        // and the summary percent range includes it.
        assertEquals(listOf(0..3), cacheRequestDisplayGroups(rows, kinds))
        val label = cacheHealthyGroupLabel(rows, 0..3)
        assertTrue(label.startsWith("Requests 1-4 healthy append"))
        assertTrue(label.contains("97.8-99.9%"))
        // Expanded compact row: numbers, append count, after restart,
        // and no eviction explanation anywhere.
        val compact = cacheRequestCompactLine(warmRestart)!!
        assertTrue(compact.contains("394,484 of 399,008 cached (98.87%)"))
        assertTrue(compact.contains("appended +4"))
        assertTrue(compact.contains("after restart"))
        assertFalse(compact.contains("idle eviction"))
        assertNull(cacheMissReason(warmRestart))
        val forced = cacheMissReason(warmRestart, force = true)!!
        assertTrue(forced.contains("since app restart"))
        assertFalse(forced.contains("idle eviction"))
        assertFalse(forced.contains("cold routing"))

        // Warm provider switch is healthy the same way.
        val warmSwitch = row(399008, 394484).copy(
            firstDiff = "firstRequestProviderSwitch+append(+4)", cacheClass = "main")
        assertTrue(cacheProblemKinds(warmSwitch).isEmpty())
        assertTrue(cacheRequestCompactLine(warmSwitch)!!.contains("after provider switch"))
        assertFalse(cacheMissReason(warmSwitch, force = true)!!.contains("cold cache expected"))

        // Cold restart: problem with full detail, never grouped.
        val coldRestart = row(399008, 0).copy(
            firstDiff = "firstRequestRestart+append(+4)", cacheClass = "main")
        assertEquals(listOf("restart", "cold"), cacheProblemKinds(coldRestart))
        assertTrue(cacheMissReason(coldRestart, force = true)!!.contains("whole prefix missed"))
        assertTrue(cacheMissReason(coldRestart, force = true)!!.contains("not proven"))
        assertFalse(cacheMissReason(coldRestart, force = true)!!.contains("uncached share is that new"))
        val coldRows = listOf(coldRestart, rows[1])
        assertEquals(listOf(0..0, 1..1),
            cacheRequestDisplayGroups(coldRows, cacheProblemKindsByRow(coldRows)))
        assertTrue(cacheProblemSummary(coldRows)!!.contains("restart/provider switch"))

        // Low restart and low provider switch keep the restart kind and
        // the eviction or cold wording.
        val lowRestart = row(300000, 4084).copy(
            firstDiff = "firstRequestRestart+append(+2)", cacheClass = "main")
        assertEquals(listOf("restart"), cacheProblemKinds(lowRestart))
        assertTrue(cacheMissReason(lowRestart)!!.contains("are possibilities only"))
        assertTrue(cacheMissReason(lowRestart)!!.contains("identity proof"))
        val lowSwitch = row(300000, 4084).copy(
            firstDiff = "firstRequestProviderSwitch+append(+2)", cacheClass = "main")
        assertEquals(listOf("restart"), cacheProblemKinds(lowSwitch))
        assertTrue(cacheMissReason(lowSwitch)!!.contains("cold cache expected"))

        // Restart with a cached drop beyond the allowance (larger of
        // 2,048 or 1 percent of 394,484) is a problem; tracking the
        // previous warm prefix within the allowance is healthy even
        // when a large appended batch pulls the percent under 90.
        val dropped = row(400000, 300000).copy(
            firstDiff = "firstRequestRestart+append(+2)", cacheClass = "main")
        assertEquals(listOf("restart", "drop"),
            cacheProblemKinds(dropped, previousMainCached = 394484, previousMainInput = 399008))
        val tracking = row(450000, 392000).copy(
            firstDiff = "firstRequestRestart+append(+4)", cacheClass = "main")
        assertTrue(cacheProblemKinds(tracking,
            previousMainCached = 394484, previousMainInput = 399008).isEmpty())
        // Tracking a previous cold row is still low, not warm.
        val trackingCold = row(400000, 10000).copy(
            firstDiff = "firstRequestRestart+append(+2)", cacheClass = "main")
        assertEquals(listOf("restart"), cacheProblemKinds(trackingCold,
            previousMainCached = 10000, previousMainInput = 400000))

        // A system or routing change beside a warm restart or switch
        // stays a problem even at a high hit, with its own kind and
        // full detail, and no false eviction claim.
        val systemChange = row(399008, 394484).copy(
            firstDiff = "firstRequestRestart+system[1]", cacheClass = "main")
        assertEquals(listOf("system"), cacheProblemKinds(systemChange))
        val systemReason = cacheMissReason(systemChange, force = true)!!
        assertTrue(systemReason.contains("system prefix changed at system[1]"))
        assertFalse(systemReason.contains("idle eviction"))
        val routingChange = row(399008, 394484).copy(
            firstDiff = "firstRequestProviderSwitch+key", cacheClass = "main")
        assertEquals(listOf("routing"), cacheProblemKinds(routingChange))
        val paramsChange = row(399008, 394484).copy(
            firstDiff = "firstRequestRestart+params", cacheClass = "main")
        assertEquals(listOf("routing"), cacheProblemKinds(paramsChange))

        // Strip, retry, and eviction beside a warm restart stay
        // problems; a prefix that changed while away, or a restart
        // with no snapshot to prove it unchanged, keeps the restart
        // kind even at a high hit.
        assertEquals(listOf("strip"), cacheProblemKinds(warmRestart.copy(downgradeLevel = 1)))
        assertEquals(listOf("retry"), cacheProblemKinds(warmRestart.copy(attemptKind = "fallback")))
        assertEquals(listOf("eviction"), cacheProblemKinds(row(399008, 394484).copy(
            firstDiff = "firstRequestRestart+imageEvicted", cacheClass = "main")))
        assertEquals(listOf("restart", "system"), cacheProblemKinds(row(399008, 394484).copy(
            firstDiff = "firstRequestPrefixChanged+system[1]", cacheClass = "main")))
        assertEquals(listOf("restart"), cacheProblemKinds(row(399008, 394484).copy(
            firstDiff = "firstRequestNoSnapshot", cacheClass = "main")))
        assertEquals(listOf("unreported"),
            cacheProblemKinds(warmRestart.copy(cacheReported = false)))
    }

    @Test fun `mutation cold compaction strip retry unreported are problems`() {
        fun kinds(diff: String?, cls: String? = "main", cached: Long = 50000,
                  downgrade: Int = 0, attempt: String? = null, reported: Boolean = true) =
            cacheProblemKinds(row(100000, cached, reported = reported).copy(
                firstDiff = diff, cacheClass = cls, downgradeLevel = downgrade, attemptKind = attempt))
        assertEquals(listOf("history"), kinds("msg[509](TOOL)"))
        assertEquals(listOf("history"), kinds("msgCount(521->524)"))
        assertEquals(listOf("system"), kinds("system[1]"))
        assertEquals(listOf("tools"), kinds("toolsAppend(4->7)"))
        assertEquals(listOf("routing"), kinds("key"))
        assertEquals(listOf("routing"), kinds("params"))
        assertEquals(listOf("eviction"), kinds("imageEvicted"))
        assertEquals(listOf("eviction"), kinds("shrink"))
        assertEquals(listOf("compaction"), kinds("compactionWarm", cls = "compaction"))
        assertEquals(listOf("restart"), kinds("firstRequestRestart+append(+2)"))
        assertEquals(listOf("strip"), kinds("append(+1)", downgrade = 2))
        assertEquals(listOf("retry"), kinds("append(+1)", attempt = "fallback"))
        assertEquals(listOf("cold"), kinds("append(+1)", cached = 0))
        assertEquals(listOf("cold"), kinds(null, cached = 0))
        assertEquals(listOf("unreported"), kinds("append(+1)", reported = false))
        // Summary names count and kinds once.
        val rows = listOf(
            row(113186, 101108).copy(firstDiff = "append(+2)", cacheClass = "main"),
            row(100000, 10000).copy(firstDiff = "imageEvicted", cacheClass = "main"),
            row(100000, 0).copy(firstDiff = "append(+1)", cacheClass = "main"),
        )
        val summary = cacheProblemSummary(rows)!!
        assertTrue(summary.contains("2 of 3 requests"))
        assertTrue(summary.contains("eviction/hygiene shrink"))
        assertTrue(summary.contains("cold cache"))
        // Problem rows keep a forced explanation even at a high hit.
        val mutatedHigh = row(100000, 95000).copy(firstDiff = "system", cacheClass = "main")
        assertNull(cacheMissReason(mutatedHigh))
        assertTrue(cacheMissReason(mutatedHigh, force = true)!!.contains("System prefix changed"))
        val coldNoDiff = row(100000, 0).copy(cacheClass = "main")
        assertTrue(cacheMissReason(coldNoDiff, force = true)!!.contains("Cold cache"))
    }

    @Test fun `one cause one problem line routing restart cold dedupe`() {
        // Device row 2026-12-24: first request after update
        // 122->125, append(+4), params=same, routingKey=changed,
        // 0 of 342,201 cached. It headlined "restart/provider
        // switch, params/routing-key change, cold cache" and the
        // routing sentence printed twice. One cause, one line.
        val identity = "system=same;tools=same;history=append(+4);tail=changed;" +
            "images=same;params=same;routingKey=changed;strip=same;wire=same;" +
            "endpoint=same;model=same;headers=same;safety=same;" +
            "divergenceClass=routingChanged;idleMin=339;appVersionChanged=1;appVersion=122->125;" +
            "processAgeMin=0;requestClass=main"
        val device = row(342201, 0, model = "muse-ember-1.1").copy(
            firstDiff = "firstRequestRestart+append(+4)+key",
            cacheClass = "main", cacheIdentity = identity)
        // Upgrade+idle supersedes routing as the single kind.
        assertEquals(listOf("upgradeReturn"), cacheProblemKinds(device))
        val reason = cacheMissReason(device, force = true)!!
        assertTrue(reason, reason.contains("Cold after update (122->125)"))
        assertFalse(reason, reason.contains("key identity, or strip level"))
        val text = problemCacheCopyText(listOf(device))!!
        assertTrue(text, text.contains(
            "Problems: cold after update + long idle (expected once)"))
        assertFalse(text, text.contains("restart/provider switch,"))
        assertFalse(text, text.contains(", cold cache"))
        // Params and key together: one routing kind, params phrase
        // no longer names routing/retention as its own examples.
        val both = row(342201, 0).copy(
            firstDiff = "append(+4)+params+key", cacheClass = "main",
            cacheIdentity = identity.replace(
                "params=same", "params=changed"))
        assertEquals(listOf("upgradeReturn"), cacheProblemKinds(both))
        val bothReason = cacheMissReason(both, force = true)!!
        assertTrue(bothReason, bothReason.contains("Cold after update"))
        // A recorded system cause beside restart+cold is likewise
        // the single problem line; restart+cold alone stay both.
        val systemCold = row(342201, 0).copy(
            firstDiff = "firstRequestRestart+append(+4)+system[0]",
            cacheClass = "main")
        assertEquals(listOf("system"), cacheProblemKinds(systemCold))
        val restartCold = row(342201, 0).copy(
            firstDiff = "firstRequestRestart+append(+4)", cacheClass = "main")
        assertEquals(listOf("restart", "cold"), cacheProblemKinds(restartCold))
        // Params divergence sentence dedupes against its component.
        val paramsOnly = row(342201, 1000).copy(
            firstDiff = "append(+4)+params", cacheClass = "main",
            cacheIdentity = "system=same;tools=same;history=append(+4);" +
                "params=changed;routingKey=same;divergenceClass=paramsChanged")
        val paramsReason = cacheMissReason(paramsOnly, force = true)!!
        assertEquals(paramsReason, 1,
            paramsReason.lowercase().split("request parameters changed").size - 1)
        assertFalse(paramsReason,
            paramsReason.contains("parameters or headers changed"))
    }

    @Test fun `simultaneous system tools history routing is one adoption event`() {
        // Device row 2026-12-24: 0 of 586,182 cached, system[0] +
        // systemCount(5->6) + tools[10] + msg[399](TOOL) + key after
        // restart. It headlined six labels (restart, system, tools,
        // history, routing, cold) for one frozen-snapshot adoption.
        val device = row(586182, 0, model = "muse-ember-1.1").copy(
            firstDiff = "firstRequestRestart+system[0]+systemCount(5->6)" +
                "+tools[10]+msg[399](TOOL)+key",
            cacheClass = "main",
            cacheIdentity = "system=changed;tools=changed;" +
                "history=changed;params=same;routingKey=changed;" +
                "divergenceClass=systemChanged;requestClass=main")
        assertEquals(listOf("adoption"), cacheProblemKinds(device))
        val text = problemCacheCopyText(listOf(device))!!
        assertTrue(text, text.contains(
            "Problems: prefix adoption (system+tools+history+routing)"))
        assertFalse(text, text.contains("restart/provider switch"))
        assertFalse(text, text.contains(", cold cache"))
        // Provider-switch label beside it is the same event too.
        val switched = device.copy(
            firstDiff = "firstRequestProviderSwitch+system[0]" +
                "+tools[10]+msg[399](TOOL)+params")
        assertEquals(listOf("adoption"), cacheProblemKinds(switched))
        // Independent kinds keep their own labels beside adoption.
        val stripped = device.copy(downgradeLevel = 1)
        assertEquals(listOf("adoption", "strip"), cacheProblemKinds(stripped))
        // Partial combinations stay itemized: three of four can be
        // genuinely separate changes.
        val partial = device.copy(
            firstDiff = "system[0]+tools[10]+msg[399](TOOL)")
        assertEquals(
            listOf("system", "tools", "history"), cacheProblemKinds(partial))
    }

    @Test fun `every cache explanation ends with a period`() {
        // On device a problem explanation ended "...rounding at the
        // tail" with no period. Every explanation sentence in the
        // panel carries its terminal period, exactly once.
        val diffs = listOf(
            "none", "append", "append(+3)", "msg[9](USER(tail))", "system", "system[1]",
            "systemCount(2->3)", "tools", "tools[2]", "toolsAppend", "toolsAppend(4->7)",
            "compaction", "shrink", "imageEvicted", "msgCount", "msgCount(521->524)",
            "msg[509](TOOL)", "params", "key", "strip", "firstRequestNewChat",
            "firstRequestRestart", "firstRequestRestart+append(+4)",
            "firstRequestProviderSwitch", "firstRequestPrefixChanged",
            "firstRequestPrefixChanged+system[1]", "firstRequestNoSnapshot",
            "firstRequest", "system[1]+tools[2]+msg[3](USER)+key",
        )
        diffs.forEach { diff ->
            val low = row(300000, 4084).copy(firstDiff = diff, cacheClass = "main")
            val reason = cacheMissReason(low, force = true)!!
            assertTrue("$diff: $reason", reason.endsWith("."))
            assertFalse("$diff: $reason", reason.endsWith(".."))
            val high = row(399008, 394484).copy(firstDiff = diff, cacheClass = "main")
            val highReason = cacheMissReason(high, force = true)!!
            assertTrue("$diff high: $highReason", highReason.endsWith("."))
            assertFalse("$diff high: $highReason", highReason.endsWith(".."))
        }
        // Strip sentence, auxiliary classes, keepalive, and compaction
        // warm and cold explanations too.
        val cases = listOf(
            row(300000, 4084).copy(firstDiff = "none", cacheClass = "main", downgradeLevel = 2),
            row(300000, 4084).copy(firstDiff = null, cacheClass = "main", downgradeLevel = 1),
            row(300000, 0).copy(cacheClass = "main"),
            row(5000, 0).copy(cacheClass = "vision"),
            row(5000, 10).copy(cacheClass = "subagent", firstDiff = "system"),
            row(300000, 4084).copy(firstDiff = "none", cacheClass = "keepalive"),
            row(350000, 19060).copy(cacheClass = "compaction", firstDiff = "compactionWarm"),
            row(350000, 0).copy(cacheClass = "compaction", firstDiff = "compactionWarmNoSnapshot"),
            row(5000, 0).copy(cacheClass = "compaction", firstDiff = "compactionColdDifferentModel"),
            row(5000, 0).copy(cacheClass = "compaction"),
            row(350000, 19060).copy(
                cacheClass = "compaction", firstDiff = "compactionWarm+system[1]"),
        )
        cases.forEach { case ->
            val reason = cacheMissReason(case, force = true)!!
            assertTrue(reason, reason.endsWith("."))
            assertFalse(reason, reason.endsWith(".."))
        }
        // The problem summary sentence too. Healthy compact and group
        // lines are number summaries, not sentences, and stay as they are.
        val summary = cacheProblemSummary(listOf(
            row(100000, 10000).copy(firstDiff = "imageEvicted", cacheClass = "main")))!!
        assertTrue(summary.endsWith("."))
        assertEquals("Already done.", cacheExplanationWithPeriod("Already done."))
        assertEquals("No period yet.", cacheExplanationWithPeriod("No period yet"))
    }

    @Test fun `cached drop beyond rounding allowance is a problem, within is not`() {
        val prev = 200000L
        fun appendRow(cached: Long) =
            row(300000, cached).copy(firstDiff = "append(+2)", cacheClass = "main")
        // Allowance is max(2048, 1 percent of 200000) = 2048.
        assertTrue(cacheProblemKinds(appendRow(prev - 2048), prev).isEmpty())
        assertEquals(listOf("drop"), cacheProblemKinds(appendRow(prev - 2049), prev))
        assertTrue(cacheProblemKinds(appendRow(prev + 5000), prev).isEmpty())
        // By-row tracking follows main rows and skips aux for the baseline.
        val rows = listOf(
            row(210000, 200000).copy(firstDiff = "append(+1)", cacheClass = "main"),
            row(5000, 0).copy(cacheClass = "vision"),
            row(300000, 150000).copy(firstDiff = "append(+2)", cacheClass = "main"),
        )
        val byRow = cacheProblemKindsByRow(rows)
        assertTrue(byRow[0].isEmpty())
        assertTrue(byRow[1].isEmpty())
        assertEquals(listOf("drop"), byRow[2])
    }

    @Test fun `copy problem cache text includes problems only in order with full detail`() {
        val rows = listOf(
            row(641721, 3316, model = "muse-ember-1.1").copy(
                firstDiff = "compactionWarmPrefixChanged+key", cacheClass = "compaction"),
            row(317043, 13044, model = "muse-ember-1.1").copy(
                firstDiff = "firstRequestRestart+system[0]+msg[0](SYSTEM)+key",
                cacheClass = "main"),
            row(330000, 320000, model = "muse-ember-1.1").copy(
                firstDiff = "append(+2)", cacheClass = "main"),
            row(344350, 78580, model = "muse-ember-1.1").copy(
                firstDiff = "imageEvict(count,50,51,25,30600000,15000000,26,103,0)" +
                    "+msg[103](TOOL)+msgCount(283->285)",
                cacheClass = "main"),
        )
        val text = problemCacheCopyText(rows, costLabel = "est. $0.0501",
            savingsLabel = "est. $1.1529")!!
        assertTrue(text.startsWith("AH2 problem cache requests"))
        assertTrue(text.contains("problems on 3 of 4 requests"))
        assertTrue(text.contains("Model: muse-ember-1.1"))
        assertTrue(text.contains("Input cost this turn: est. $0.0501"))
        assertTrue(text.contains("Cache savings this turn: est. $1.1529"))
        assertTrue(text.indexOf("Request 1 · Compaction") <
            text.indexOf("Request 2"))
        assertTrue(text.indexOf("Request 2") < text.indexOf("Request 4"))
        assertFalse(text.contains("Request 3"))
        assertFalse(text.contains("healthy append"))
        assertTrue(text.contains("3,316 of 641,721 input tokens cached (0.52% this request)"))
        assertTrue(text.contains("638,405 not cached: 638,405 uncached, 0 cache write"))
        assertTrue(text.contains("13,044 of 317,043 input tokens cached (4.11% this request)"))
        assertTrue(text.contains("78,580 of 344,350 input tokens cached (22.82% this request)"))
        assertTrue(text.contains("Problems: compaction"))
        assertTrue(text.contains("eviction/hygiene shrink"))
        assertTrue(text.contains("cache routing key changed"))
        assertTrue(text.contains("history changed at msg[103](TOOL)"))
        assertTrue(text.contains("provider image-count cap 50 forced eviction"))
        assertTrue(text.contains("present images 51->25"))
        assertTrue(text.contains("present image chars 30,600,000->15,000,000"))
        assertTrue(text.contains("evicted 26, boundary msg[103]"))
        assertTrue(text.contains("No compaction fold absorbed it"))
    }

    @Test fun `restart cold append copy carries identity idle and keepalive proof`() {
        // Dec 22, 2026 device evidence: 0 of 489,137 cached after restart,
        // append +5. The old text falsely called the uncached share the
        // new batch plus rounding.
        val identity = "system=same;tools=same;history=append(+5);tail=same;" +
            "images=same;params=same;routingKey=same;strip=same;wire=same;" +
            "endpoint=same;model=same;headers=same;keyIdentity=same;" +
            "retention=sent;idleMin=37;lastMainAgeMin=37;processAgeMin=2;" +
            "appVersion=105->106;keepaliveState=scheduled;keepalivePings=4;" +
            "keepaliveLastAgeMin=7;keepaliveLastHit=100.0;" +
            "keepaliveLastCost=0.0011;keepaliveNextMin=3;keepaliveStop=none;" +
            "keepaliveChats=2"
        val cold = row(489137, 0, model = "muse-ember-1.1").copy(
            firstDiff = "firstRequestRestart+append(+5)", cacheClass = "main",
            cacheIdentity = identity)
        val healthy = row(500000, 495000, model = "muse-ember-1.1").copy(
            firstDiff = "append(+2)", cacheClass = "main")
        val text = problemCacheCopyText(listOf(cold, healthy),
            costLabel = "est. $0.0391", savingsLabel = "est. $0.0654")!!
        assertTrue(text.contains("problems on 1 of 2 requests"))
        assertTrue(text.contains("0 of 489,137 input tokens cached (0% this request)"))
        assertTrue(text.contains("489,137 not cached: 489,137 uncached, 0 cache write"))
        assertTrue(text.contains("appended +5 messages; whole prefix missed"))
        assertTrue(text.contains("0 cached cannot be explained by the new batch"))
        assertFalse(text.contains("uncached count is the new-batch proxy"))
        assertFalse(text.contains("uncached share is that new output"))
        assertTrue(text.contains("Identity: $identity."))
        assertTrue(text.contains("idleMin=37"))
        assertTrue(text.contains("keepaliveState=scheduled"))
        assertTrue(text.contains("keepaliveLastHit=100.0"))
        assertTrue(text.contains("keepaliveChats=2"))
        assertFalse(text.contains("Request 2"))
    }

    @Test fun `share export payload is byte identical to copy payload`() {
        // One tap Share must send exactly what Copy puts on the
        // clipboard: same header, headline, cost/savings, problem
        // rows only, healthy rows omitted.
        val cold = row(342201, 0, model = "muse-ember-1.1").copy(
            firstDiff = "firstRequestRestart+append(+4)+key",
            cacheClass = "main")
        val healthy = row(350000, 345000).copy(
            firstDiff = "append(+1)", cacheClass = "main")
        val rows = listOf(cold, healthy)
        val copy = problemCacheCopyText(rows, costLabel = "est. $0.0299",
            savingsLabel = "est. $0.1404")
        val share = problemCacheExportText(rows, costLabel = "est. $0.0299",
            savingsLabel = "est. $0.1404")
        assertEquals(copy, share)
        assertTrue(share!!.startsWith("AH2 problem cache requests"))
        assertTrue(share.contains("problems on 1 of 2 requests"))
        assertFalse(share.contains("Request 2"))
        // Healthy-only and empty exports stay null so both the
        // Copy and Share actions remain disabled.
        assertNull(problemCacheExportText(listOf(healthy)))
        assertNull(problemCacheExportText(emptyList()))
    }

    @Test fun `export carries pending schemas scope note and recorded facts`() {
        // Panel facts the export used to drop: schemas held for the
        // next fold, the headline-scope note beside aux rows, and
        // each problem row's recorded class/protocol/attempt/
        // downgrade/output plus exact firstDiff components.
        val identity = "system=same;tools=same;toolSchemaPendingFold=2;" +
            "toolSchemaPendingFoldNames=file_read,shell_run"
        val cold = row(342201, 0, model = "muse-ember-1.1").copy(
            firstDiff = "firstRequestRestart+append(+4)+key",
            cacheClass = "main", protocol = "OPENAI_RESPONSES",
            attemptKind = "retry", downgradeLevel = 2,
            cacheIdentity = identity)
        val aux = row(5000, 0, model = "vision-model").copy(cacheClass = "vision")
        val text = problemCacheExportText(listOf(cold, aux))!!
        assertTrue(text.contains(
            "Pending tool schemas: 2 frozen out of this chat; new chats use current schemas " +
                "(file_read, shell_run)"))
        assertTrue(text.contains("Headline rate and cost cover main requests only"))
        assertTrue(text.contains("Diagnostics only"))
        assertTrue(text.contains("Recorded: class main"))
        assertTrue(text.contains("protocol OPENAI_RESPONSES"))
        assertTrue(text.contains("attempt retry"))
        assertTrue(text.contains("downgrade level 2"))
        assertTrue(text.contains("output 50 tokens"))
        assertTrue(text.contains(
            "firstDiff firstRequestRestart+append(+4)+key"))
        // Healthy aux row omitted, and its model must not headline
        // an export it is not part of.
        assertFalse(text.contains("Request 2"))
        assertFalse(text.contains("vision-model"))
        assertTrue(text.contains("Model: muse-ember-1.1"))
    }

    @Test fun `pending schemas nine count eight legacy names reads plus one more`() {
        // Exact device shape: count 9 over eight recorded names
        // (bg_list, file_history, file_info, file_restore,
        // intent_handlers, remember, shell, shell_background), from
        // the old 8-name recording cap. The export must account for
        // the ninth schema explicitly instead of listing eight names
        // under a count of nine with no explanation.
        val eight = listOf(
            "bg_list", "file_history", "file_info", "file_restore",
            "intent_handlers", "remember", "shell", "shell_background")
        val legacy = row(342201, 0, model = "muse-ember-1.1").copy(
            firstDiff = "firstRequestRestart+append(+4)+key",
            cacheClass = "main",
            cacheIdentity = "system=same;tools=same;" +
                "toolSchemaFrozenPending=9;toolSchemaFrozenPendingNames=" +
                eight.joinToString(","))
        val pending = pendingToolSchemaFold(listOf(legacy))!!
        assertEquals(9, pending.count)
        assertEquals(eight, pending.names)
        assertEquals(1, pending.moreCount)
        assertEquals(eight.joinToString(", ") + ", +1 more", pending.namesLabel())
        val text = problemCacheExportText(listOf(legacy))!!
        assertTrue(text, text.contains(
            "Pending tool schemas: 9 frozen out of this chat; " +
                "new chats use current schemas (" +
                eight.joinToString(", ") + ", +1 more)"))

        // New rows record all nine full names: no remainder, and the
        // count equals the names shown exactly.
        val nine = eight + "todo_write"
        val current = legacy.copy(
            cacheIdentity = "system=same;tools=same;" +
                CacheDiagnostics.pendingToolSchemaDetail(nine))
        val currentPending = pendingToolSchemaFold(listOf(current))!!
        assertEquals(9, currentPending.count)
        assertEquals(nine, currentPending.names)
        assertEquals(0, currentPending.moreCount)
        val currentText = problemCacheExportText(listOf(current))!!
        assertTrue(currentText, currentText.contains(
            "Pending tool schemas: 9 frozen out of this chat; " +
                "new chats use current schemas (" +
                nine.joinToString(", ") + ")"))
        assertFalse(currentText, currentText.contains("+1 more"))

        // Duplicated recorded names never inflate the shown list,
        // and a count below the names shown never headlines fewer
        // schemas than it lists.
        val duplicated = legacy.copy(
            cacheIdentity = "toolSchemaFrozenPending=2;" +
                "toolSchemaFrozenPendingNames=shell,shell,shell_background")
        val dupPending = pendingToolSchemaFold(listOf(duplicated))!!
        assertEquals(2, dupPending.count)
        assertEquals(listOf("shell", "shell_background"), dupPending.names)
        assertEquals("shell, shell_background", dupPending.namesLabel())
    }

    @Test fun `export redacts free text from legacy rows at the boundary`() {
        // Identity/firstDiff are sanitized at insert, but a legacy or
        // hand-edited row must not smuggle prompt text, a URL, or a
        // key into a clipboard/share export. Allowlisted fields and
        // the problem classification survive.
        val poisoned = row(300000, 0,
            model = "muse-ember-1.1 https://evil.example/v1?key=sk-secret").copy(
            firstDiff = "key+promptTextSecretFragment",
            cacheClass = "main;dropEverything",
            protocol = "https://evil.example",
            attemptKind = "retry;sk-secret",
            cacheIdentity = "system=same;routingKey=changed;" +
                "apiKey=sk-secret;note=my private prompt text;" +
                "endpoint=https://evil.example")
        val text = problemCacheExportText(listOf(poisoned))!!
        assertFalse(text.contains("sk-secret"))
        assertFalse(text.contains("evil.example"))
        assertFalse(text.contains("private prompt"))
        assertFalse(text.contains("promptTextSecretFragment"))
        assertFalse(text.contains("dropEverything"))
        assertTrue(text.contains("Model: muse-ember-1.1"))
        assertTrue(text.contains("Identity: system=same;routingKey=changed."))
        assertTrue(text.contains("firstDiff key"))
        assertTrue(text.contains("Problems:"))
        // Model bounded to one capped line, never a raw paste. A
        // single over-long token is key-like and dropped whole,
        // never truncated into a partial secret; the 80-char cap
        // bounds the surviving tokens together.
        assertEquals("", exportModelName("x".repeat(200)))
        assertEquals(80, exportModelName(
            "a".repeat(40) + " " + "b".repeat(40) + " " + "c".repeat(40)).length)
        assertEquals("a b", exportModelName("a\u0007  b"))
        assertEquals("a b", exportModelName("a\nb"))
    }

    @Test fun `copy problem cache text is null when no problems`() {
        val rows = listOf(
            row(100000, 99000).copy(firstDiff = "append(+1)", cacheClass = "main"),
            row(110000, 108000).copy(firstDiff = "append(+2)", cacheClass = "main"),
        )
        assertNull(problemCacheCopyText(rows))
        assertNull(problemCacheCopyText(emptyList()))
    }

    @Test fun `expected compaction is not a problem and warm miss still is`() {
        // On device a 98.57 percent compaction row read like a failure.
        val warmHit = row(350000, 344995).copy(
            cacheClass = "compaction", firstDiff = "compactionWarm")
        assertTrue(cacheProblemKinds(warmHit).isEmpty())
        val warmReason = cacheMissReason(warmHit, force = true)!!
        assertTrue(warmReason, warmReason.contains("98.57%"))
        assertTrue(warmReason, warmReason.contains("expected warm result"))
        assertFalse(warmReason, warmReason.contains("eviction"))
        // Legacy unlabeled compaction at a high hit is not a problem either.
        assertTrue(cacheProblemKinds(row(350000, 344995).copy(
            cacheClass = "compaction")).isEmpty())
        // By-design cold summaries are expected, even at zero cached.
        for (label in listOf("compactionColdDifferentModel", "compactionColdNoPrefix",
            "compactionColdTooLarge", "compactionColdCompression")) {
            assertTrue(label, cacheProblemKinds(row(5000, 0).copy(
                cacheClass = "compaction", firstDiff = label)).isEmpty())
        }
        assertTrue(cacheMissReason(row(5000, 0).copy(
            cacheClass = "compaction", firstDiff = "compactionColdDifferentModel"))!!
            .contains("Expected cold compaction"))
        // Warm replay that misses, and warm-failed fallback, stay problems.
        assertEquals(listOf("compaction"), cacheProblemKinds(row(350000, 19060).copy(
            cacheClass = "compaction", firstDiff = "compactionWarm")))
        assertEquals(listOf("compaction"), cacheProblemKinds(row(5000, 0).copy(
            cacheClass = "compaction", firstDiff = "compactionColdWarmFailed")))
        // Zero cached on a problem compaction row is the same miss the
        // compaction kind already names, not a second cold problem;
        // legacy unlabeled compaction at zero is likewise one kind.
        assertEquals(listOf("compaction"), cacheProblemKinds(row(5000, 0).copy(
            cacheClass = "compaction")))
        // A problem component beside expected compaction still counts.
        assertEquals(listOf("system"), cacheProblemKinds(row(350000, 344995).copy(
            cacheClass = "compaction", firstDiff = "compactionWarm+system[1]")))
        // First main request after the fold: expected cold rebuild, no
        // compaction/cold/drop problem even against a huge warm prefix.
        // The fold-shaped history change beside it (summary head +
        // shrinking count) is the fold itself, not a second problem:
        // counting it made the headline flag an expected rebuild.
        val postFold = row(360000, 13536).copy(
            cacheClass = "main", firstDiff = "compaction+msg[0](SYSTEM)+msgCount(297->12)")
        assertTrue(cacheProblemKinds(postFold, previousMainCached = 353000).isEmpty())
        // A non-fold-shaped change beside a fold still flags: a user
        // message rewrite or a growing count is not explained by it.
        assertEquals(listOf("history"), cacheProblemKinds(row(360000, 13536).copy(
            cacheClass = "main", firstDiff = "compaction+msg[3](USER)")))
        assertEquals(listOf("history"), cacheProblemKinds(row(360000, 13536).copy(
            cacheClass = "main", firstDiff = "compaction+msgCount(12->297)")))
        // A history edit with no fold recorded always flags, including
        // a history system message.
        assertEquals(listOf("history"), cacheProblemKinds(row(360000, 13536).copy(
            cacheClass = "main", firstDiff = "msg[0](SYSTEM)+msgCount(694->297)")))
        val postFoldOnly = row(360000, 0).copy(cacheClass = "main", firstDiff = "compaction")
        assertTrue(cacheProblemKinds(postFoldOnly, previousMainCached = 353000).isEmpty())
        assertTrue(cacheMissReason(postFoldOnly, force = true)!!
            .contains("expected cold rebuild"))
    }

    @Test fun `tail adjacent tool change at high hit is not a headline problem`() {
        // Device row Dec 23: 371,060 of 384,386 cached (96.53%),
        // history changed at msg[312](TOOL), count 319->322. The
        // divergence is 7 messages from the previous tail beside
        // append growth; 13,326 uncached is that suffix plus the
        // appended batch, not a deep prefix rewrite.
        val device = row(384386, 371060).copy(
            cacheClass = "main", firstDiff = "msg[312](TOOL)+msgCount(319->322)")
        assertTrue(cacheProblemKinds(device).isEmpty())
        assertNull(problemCacheCopyText(listOf(device)))
        val reason = cacheMissReason(device, force = true)!!
        assertTrue(reason, reason.contains("msg[312](TOOL), 7 messages from the previous tail (319->322)"))
        assertTrue(reason, reason.contains("13,326 uncached is that suffix plus the appended batch"))
        assertFalse(reason, reason.contains("History message count changed"))
        // Deep but bounded high-hit append (95.87% device shape)
        // is healthy; shrinking count and low hit still flag.
        assertTrue(cacheProblemKinds(row(384386, 371060).copy(
            cacheClass = "main", firstDiff = "msg[100](TOOL)+msgCount(319->322)")).isEmpty())
        assertEquals(listOf("history"), cacheProblemKinds(row(384386, 371060).copy(
            cacheClass = "main", firstDiff = "msg[312](TOOL)+msgCount(322->319)")))
        assertEquals(listOf("history"), cacheProblemKinds(row(384386, 100000).copy(
            cacheClass = "main", firstDiff = "msg[312](TOOL)+msgCount(319->322)")))
        // A real problem beside the tail-adjacent change still counts.
        assertEquals(listOf("system"), cacheProblemKinds(row(384386, 371060).copy(
            cacheClass = "main",
            firstDiff = "system[1]+msg[312](TOOL)+msgCount(319->322)")))

        // Device row Dec 23 (restart): 431,220 of 437,348 cached
        // (98.6%), first request since restart, history changed at
        // msg[341](TOOL), count 350->354, 6,128 uncached (1.4%).
        // Distance 9 is one past the old last-8 window, and the
        // prefix-changed restart label headlined restart/provider
        // switch even though the restart plainly did not cold-miss.
        // The bound is the re-billed share: wide tail at 95%+ hit
        // with uncached at most 2% of input is tail mechanics, and
        // the warm restart beside it is not a problem.
        val restartDevice = row(437348, 431220).copy(
            cacheClass = "main",
            firstDiff = "firstRequestPrefixChanged+msg[341](TOOL)+msgCount(350->354)")
        assertTrue(cacheProblemKinds(restartDevice).isEmpty())
        assertNull(problemCacheCopyText(listOf(restartDevice)))
        val restartReason = cacheMissReason(restartDevice, force = true)!!
        assertTrue(restartReason, restartReason.contains("cached prefix survived the restart"))
        assertTrue(restartReason, restartReason.contains(
            "msg[341](TOOL), 9 messages from the previous tail (350->354)"))
        assertTrue(restartReason, restartReason.contains("6,128 uncached"))
        // Bounded append within 32 messages at 90%+ is healthy even
        // beside the restart label. A deep change beside the restart
        // label keeps both kinds.
        assertTrue(cacheProblemKinds(row(437348, 420000).copy(
            cacheClass = "main",
            firstDiff = "firstRequestPrefixChanged+msg[341](TOOL)+msgCount(350->354)")).isEmpty())
        assertTrue(cacheProblemKinds(row(437348, 410000).copy(
            cacheClass = "main", firstDiff = "msg[341](TOOL)+msgCount(350->354)")).isEmpty())
        assertTrue(cacheProblemKinds(row(437348, 420000).copy(
            cacheClass = "main",
            firstDiff = "firstRequestPrefixChanged+msg[100](TOOL)+msgCount(350->354)")).isEmpty())
        // A real problem beside the warm tail restart still counts.
        assertEquals(listOf("system"), cacheProblemKinds(row(437348, 431220).copy(
            cacheClass = "main",
            firstDiff = "firstRequestPrefixChanged+system[1]+msg[341](TOOL)+msgCount(350->354)")))

        // Device row Dec 24 (4.1-95): 324,340 of 334,528 cached
        // (96.95%), firstDiff firstRequestPrefixChanged+
        // msg[141](TOOL)+msgCount(166->169). Distance 25 is past
        // the strict tail bound (16) but inside the healthy-append
        // bound (32) the history kind already used, so only the
        // restart label fired. Exact regression: no problem kinds,
        // no problem copy, forced detail says prefix survived.
        val exact9695 = row(334528, 324340).copy(
            cacheClass = "main",
            firstDiff = "firstRequestPrefixChanged+msg[141](TOOL)+msgCount(166->169)")
        assertTrue(cacheProblemKinds(exact9695).isEmpty())
        assertNull(problemCacheCopyText(listOf(exact9695)))
        val exactReason = cacheMissReason(exact9695, force = true)!!
        assertTrue(exactReason, exactReason.contains("cached prefix survived the restart"))
        assertTrue(exactReason, exactReason.contains(
            "msg[141](TOOL), 25 messages from the previous tail (166->169)"))
        assertTrue(exactReason, exactReason.contains("10,188 uncached"))
        assertFalse(exactReason, exactReason.contains("History message count changed"))

        // Device row Dec 24: 98.79% restart append still labeled
        // problem. At 98%+ with at most 2% uncached the re-bill is
        // bounded at any recorded distance, so this exact-percent
        // shape is healthy even far from the tail.
        val exact9879 = row(100000, 98790).copy(
            cacheClass = "main",
            firstDiff = "firstRequestPrefixChanged+msg[100](TOOL)+msgCount(350->354)")
        assertTrue(cacheProblemKinds(exact9879).isEmpty())
        assertNull(problemCacheCopyText(listOf(exact9879)))

        // Negative controls for the exact 96.95% shape: low hit,
        // shrinking count, and a system change beside it still flag.
        assertEquals(listOf("restart", "history"), cacheProblemKinds(row(334528, 250000).copy(
            cacheClass = "main",
            firstDiff = "firstRequestPrefixChanged+msg[141](TOOL)+msgCount(166->169)")))
        assertEquals(listOf("restart", "history"), cacheProblemKinds(row(334528, 324340).copy(
            cacheClass = "main",
            firstDiff = "firstRequestPrefixChanged+msg[141](TOOL)+msgCount(169->166)")))
        assertTrue(cacheProblemKinds(row(334528, 324340).copy(
            cacheClass = "main",
            firstDiff = "firstRequestPrefixChanged+system[1]+msg[141](TOOL)+msgCount(166->169)"))
            .contains("system"))
    }

    @Test fun `exact healthy append shapes omitted and real compaction problems flag`() {
        // 95.87% history append, msg[25] of 75->78 (distance 50):
        // bounded 4.13% re-bill beside append growth is healthy,
        // omitted from problem copy, and its forced detail must
        // not call distance 50 tail-adjacent.
        val exact9587 = row(100000, 95870).copy(
            cacheClass = "main", firstDiff = "msg[25](TOOL)+msgCount(75->78)")
        assertTrue(cacheProblemKinds(exact9587).isEmpty())
        assertNull(problemCacheCopyText(listOf(exact9587)))
        assertNull(cacheProblemSummary(listOf(exact9587)))
        val exact9587Reason = cacheMissReason(exact9587, force = true)!!
        assertTrue(exact9587Reason, exact9587Reason.contains(
            "msg[25](TOOL), 50 messages from the previous tail (75->78)"))
        assertTrue(exact9587Reason, exact9587Reason.contains(
            "bounded append-growth history finalization"))
        assertTrue(exact9587Reason, exact9587Reason.contains("4,130 uncached"))
        assertFalse(exact9587Reason, exact9587Reason.contains("tail-adjacent"))
        assertFalse(exact9587Reason,
            exact9587Reason.contains("History message count changed"))
        // Same exact shape behind the restart wrapper stays healthy.
        assertTrue(cacheProblemKinds(exact9587.copy(
            firstDiff = "firstRequestPrefixChanged+msg[25](TOOL)+msgCount(75->78)"))
            .isEmpty())
        // 98.79% restart append at an early index: the 1.21%
        // re-bill share is the bound at any index, so the early
        // index floor must not resurrect restart or history.
        val exact9879Early = row(100000, 98790).copy(
            cacheClass = "main",
            firstDiff = "firstRequestPrefixChanged+msg[5](TOOL)+msgCount(75->78)")
        assertTrue(cacheProblemKinds(exact9879Early).isEmpty())
        assertNull(problemCacheCopyText(listOf(exact9879Early)))
        // Negative controls: early index at 95.87%, the exact
        // msg[25] shape at a low hit, shrinking count, and
        // system/tools divergence beside it still flag.
        assertEquals(listOf("history"), cacheProblemKinds(row(100000, 95870).copy(
            cacheClass = "main", firstDiff = "msg[5](TOOL)+msgCount(75->78)")))
        assertEquals(listOf("history"), cacheProblemKinds(row(100000, 50000).copy(
            cacheClass = "main", firstDiff = "msg[25](TOOL)+msgCount(75->78)")))
        assertEquals(listOf("history"), cacheProblemKinds(row(100000, 95870).copy(
            cacheClass = "main", firstDiff = "msg[25](TOOL)+msgCount(78->75)")))
        assertTrue(cacheProblemKinds(row(100000, 95870).copy(
            cacheClass = "main",
            firstDiff = "system[1]+msg[25](TOOL)+msgCount(75->78)"))
            .contains("system"))
        assertTrue(cacheProblemKinds(row(100000, 95870).copy(
            cacheClass = "main",
            firstDiff = "tools[2]+msg[25](TOOL)+msgCount(75->78)"))
            .contains("tools"))

        // Real compaction problems still flag. 34.23% warm
        // compaction beside shrink: compaction plus eviction,
        // named in problem copy, exact-prefix head-only wording.
        val shrink3423 = row(100000, 34230).copy(
            cacheClass = "compaction", firstDiff = "compactionWarm+shrink")
        assertEquals(listOf("compaction", "eviction"),
            cacheProblemKinds(shrink3423))
        val shrinkText = problemCacheCopyText(listOf(shrink3423))!!
        assertTrue(shrinkText, shrinkText.contains("34.23%"))
        assertTrue(shrinkText, shrinkText.contains("compaction, eviction/hygiene shrink"))
        val shrinkReason = cacheMissReason(shrink3423, force = true)!!
        assertTrue(shrinkReason, shrinkReason.contains("only the shared head"))
        assertTrue(shrinkReason, shrinkReason.contains("shrunk"))
        // Post-fold main row beside shrink is not swallowed by
        // the expected-rebuild exemption either.
        assertEquals(listOf("eviction"), cacheProblemKinds(row(100000, 34230).copy(
            cacheClass = "main", firstDiff = "compaction+shrink")))

        // 4% compaction on an 814k prefix, warm exact replay:
        // compaction kind, problem copy carries it.
        val compaction814k = row(814000, 32560).copy(
            cacheClass = "compaction", firstDiff = "compactionWarm")
        assertEquals(listOf("compaction"), cacheProblemKinds(compaction814k))
        val compaction814kText = problemCacheCopyText(listOf(compaction814k))!!
        assertTrue(compaction814kText,
            compaction814kText.contains("32,560 of 814,000"))
        assertTrue(compaction814kText, compaction814kText.contains("(4%"))
        assertTrue(cacheMissReason(compaction814k, force = true)!!
            .contains("Exact prefix, only head hit"))
        // Plain post-fold label on the summary row itself is not
        // a warm/cold truth label: the same 814k/4% and 34.23%
        // shrink shapes must not escape through that exemption,
        // and the detail must not excuse them as the expected
        // post-fold rebuild.
        val plain814k = compaction814k.copy(firstDiff = "compaction")
        assertEquals(listOf("compaction"), cacheProblemKinds(plain814k))
        assertNotNull(problemCacheCopyText(listOf(plain814k)))
        val plainReason = cacheMissReason(plain814k, force = true)!!
        assertTrue(plainReason, plainReason.contains("hit 4% cached"))
        assertTrue(plainReason,
            plainReason.contains("no recorded label makes this an expected"))
        assertFalse(plainReason, plainReason.contains("expected cold rebuild"))
        assertEquals(listOf("compaction", "eviction"),
            cacheProblemKinds(row(100000, 34230).copy(
                cacheClass = "compaction", firstDiff = "compaction+shrink")))
        // The plain label on a main post-fold row stays the
        // expected cold rebuild, not a problem.
        assertTrue(cacheProblemKinds(row(814000, 32560).copy(
            cacheClass = "main", firstDiff = "compaction")).isEmpty())
    }

    @Test fun `drop explained by recorded local change is not provider blame`() {
        val prev = 300000L
        // System/tools/routing/provider changes explain the fall; the
        // drop kind (and its provider-expiry note) must not pile on.
        for (diff in listOf("system[1]", "tools", "key", "params",
            "firstRequestProviderSwitch", "msg[3](USER)", "shrink")) {
            val kinds = cacheProblemKinds(
                row(310000, 10000).copy(firstDiff = diff, cacheClass = "main"), prev)
            assertFalse("$diff $kinds", "drop" in kinds)
        }
        // Unexplained append drop keeps the drop kind, worded as unknown.
        val rows = listOf(
            row(310000, 300000).copy(firstDiff = "append(+1)", cacheClass = "main"),
            row(320000, 10000).copy(firstDiff = "append(+2)", cacheClass = "main"),
        )
        val text = problemCacheCopyText(rows)!!
        assertTrue(text, text.contains("cached-token drop"))
        assertTrue(text, text.contains("possibilities, not a proven cause"))
        assertFalse(text, text.contains("points at provider expiry"))
    }

    @Test fun `attribution wording is evidence based`() {
        fun low(diff: String, identity: String? = null) = row(300000, 4084).copy(
            firstDiff = diff, cacheClass = "main", cacheIdentity = identity)
        // Restart beside a recorded local change: no provider expiry claim.
        val restartLocal = cacheMissReason(low("firstRequestRestart+tools"))!!
        assertTrue(restartLocal, restartLocal.contains("since app restart"))
        assertFalse(restartLocal, restartLocal.contains("expiry"))
        // Restart append-only: possibility, explicitly not proven.
        val restartAppend = cacheMissReason(low("firstRequestRestart+append(+2)"))!!
        assertTrue(restartAppend, restartAppend.contains("not proven"))
        assertFalse(restartAppend, restartAppend.contains("the miss was provider"))
        // No diff at all: unknown cause, no asserted expiry.
        val cold = cacheMissReason(row(300000, 0).copy(cacheClass = "main"), force = true)!!
        assertTrue(cold, cold.contains("cause is unknown"))
        assertFalse(cold, cold.contains("entry had expired"))
        // Divergence classes: routing/provider/params/unknown named as
        // recorded or unknown, appendOnly as unproven possibility.
        val routing = cacheMissReason(low("key",
            "system=same;tools=same;history=append(+1);divergenceClass=routingChanged"))!!
        assertTrue(routing, routing.contains("routing key"))
        assertTrue(routing, routing.contains("not proven"))
        val unknown = cacheMissReason(low("append(+1)",
            "system=unknown;tools=unknown;history=append(+1);divergenceClass=legacyUnknown"))!!
        assertTrue(unknown, unknown.contains("cause is unknown"))
        val appendOnly = cacheMissReason(low("append(+1)",
            "system=same;tools=same;history=append(+1);divergenceClass=appendOnly"))!!
        assertTrue(appendOnly, appendOnly.contains("not proven"))
        assertFalse(appendOnly, appendOnly.contains("points at provider"))
    }

    @Test fun `dec 23 warm compaction and folded request both expected, no problem kinds`() {
        // Exact device evidence Dec 23, 2026 2:44 AM CST, appVersion 108.
        val warm = row(650300, 641012, model = "muse-ember-1.1").copy(
            firstDiff = "compactionWarm", cacheClass = "compaction")
        assertTrue(cacheProblemKinds(warm).isEmpty())
        val warmReason = cacheMissReason(warm, force = true)!!
        assertFalse(warmReason, warmReason.contains("only the shared head"))
        assertFalse(warmReason, warmReason.contains("evicted"))
        val folded = row(353579, 13300, model = "muse-ember-1.1").copy(
            firstDiff = "compaction+msg[0](SYSTEM)+msgCount(694->297)",
            cacheClass = "main",
            cacheIdentity = "system=same;tools=same;history=changed;tail=changed;" +
                "images=same;params=same;routingKey=same;strip=same;wire=same;" +
                "endpoint=same;model=same;headers=same;keyIdentity=same;" +
                "retention=sent;idleMin=46;lastMainAgeMin=46;processAgeMin=42;" +
                "appVersion=108->108;prefixFloorChars=91788;" +
                "divergenceClass=localMutation;" +
                "msgMutation=0:textChanged:chars13330->14131:count694->297;" +
                "keepaliveState=stopped;keepalivePings=0;keepaliveLastHit=0.0;" +
                "keepaliveStop=newUserTurn;keepaliveChats=1")
        // Drop from 641,012 is explained by the local fold, not expiry.
        // The fold is the expected cold rebuild and its fold-shaped
        // history change (summary head msg[0](SYSTEM), count
        // 694->297) is the fold itself: no problem kinds at all, so
        // the headline no longer counts an expected rebuild as a
        // problem while its own detail says "not a cache failure".
        assertTrue(cacheProblemKinds(folded, previousMainCached = 641012).isEmpty())
        assertEquals(null, problemCacheCopyText(listOf(warm, folded)))
        val reason = cacheMissReason(folded, force = true)!!
        assertTrue(reason, reason.contains("expected cold rebuild"))
        assertTrue(reason, reason.contains("not a cache failure"))
        assertTrue(reason, reason.contains("history got shorter at the fold (694->297)"))
        // msg[0](SYSTEM) is the summary head history message, not the
        // system prompt: growth is named as expected at the fold and
        // system=same is stated, resolving the apparent contradiction.
        assertTrue(reason, reason.contains("13,330->14,131 chars (+801)"))
        assertTrue(reason, reason.contains("expected at the fold"))
        assertTrue(reason, reason.contains("system prompt itself is unchanged"))
        assertFalse(reason.contains("restart or provider switch"))
        assertFalse(reason.contains("provider expiry"))
    }

    @Test fun `unknown component, dedupe repair, cold keepalive, restart beside fold`() {
        // An unrecognized component is named unknown, never invented
        // as a history change; responsesDedupe is a no-op repair.
        assertEquals(listOf("unknown"), cacheProblemKinds(
            row(300000, 4084).copy(firstDiff = "someFutureLabel", cacheClass = "main")))
        assertTrue(cacheProblemKinds(row(300000, 295000).copy(
            firstDiff = "append(+1)+responsesDedupe(2,5)", cacheClass = "main")).isEmpty())
        // Keepalive replays the main prefix: cold is a problem, even
        // though other aux classes are expected cold.
        assertEquals(listOf("cold"), cacheProblemKinds(
            row(300000, 0).copy(firstDiff = "none", cacheClass = "keepalive")))
        assertTrue(cacheProblemKinds(
            row(5000, 0).copy(cacheClass = "vision")).isEmpty())
        // A restart label beside a recorded fold does not add the
        // restart kind on top of the expected cold rebuild, and the
        // fold-shaped count shrink is not a history problem either.
        assertTrue(cacheProblemKinds(row(360000, 0).copy(
            firstDiff = "firstRequestRestart+compaction+msgCount(694->297)",
            cacheClass = "main"), previousMainCached = 641012).isEmpty())
    }

    @Test fun `cold after idle names exact keepalive cap not restart switch`() {
        // Device fixture: 604 idle minutes, 26 full-hit keepalive
        // pings spent the cached-spend budget, stop 341 minutes
        // before return, identity all same and append-only, then
        // 0 of 365,854 cached. Headline must name the idle event
        // and exact cap, not "restart/provider switch".
        val identity = "system=same;tools=same;history=append(+2);tail=same;" +
            "params=same;routingKey=same;strip=same;wire=same;endpoint=same;" +
            "model=same;headers=same;keyIdentity=same;retention=sent;" +
            "idleMin=604;divergenceClass=appendOnly;" +
            "keepaliveState=stopped;keepalivePings=26;keepaliveLastAgeMin=341;" +
            "keepaliveLastHit=100.0;keepaliveStop=newUserTurn;" +
            "keepalivePriorStop=keepaliveCachedSpendBudgetReached;" +
            "keepaliveStopCap=cachedSpendBudget;keepaliveStoppedAgeMin=341;" +
            "keepaliveIntervalMin=10;keepaliveFullHitStreak=26"
        val cold = row(365854, 0, model = "muse-ember-1.1").copy(
            firstDiff = "firstRequestRestart+append(+2)", cacheClass = "main",
            cacheIdentity = identity)
        assertEquals(listOf("coldAfterIdle", "cold"), cacheProblemKinds(cold))
        val summary = cacheProblemSummary(listOf(cold))!!
        assertTrue(summary, summary.contains("cold after idle"))
        assertFalse(summary, summary.contains("restart/provider switch"))
        val reason = cacheMissReason(cold, force = true)!!
        assertTrue(reason, reason.contains("Cold after idle (604 idle minutes)"))
        assertTrue(reason, reason.contains("identity same and history append-only"))
        assertTrue(reason, reason.contains(
            "keepalive stopped on the cached-spend budget 341 min before this request"))
        assertTrue(reason, reason.contains("inferred, not proven"))
        assertTrue(reason, reason.contains("24h retention is a hint, not a guarantee"))
        val text = problemCacheCopyText(listOf(cold))!!
        assertTrue(text, text.contains("Problems: cold after idle, cold cache"))
        assertTrue(text, text.contains("0 of 365,854 input tokens cached"))

        // Each exact cap names itself in the wording.
        for ((cap, label) in listOf(
            "durationCap" to "the 30h duration cap",
            "maxPingsCap" to "the max-pings cap",
            "hardCostCap" to "the hard cost cap",
            "globalCostCap" to "the global cost cap",
        )) {
            val capped = cold.copy(cacheIdentity =
                identity.replace("cachedSpendBudget", cap))
            assertTrue(cacheProblemKinds(capped).contains("coldAfterIdle"))
            assertTrue(cacheMissReason(capped, force = true)!!
                .contains("keepalive stopped on $label 341 min"))
        }

        // Identity not proven same, or no recorded cap: the restart
        // kind stays and no cold-after-idle claim is invented.
        val changed = cold.copy(cacheIdentity =
            identity.replace("divergenceClass=appendOnly", "divergenceClass=systemChanged"))
        assertEquals(listOf("restart", "cold"), cacheProblemKinds(changed))
        val noCap = cold.copy(cacheIdentity = identity
            .replace("keepaliveStopCap=cachedSpendBudget;", "")
            .replace("keepalivePriorStop=keepaliveCachedSpendBudgetReached;",
                "keepalivePriorStop=newUserTurn;"))
        assertEquals(listOf("restart", "cold"), cacheProblemKinds(noCap))
        // Provider switch is never relabeled cold-after-idle.
        val switched = cold.copy(
            firstDiff = "firstRequestProviderSwitch+append(+2)")
        assertEquals(listOf("restart", "cold"), cacheProblemKinds(switched))
    }

    @Test fun `cold after update names keepalive gap candidates unproven`() {
        // Exact device row, first request on 4.1-73: 0 of 443,820
        // cached, append(+6), identity all same, appVersion 112->113,
        // keepalive prior stop exactPrefixUnavailableAfterProcessRestart.
        val identity = "system=same;tools=same;history=append(+6);tail=changed;" +
            "images=same;params=same;routingKey=same;strip=same;wire=same;" +
            "endpoint=same;model=same;headers=same;retention=sent;idleMin=35;" +
            "lastMainAgeMin=35;processAgeMin=0;appVersion=112->113;" +
            "requestClass=main;prefixFloorChars=91788;tailEffect=ephemeralTailOnly;" +
            "divergenceClass=appendOnly;keepaliveState=stopped;keepalivePings=1;" +
            "keepaliveLastAgeMin=151;keepaliveLastHit=99.4;keepaliveLastCost=0.0011;" +
            "keepaliveNextMin=-1;keepaliveOverdueMin=0;keepaliveLastMainAgeMin=161;" +
            "keepaliveStop=newUserTurn;" +
            "keepalivePriorStop=exactPrefixUnavailableAfterProcessRestart;" +
            "keepaliveStopCap=none;keepaliveStoppedAgeMin=36;" +
            "keepaliveIntervalMin=0;keepaliveFullHitStreak=0;keepaliveChats=0;" +
            "keepaliveCoveredNow=0;toolSchemaPendingFold=9;" +
            "toolSchemaPendingFoldNames=bg_kill,bg_list,env_status,recall," +
            "recent_chats,remember,search_chats,shell;keyIdentity=same"
        val cold = row(443820, 0, model = "muse-ember-1.1").copy(
            firstDiff = "firstRequestRestart+append(+6)", cacheClass = "main",
            cacheIdentity = identity)
        val reason = cacheMissReason(cold, force = true)!!
        assertTrue(reason, reason.contains("Cold after update (112->113)"))
        assertTrue(reason, reason.contains(
            "keepalive could not ping after the restart because the exact " +
                "prefix was unavailable (exactPrefixUnavailable) (stopped 36 min before this request)"))
        assertTrue(reason, reason.contains("candidates, not a proven cause"))
        assertTrue(reason, reason.contains("No proven local change"))
        // Same version, or no keepalive gap: no update claim invented.
        val sameVersion = cold.copy(cacheIdentity =
            identity.replace("appVersion=112->113", "appVersion=113->113"))
        assertFalse(cacheMissReason(sameVersion, force = true)!!
            .contains("Cold after update"))
        val noGap = cold.copy(cacheIdentity = identity.replace(
            "exactPrefixUnavailableAfterProcessRestart", "newUserTurn"))
        assertFalse(cacheMissReason(noGap, force = true)!!
            .contains("Cold after update"))
    }

    @Test fun `upgrade plus long idle cold is one expected problem not three`() {
        // Exact device row 2026-12-24: 122->125, 339 idle minutes,
        // 0 of 342,201 cached, system/tools same, append(+4),
        // params same, routingKey changed by the upgrade itself.
        // It headlined restart + params/routing + cold and repeated
        // the routing sentence twice.
        val identity = "system=same;tools=same;history=append(+4);tail=changed;" +
            "images=same;params=same;routingKey=changed;strip=same;wire=same;" +
            "endpoint=same;model=same;headers=same;headersOrder=same;safety=same;" +
            "fieldOrder=same;metadataUserId=notSent;retention=sent;idleMin=339;" +
            "lastMainAgeMin=339;telemetryEvent=return;idleSinceLastTouchMin=339;" +
            "appVersionChanged=1;processAgeMin=0;appVersion=122->125;" +
            "requestClass=main;prefixFloorChars=90248;" +
            "tailEffect=ephemeralTailOnly;divergenceClass=routingChanged;" +
            "keepaliveState=none;keepaliveChats=1;keepaliveCoveredNow=0;" +
            "toolSchemaPendingFold=11;toolFreeze=disk;keyIdentity=unknown"
        val cold = row(342201, 0, model = "muse-ember-1.1").copy(
            firstDiff = "firstRequestRestart+append(+4)+key",
            cacheClass = "main", cacheIdentity = identity)
        assertEquals(listOf("upgradeReturn"), cacheProblemKinds(cold))
        val summary = cacheProblemSummary(listOf(cold))!!
        assertTrue(summary, summary.contains(
            "cold after update + long idle (expected once)"))
        assertFalse(summary, summary.contains("restart/provider switch"))
        assertFalse(summary, summary.contains("params/routing-key"))
        val reason = cacheMissReason(cold, force = true)!!
        assertTrue(reason, reason.startsWith(
            "Cold after update (122->125) and 339 idle minutes: expected once."))
        assertEquals(reason, 1,
            reason.split("changed cache key").size - 1)
        // Short idle or same version: no upgrade-return claim.
        val shortIdle = cold.copy(cacheIdentity =
            identity.replace("idleMin=339", "idleMin=35"))
        assertFalse(cacheProblemKinds(shortIdle).contains("upgradeReturn"))
        val sameVersion = cold.copy(cacheIdentity = identity
            .replace("appVersionChanged=1", "appVersionChanged=0")
            .replace("appVersion=122->125", "appVersion=125->125"))
        assertFalse(cacheProblemKinds(sameVersion).contains("upgradeReturn"))
        // A system change beside the upgrade still earns its kind.
        val systemToo = cold.copy(
            firstDiff = "firstRequestRestart+append(+4)+key+system[0]")
        assertTrue(cacheProblemKinds(systemToo).contains("system"))
        assertFalse(cacheProblemKinds(systemToo).contains("upgradeReturn"))
    }

    @Test fun `cold after update exact prefix unavailable restart msg99 named once`() {
        // Dec 25 device evidence: cold 0% after update, 535 idle
        // minutes, keepalive exactPrefixUnavailable, restart
        // divergence at msg[99], system/tools/routing recorded
        // unchanged. One upgrade-return kind naming the unpinged
        // gap, not restart+history+cold masking it, and no
        // changed-cache-key claim the identity disproves.
        val identity = "system=same;tools=same;history=changed;tail=changed;" +
            "images=same;params=same;routingKey=same;strip=same;wire=same;" +
            "endpoint=same;model=same;headers=same;keyIdentity=same;" +
            "retention=sent;idleMin=535;lastMainAgeMin=535;processAgeMin=0;" +
            "appVersionChanged=1;appVersion=140->141;requestClass=main;" +
            "divergenceClass=localMutation;" +
            "msgMutation=99:textChanged:chars1200->1300:count102->105;" +
            "keepaliveState=stopped;keepalivePings=0;keepaliveLastHit=0.0;" +
            "keepaliveStop=newUserTurn;" +
            "keepalivePriorStop=exactPrefixUnavailableAfterProcessRestart;" +
            "keepaliveStopCap=none;keepaliveStoppedAgeMin=530"
        // Prefix persistence identity regression: every field the
        // classifier reads survives identity sanitizing verbatim,
        // so the unchanged proof cannot silently drop in storage.
        val sanitized = CacheDiagnostics.sanitizeIdentityDetail(identity)!!
        for (field in listOf("system=same", "tools=same", "routingKey=same",
            "idleMin=535", "appVersionChanged=1", "appVersion=140->141",
            "keepalivePriorStop=exactPrefixUnavailableAfterProcessRestart")) {
            assertTrue(field, field in sanitized.split(";"))
        }
        val cold = row(300000, 0, model = "muse-ember-1.1").copy(
            firstDiff = "firstRequestPrefixChanged+msg[99](TOOL)+msgCount(102->105)",
            cacheClass = "main", cacheIdentity = sanitized)
        assertEquals(listOf("upgradeReturn"), cacheProblemKinds(cold))
        val summary = cacheProblemSummary(listOf(cold))!!
        assertTrue(summary, summary.contains(
            "cold after update + long idle (expected once)"))
        assertFalse(summary, summary.contains("restart/provider switch"))
        assertFalse(summary, summary.contains("history change"))
        val reason = cacheMissReason(cold, force = true)!!
        assertTrue(reason, reason.startsWith(
            "Cold after update (140->141) and 535 idle minutes: expected once."))
        assertTrue(reason, reason.contains(
            "exact prefix was unavailable (exactPrefixUnavailable)"))
        assertTrue(reason, reason.contains(
            "System, tools, and routing key are recorded unchanged"))
        assertTrue(reason, reason.contains(
            "msg[99](TOOL), 3 messages from the previous tail (102->105)"))
        assertTrue(reason, reason.contains(
            "does not explain 0 cached on the unchanged head"))
        assertTrue(reason, reason.contains("candidates, not a proven cause"))
        assertFalse(reason, reason.contains("changed cache key"))
        val text = problemCacheCopyText(listOf(cold))!!
        assertTrue(text, text.contains("exactPrefixUnavailable"))
        assertTrue(text, text.contains("535 idle minutes"))

        // The stop may still sit in keepaliveStop itself, with
        // the shorter exactPrefixUnavailable token.
        val stopField = cold.copy(cacheIdentity = sanitized
            .replace("keepaliveStop=newUserTurn",
                "keepaliveStop=exactPrefixUnavailable")
            .replace(
                "keepalivePriorStop=exactPrefixUnavailableAfterProcessRestart;",
                ""))
        assertEquals(listOf("upgradeReturn"), cacheProblemKinds(stopField))
        assertTrue(cacheMissReason(stopField, force = true)!!
            .contains("(exactPrefixUnavailable)"))

        // Not masked when the divergence is deep or shrinking,
        // or system/tools/routing actually changed: those earn
        // their own kinds and no upgrade-return claim.
        val deep = cold.copy(
            firstDiff = "firstRequestPrefixChanged+msg[9](TOOL)+msgCount(102->105)")
        assertFalse(cacheProblemKinds(deep).contains("upgradeReturn"))
        assertTrue(cacheProblemKinds(deep).contains("history"))
        val shrinking = cold.copy(
            firstDiff = "firstRequestPrefixChanged+msg[99](TOOL)+msgCount(105->102)")
        assertFalse(cacheProblemKinds(shrinking).contains("upgradeReturn"))
        assertTrue(cacheProblemKinds(shrinking).contains("history"))
        val systemChanged = cold.copy(cacheIdentity =
            sanitized.replace("system=same", "system=changed"))
        assertFalse(cacheProblemKinds(systemChanged).contains("upgradeReturn"))
        val routingChanged = cold.copy(cacheIdentity =
            sanitized.replace("routingKey=same", "routingKey=changed"))
        assertFalse(cacheProblemKinds(routingChanged).contains("upgradeReturn"))
        // No exact-prefix gap recorded: no bounded-history
        // upgrade claim invented for the same msg[99] shape.
        val noGap = cold.copy(cacheIdentity = sanitized.replace(
            "exactPrefixUnavailableAfterProcessRestart", "newUserTurn"))
        assertFalse(cacheProblemKinds(noGap).contains("upgradeReturn"))
        assertTrue(cacheProblemKinds(noGap).contains("history"))

        // Short idle (no upgrade-return kind): the diagnostic
        // still names the exact-prefix gap beside restart and
        // history instead of masking it behind them.
        val shortIdle = cold.copy(cacheIdentity =
            sanitized.replace("idleMin=535", "idleMin=35"))
        assertFalse(cacheProblemKinds(shortIdle).contains("upgradeReturn"))
        val shortReason = cacheMissReason(shortIdle, force = true)!!
        assertTrue(shortReason, shortReason.contains(
            "Cold after update (140->141): system, tools, and routing " +
                "key recorded unchanged, history divergence at msg[99](TOOL),"))
        assertTrue(shortReason, shortReason.contains(
            "exact prefix was unavailable (exactPrefixUnavailable)"))
        assertTrue(shortReason, shortReason.contains("candidates"))
    }

    @Test fun `keepalive 400 cold return exact fixture names cause pending and stop`() {
        // Exact device fixture: headline 72.4 percent (677,596 of
        // 935,869), Request 1 cold 0 of 230,204 after update
        // 140->141 and 528 idle minutes, system/tools/routing same,
        // append(+3), keepalive stopped with 0 pings, prior stop
        // pingFailedNotRetriedHttp400, 0 chats, covered 0, and
        // pending schemas recorded as count 9 beside only 8 names.
        // The cold label must name the keepalive HTTP 400 cause,
        // the pending count must equal the names actually listed,
        // and the stop reason must stay untruncated.
        val pendingNames = listOf(
            "bg_kill", "bg_list", "env_status", "recall", "recent_chats",
            "remember", "search_chats", "shell", "ask_user")
        val pendingIdentity = pendingToolSchemaIdentityDetail(pendingNames)!!
        val identity = "system=same;tools=same;history=append(+3);tail=same;" +
            "params=same;routingKey=same;strip=same;wire=same;" +
            "endpoint=same;model=same;headers=same;keyIdentity=same;" +
            "retention=sent;idleMin=528;lastMainAgeMin=528;processAgeMin=0;" +
            "appVersionChanged=1;appVersion=140->141;" +
            "divergenceClass=appendOnly;keepaliveState=stopped;" +
            "keepalivePings=0;keepaliveLastHit=0.0;" +
            "keepaliveStop=newUserTurn;" +
            "keepalivePriorStop=pingFailedNotRetriedHttp400;" +
            "keepaliveChats=0;keepaliveCoveredNow=0;" + pendingIdentity
        val sanitized = CacheDiagnostics.sanitizeIdentityDetail(identity)!!
        for (field in listOf("system=same", "tools=same", "routingKey=same",
            "idleMin=528", "appVersion=140->141",
            "keepaliveState=stopped", "keepalivePings=0",
            "keepalivePriorStop=pingFailedNotRetriedHttp400",
            "keepaliveChats=0", "keepaliveCoveredNow=0",
            "toolSchemaFrozenPending=9")) {
            assertTrue(field, field in sanitized.split(";"))
        }
        val cold = row(230204, 0, model = "muse-ember-1.1").copy(
            firstDiff = "firstRequestRestart+append(+3)", cacheClass = "main",
            cacheIdentity = sanitized)
        // Remaining headline requests re-warm: 677,596 of 705,665.
        val warm = row(705665, 677596, model = "muse-ember-1.1").copy(
            firstDiff = "append(+3)", cacheClass = "main",
            cacheIdentity = pendingIdentity)
        val rows = listOf(cold, warm)
        val summary = cacheUsageSummary(rows)
        assertEquals(935869L, summary.input)
        assertEquals(677596L, summary.cached)
        assertEquals("72.4", cachePercentage(summary.cached, summary.input))
        assertEquals("Cache partial \u00b7 72.4%", summary.label)
        assertEquals(1, summary.hits)
        assertEquals(1, summary.misses)

        // Cold label names the keepalive HTTP 400 cause, not a
        // benign expected-once upgrade return or a restart switch.
        assertEquals(listOf("keepalive400"), cacheProblemKinds(cold))
        val problemSummary = cacheProblemSummary(rows)!!
        assertTrue(problemSummary, problemSummary.contains(
            "cold after keepalive ping HTTP 400 (not retried)"))
        assertFalse(problemSummary, problemSummary.contains("expected once"))
        assertFalse(problemSummary, problemSummary.contains(
            "restart/provider switch"))
        val reason = cacheMissReason(cold, force = true)!!
        assertTrue(reason, reason.startsWith(
            "Cold after update (140->141) and 528 idle minutes: " +
                "keepalive stopped after its ping failed with HTTP 400 " +
                "and was not retried (pingFailedNotRetriedHttp400)"))
        assertTrue(reason, reason.contains(
            "0 pings sent, 0 keepalive chats, covered now 0"))
        assertTrue(reason, reason.contains(
            "System, tools, and routing key are recorded unchanged " +
                "and history is append-only"))
        assertTrue(reason, reason.contains("inferred, not proven"))
        assertFalse(reason, reason.contains("changed cache key"))

        // Pending count equals the names listed: all nine survive
        // producer, sanitizer, panel fold, and copy export.
        val pending = pendingToolSchemaFold(rows)!!
        assertEquals(9, pending.count)
        assertEquals(pendingNames, pending.names)
        assertEquals(pending.count, pending.names.size)
        val text = problemCacheCopyText(rows)!!
        assertTrue(text, text.contains("Headline: Cache partial \u00b7 72.4%"))
        assertTrue(text, text.contains(
            "677,596 of 935,869 headline input tokens cached"))
        assertTrue(text, text.contains("Request 1"))
        assertTrue(text, text.contains(
            "Problems: cold after keepalive ping HTTP 400 (not retried)"))
        assertTrue(text, text.contains("0 of 230,204 input tokens cached"))
        assertTrue(text, text.contains("Pending tool schemas: 9"))
        for (name in pendingNames) assertTrue(name, text.contains(name))

        // No recorded HTTP 400 stop: plain expected-once upgrade
        // return, and no keepalive-400 cause is invented.
        val noFailure = cold.copy(cacheIdentity = sanitized.replace(
            "pingFailedNotRetriedHttp400", "newUserTurn"))
        assertEquals(listOf("upgradeReturn"), cacheProblemKinds(noFailure))
        assertFalse(cacheMissReason(noFailure, force = true)!!
            .contains("HTTP 400"))
        // Identity not proven unchanged: the HTTP 400 label and
        // unchanged-head claim must not mask the recorded change.
        val systemChanged = cold.copy(cacheIdentity =
            sanitized.replace("system=same", "system=changed"))
        assertFalse(cacheProblemKinds(systemChanged).contains("keepalive400"))
        assertFalse(cacheMissReason(systemChanged, force = true)!!
            .contains("System, tools, and routing key are recorded unchanged"))
    }

    @Test fun `provably zero savings and miss cost are zero not unknown`() {
        // Zero cached tokens saved exactly $0 even with no read price;
        // null here erased whole turn savings totals.
        assertEquals(0.0, cacheSavings(row(100000, 0), null)!!, 0.0)
        assertEquals(0.0, cacheSavings(row(100000, 0),
            ModelsDev.CachePrices(10.0, null, null))!!, 0.0)
        // Fully cached row has no miss charge even with no price at all.
        assertEquals(0.0, cacheMissCost(row(100000, 100000), null)!!, 0.0)
        // Unreported usage stays unknown, never fake zero.
        assertNull(cacheSavings(row(100000, 0, reported = false), null))
        assertNull(cacheMissCost(row(100000, 100000, reported = false), null))
    }

    @Test fun `turn totals keep known subtotal beside unpriced rows`() {
        val price = ModelsDev.CachePrices(input = 10.0, read = 2.0, write = 12.5)
        val rows = listOf(
            row(1000000, 200000, writes = 500000),
            row(100000, 0, reported = false),
            row(100000, 0),
        )
        val totals = turnCostTotals(rows, listOf(price, price, null))
        // Only the first row prices; the cold unpriced row still proves
        // $0 savings, so savings has one unknown, cost has two.
        assertEquals(9.65, totals.knownInputCost!!, 0.00001)
        assertEquals(2, totals.unknownCostRows)
        assertEquals(1.6, totals.knownSavings!!, 0.00001)
        assertEquals(1, totals.unknownSavingsRows)
        // Nothing priceable at all stays unavailable, not $0.
        val none = turnCostTotals(listOf(row(100, 50)), listOf(null))
        assertNull(none.knownInputCost)
        assertNull(none.knownSavings)
        assertEquals(1, none.unknownCostRows)
    }

    @Test fun `ember cost and savings match official pricing exactly`() {
        // Device screenshot shape: 5,097,024 cached of 5,461,068 input
        // on muse-ember-1.1 ($0.07 input / $0.002 cached per 1M).
        val ember = row(5461068, 5097024, model = "muse-ember-1.1")
        val price = cachePricesFor(ember)!!
        assertEquals(0.0357, totalInputCost(ember, price)!!, 0.00005)
        assertEquals(0.3466, cacheSavings(ember, price)!!, 0.00005)
        assertEquals("93.33", cachePercentage(5097024, 5461068))
        assertEquals("0", cachePercentage(0, 303094))
    }

    @Test fun `session hit rate never exceeds one hundred percent`() {
        val legacy = UsageStats(totalInput = 1000, totalCached = 1500)
        assertEquals(1.0, legacy.avgCacheHitRate!!, 0.0)
        val negative = UsageStats(totalInput = 1000, totalCached = -5)
        assertEquals(0.0, negative.avgCacheHitRate!!, 0.0)
        assertNull(UsageStats().avgCacheHitRate)
    }

    @Test fun `session hit rate excludes unreported rows from the denominator`() {
        // 80/100 reported + 900 unreported: session totals would say
        // 80/1000 = 8%; the honest reported rate is 80%.
        val events = listOf(row(100, 80), row(900, 0, reported = false))
        val totals = reportedCacheTotals(events)!!
        assertEquals(100L, totals.input)
        assertEquals(80L, totals.cached)
        val usage = UsageStats(totalInput = 1000, totalCached = 80,
            reportedInput = totals.input, reportedCached = totals.cached)
        assertEquals(0.8, usage.avgCacheHitRate!!, 0.00001)
    }

    @Test fun `session hit rate is unknown when no row reported cache usage`() {
        val totals = reportedCacheTotals(listOf(row(900, 0, reported = false), row(100, 101)))!!
        assertEquals(0L, totals.input)
        val usage = UsageStats(totalInput = 1000, totalCached = 0,
            reportedInput = totals.input, reportedCached = totals.cached)
        assertNull(usage.avgCacheHitRate)
    }

    @Test fun `legacy session without usage events falls back to session totals`() {
        assertNull(reportedCacheTotals(emptyList()))
        val usage = UsageStats(totalInput = 1000, totalCached = 250)
        assertEquals(0.25, usage.avgCacheHitRate!!, 0.00001)
    }

    @Test fun `session cost split uses reported rows only`() {
        // Valid reported 80 cached + 10 write; unreported and invalid
        // rows carry bogus splits that must not price the session.
        val events = listOf(row(100, 80, writes = 10), row(900, 900, reported = false, writes = 900),
            row(100, 101, writes = 50))
        val totals = reportedCacheTotals(events)!!
        assertEquals(10L, totals.cacheWrite)
        val usage = UsageStats(totalInput = 1100, totalCached = 1081, totalCacheWrite = 960,
            reportedInput = totals.input, reportedCached = totals.cached,
            reportedCacheWrite = totals.cacheWrite)
        assertEquals(80L, usage.costCachedTokens)
        assertEquals(10L, usage.costCacheWriteTokens)
        // Events exist but none reported: split is honestly zero,
        // never the raw bogus totals.
        val none = reportedCacheTotals(listOf(row(900, 900, reported = false)))!!
        val unknown = UsageStats(totalInput = 900, totalCached = 900, totalCacheWrite = 900,
            reportedInput = none.input, reportedCached = none.cached,
            reportedCacheWrite = none.cacheWrite)
        assertEquals(0L, unknown.costCachedTokens)
        assertEquals(0L, unknown.costCacheWriteTokens)
    }

    @Test fun `legacy session cost split falls back to session totals`() {
        val usage = UsageStats(totalInput = 1000, totalCached = 250, totalCacheWrite = 40)
        assertEquals(250L, usage.costCachedTokens)
        assertEquals(40L, usage.costCacheWriteTokens)
    }

    @Test fun `footer prices static table models without a catalog`() {
        // Session cost priced claude-sonnet-4 from the offline table
        // while the footer, consulting only the catalog, said unknown.
        ModelsDev.replaceForTesting(emptyMap())
        val r = row(1_000_000, 500_000, writes = 100_000, model = "claude-sonnet-4")
        val price = cachePricesFor(r)!!
        assertEquals(3.0, price.input, 1e-9)
        assertEquals(0.3, price.read!!, 1e-9)
        assertEquals(3.75, price.write!!, 1e-9)
        // 400k uncached at 3 + 500k read at 0.3 + 100k write at 3.75, per 1M.
        assertEquals(1.2 + 0.15 + 0.375, totalInputCost(r, price)!!, 1e-9)
    }

    @Test fun `fresh and unreported input count reported rows only`() {
        // 100 reported (80 cached, 10 write) inside 1000 total input:
        // fresh is 10, not 1000 - 80 - 10 invented fresh tokens.
        val usage = UsageStats(totalInput = 1000, totalCached = 80, totalCacheWrite = 10,
            reportedInput = 100, reportedCached = 80, reportedCacheWrite = 10)
        assertEquals(900L, usage.unreportedInputTokens)
        assertEquals(10L, usage.freshInputTokens)
        // Legacy session without usage events: totals are the record.
        val legacy = UsageStats(totalInput = 1000, totalCached = 250, totalCacheWrite = 40)
        assertEquals(0L, legacy.unreportedInputTokens)
        assertEquals(710L, legacy.freshInputTokens)
    }

    @Test fun `95_87 history append false problem exact regression`() {
        val exact = row(100000, 95870).copy(
            cacheClass = "main",
            firstDiff = "msg[100](TOOL)+msgCount(350->354)")
        assertTrue(cacheProblemKinds(exact).isEmpty())
        assertNull(problemCacheCopyText(listOf(exact)))
    }
    @Test fun `compaction cost and hit separate from main headline`() {
        val price = ModelsDev.CachePrices(input = 10.0, read = 2.0, write = 12.5)
        val rows = listOf(
            row(1000000, 900000).copy(cacheClass = "main", firstDiff = "none"),
            row(1000000, 0).copy(cacheClass = "compaction",
                firstDiff = "compactionColdNoPrefix"),
            row(100000, 50000).copy(cacheClass = "compaction",
                firstDiff = "compactionWarmIdentityChanged+params"),
        )
        // Headline hit and cost cover main only.
        val summary = cacheUsageSummary(rows)
        assertEquals(90.0, summary.rate!!, 0.00001)
        val totals = turnCostTotals(rows, listOf(price, price, price))
        // Main: 100k uncached at $10 + 900k read at $2 per 1M.
        assertEquals(2.8, totals.knownInputCost!!, 0.00001)
        assertEquals(0, totals.unknownCostRows)
        // Compaction: 1M cold at $10 + 50k uncached/read mix.
        assertEquals(10.0 + 0.5 + 0.1, totals.compactionKnownInputCost!!, 0.00001)
        assertEquals(2, totals.compactionRows)
        assertEquals(0, totals.compactionUnknownCostRows)
        val compaction = compactionCacheSummary(rows)!!
        assertEquals(1100000, compaction.input)
        assertEquals(50000, compaction.cached)
        assertEquals(1, compaction.misses)
        assertEquals(1, compaction.partials)
        // No compaction rows: no separate summary, totals unchanged.
        assertNull(compactionCacheSummary(rows.take(1)))
        assertEquals(0, turnCostTotals(rows.take(1), listOf(price)).compactionRows)
        // Identity-changed warm row explains itself, not as exact.
        val reason = cacheMissReason(rows[2], force = true)!!
        assertTrue(reason, reason.contains("without being proven exact"))
    }
}
