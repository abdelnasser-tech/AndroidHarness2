package com.androidharness.app.agent

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AskUserOptionsTest {
    private fun parse(raw: String): List<String> = AskUserOptions.parse(Json.parseToJsonElement(raw))

    @Test fun commasInsideAListItemStayInThatOption() {
        assertEquals(
            listOf("Pizza, with cheese, and basil", "Sushi, with rice, and nori"),
            parse("""["Pizza, with cheese, and basil", "Sushi, with rice, and nori"]"""),
        )
    }

    @Test fun twoPartItemsAndThreePartItemsBothStayWhole() {
        assertEquals(
            listOf("Yes, definitely", "Red, green, blue"),
            parse("""["Yes, definitely", "Red, green, blue"]"""),
        )
    }

    @Test fun objectItemsKeepTheirCommas() {
        assertEquals(
            listOf("Fast, cheap, and good", "Slow, careful"),
            parse("""[{"label":"Fast, cheap, and good"},{"text":"Slow, careful"}]"""),
        )
    }

    @Test fun aJsonEncodedListKeepsCommasInsideItsItems() {
        assertEquals(
            listOf("One, two, three", "Four"),
            parse("\"[\\\"One, two, three\\\", \\\"Four\\\"]\""),
        )
    }

    @Test fun pipeAndLineBreakSeparatorsKeepCommasInsideThePieces() {
        assertEquals(listOf("Tea, hot", "Coffee, iced, sweet"), parse("\"Tea, hot | Coffee, iced, sweet\""))
        assertEquals(listOf("Tea, hot", "Coffee, iced, sweet"), parse("\"Tea, hot\\nCoffee, iced, sweet\""))
    }

    @Test fun aBareCommaSeparatedStringStillSplitsIntoThreeOrMoreOptions() {
        assertEquals(listOf("Red", "Green", "Blue"), parse("\"Red, Green, Blue\""))
    }

    @Test fun aBareStringWithOneCommaOrTwoPiecesIsASingleOption() {
        assertEquals(listOf("Yes, definitely"), parse("\"Yes, definitely\""))
        assertEquals(listOf("Just one"), parse("\"Just one\""))
    }

    @Test fun aWrapperObjectStillSplitsItsBareString() {
        assertEquals(listOf("A", "B", "C"), parse("""{"options":"A, B, C"}"""))
        assertEquals(listOf("A, b, c", "D"), parse("""{"options":["A, b, c","D"]}"""))
    }

    @Test fun mapFormUsesTheValuesAsTheyAre() {
        assertEquals(listOf("a, b, c", "d"), parse("""{"1":"a, b, c","2":"d"}"""))
    }

    @Test fun emptyAndBrokenInputGivesNoOptions() {
        assertTrue(AskUserOptions.parse(null).isEmpty())
        assertTrue(parse("null").isEmpty())
        assertTrue(parse("[]").isEmpty())
        assertTrue(parse("""["", "   "]""").isEmpty())
    }

    @Test fun aRecommendedNameWithCommasStillMatchesItsOption() {
        val options = AskUserOptions.parse(Json.parseToJsonElement("""["Keep, merge, and test", "Discard"]"""))
        val named = AskUserOptions.parse(Json.parseToJsonElement("""["Keep, merge, and test"]"""))
        assertEquals(listOf(0), QuestionAutoContinue.resolve(options, named, multiSelect = false).recommended)
        assertEquals(listOf("Keep, merge, and test", "Discard"), options)
    }

    @Test fun richObjectOptionsKeepDescriptionAndRecommended() {
        val rich = AskUserOptions.parseRich(Json.parseToJsonElement(
            """[{"label":"Full scope","description":"Everything, with tests","recommended":true},"Minimal"]"""))
        assertEquals(2, rich.size)
        assertEquals("Full scope", rich[0].label)
        assertEquals("Everything, with tests", rich[0].description)
        assertTrue(rich[0].recommended)
        assertEquals("Minimal", rich[1].label)
    }

    @Test fun screenshotShapedScopeListIsGuarded() {
        val parsed = BoundedChoiceGuard.parse(
            "Which scope should I build?\n" +
                "1. **Full fix (Recommended)** - Backup, questions, and cache, all verified.\n" +
                "2. **Backup only** - Just the daily backup repair.\n" +
                "3. **Questions only** - Rich ask_user cards.\n" +
                "4. **Cache only** - Restart mutation and keepalive.\n" +
                "Reply with a number, the option text, or your own answer.")
        assertTrue(parsed != null)
        assertEquals(4, parsed!!.options.size)
        assertEquals("Full fix", parsed.options[0].label)
        assertTrue(parsed.options[0].recommended)
        assertTrue(parsed.options[0].description!!.contains("verified"))
    }


    @Test fun dec31BlankLineExplanationInsideOptionStillCards() {
        // Exact Dec 31, 2026 screenshot shape: numbered options, a
        // blank line plus explanation paragraph inside option 1, a
        // trailing Your own answer option, reply-with-a-number footer.
        val parsed = BoundedChoiceGuard.parse(
            "ThermalStatus hit 2, the GPU and CPU caps are making everything feel slower.\n\n" +
                "Before I touch that process, your call:\n\n" +
                "1. (recommended) Kill only pid 10950, the stuck tr process itself, leaving " +
                "parent shell pid 32572 and everything else untouched.\n\n" +
                "Reversible in practice: it is a disposable filter process holding no data, " +
                "and anything that needs it would respawn it on rerun.\n" +
                "2. Leave it running and only recheck top and thermal readings in about 10 minutes.\n" +
                "3. Kill pid 10950 and also stop its parent shell pid 32572 if you want the " +
                "whole stuck script pipeline gone.\n" +
                "4. Your own answer.\n\n" +
                "Reply with a number, the option text, or your own answer.")
        assertTrue(parsed != null)
        // Your own answer dropped: the card has free-form built in.
        assertEquals(3, parsed!!.options.size)
        assertTrue(parsed.options[0].recommended)
        assertTrue(parsed.options[0].label.contains("Kill only pid 10950"))
        // Explanation paragraph preserved in option 1, not discarded.
        assertTrue((parsed.options[0].description ?: "").contains("Reversible in practice"))
        assertTrue(parsed.options[1].label.contains("Leave it running"))
        assertTrue(parsed.options[2].label.contains("parent shell"))
        assertTrue(parsed.preamble.contains("ThermalStatus"))
        assertTrue(!parsed.options[0].label.contains("Reversible"))
        // Short title plus colon explanation: label stays the title,
        // never the explanation clause before the colon.
        val colon = BoundedChoiceGuard.parse(
            "Before I touch that process, your call:\n" +
                "1. (recommended) Kill it now. Reversible in practice: it is a disposable " +
                "filter process holding no data at all.\n" +
                "2. Leave it running and only recheck thermal readings in about 10 minutes.\n" +
                "3. Answer with the kill signal you want used on the parent shell instead.\n" +
                "Reply with a number, the option text, or your own answer.")
        assertTrue(colon != null)
        assertTrue(!colon!!.options[0].label.contains("Reversible"))
        // Substantive trailing option mentioning answer is never stripped.
        assertEquals(3, colon.options.size)
        assertTrue(colon.options[2].label.contains("Answer with the kill signal"))
        // A blank-line paragraph that is NOT followed by the next
        // number is trailing report content: never carded, never lost.
        assertEquals(null, BoundedChoiceGuard.parse(
            "Which scope should I build?\n" +
                "1. **Full fix (Recommended)** - Backup, questions, and cache, all verified.\n" +
                "2. **Backup only** - Just the daily backup repair, nothing else touched.\n\n" +
                "Some explanation paragraph that ends the report instead of continuing the list.\n\n" +
                "Reply with a number."))
        // Second blank-line paragraph re-checks fences/quotes/study
        // cues (4.1-172 minor): a fenced second paragraph inside
        // option 1 must not join the option or card.
        assertEquals(null, BoundedChoiceGuard.parse(
            "Before I touch that process, your call:\n\n" +
                "1. (recommended) Kill only pid 10950, leaving the parent shell untouched.\n\n" +
                "Reversible in practice: it is a disposable filter process.\n\n" +
                "> quoted report text that is not part of the option at all here\n" +
                "2. Leave it running and only recheck thermal readings in about 10 minutes.\n" +
                "3. Kill pid 10950 and also stop its parent shell pid 32572 entirely.\n" +
                "Reply with a number, the option text, or your own answer."))
        // Two clean explanation paragraphs still card.
        val twoPara = BoundedChoiceGuard.parse(
            "Before I touch that process, your call:\n\n" +
                "1. (recommended) Kill only pid 10950, leaving the parent shell untouched.\n\n" +
                "Reversible in practice: it is a disposable filter process.\n\n" +
                "It holds no data and anything needing it respawns it on rerun.\n" +
                "2. Leave it running and only recheck thermal readings in about 10 minutes.\n" +
                "3. Kill pid 10950 and also stop its parent shell pid 32572 entirely.\n" +
                "Reply with a number, the option text, or your own answer.")
        assertTrue(twoPara != null)
        assertEquals(3, twoPara!!.options.size)
        assertTrue((twoPara.options[0].description ?: "").contains("respawns it"))
    }

    @Test fun ordinaryNumberedListIsNotGuarded() {
        assertEquals(null, BoundedChoiceGuard.parse(
            "Steps:\n1. Open settings\n2. Tap backup\n3. Check the result"))
        assertEquals(null, BoundedChoiceGuard.parse(
            "Quiz: which is correct?\n1. Alpha\n2. Beta\nReply with a number."))
        // Study question above has a cue; ensure code and quotes never guard.
        assertEquals(null, BoundedChoiceGuard.parse(
            "```\n1. A\n2. B\n```\nReply with a number"))
    }

    @Test fun exactDec23ScreenshotScopeListCardsDeterministically() {
        val parsed = BoundedChoiceGuard.parse(
            "Before I change the extension apps, the website list, or the network rules, which scope do you want?\n" +
                "1. Add the exact source, API, and image-CDN domains extracted from all seven installed " +
                "adult extension packages to the website blocklist, regenerate the rules excluding all " +
                "allowlisted IPs, and extend the owner network drops to the manga host app UID. Quetta stays " +
                "usable, Pornhub stays untouched, general manga extensions stay untouched. Reversible " +
                "on unlock. (recommended)\n" +
                "2. Add those domains and also add the seven adult extension packages to the guard lock list " +
                "so they suspend while locked and unsuspend on unlock.\n" +
                "3. Also suspend the manga host app behind these screenshots while locked, after I identify its " +
                "exact package. This blocks all manga and anime in that app while locked, including " +
                "non-adult sources.\n" +
                "4. Leave extensions alone and keep only the current domain blocking.\n" +
                "Reply with a number, the option text, or your own answer.")
        assertTrue(parsed != null)
        assertEquals(4, parsed!!.options.size)
        assertTrue(parsed.options[0].recommended)
        assertTrue(parsed.options[0].label.length <= 80)
        assertTrue(parsed.options[0].description!!.contains("image-CDN"))
        assertTrue(parsed.options[0].description!!.contains("Reversible on unlock"))
        assertTrue(parsed.question.contains("which scope"))
        val call = BoundedChoiceGuard.syntheticCall(parsed, "ask-1")
        assertEquals("ask_user", call.name)
        assertTrue(call.argumentsJson.contains("image-CDN"))
        assertTrue(call.argumentsJson.contains("recommended"))
    }

    @Test fun priorScreenshotVariantCards() {
        val parsed = BoundedChoiceGuard.parse(
            "Before I change the extension packages, app list, website list, or guard script, which scope do you want?\n" +
                "1. Add the exact source domains extracted from those seven installed extension packages to " +
                "the website blocklist only, regenerate the hosts and network rules, and apply now while locked. " +
                "Komikku stays locked, Quetta stays usable, general manga extensions stay untouched, " +
                "Pornhub stays untouched. Reversible on unlock. (recommended)\n" +
                "2. Do option 1 plus add the seven adult extension packages to the guard lock list so they suspend " +
                "while locked and unsuspend on unlock.\n" +
                "3. Also suspend the host manga/anime app behind that screenshot while locked, after I " +
                "identify its exact package. This blocks all manga and anime in that app while locked, including " +
                "non-adult sources. Reversible on unlock.\n" +
                "4. Do nothing to extensions and rely only on the existing Komikku lock.\n" +
                "Reply with a number, the option text, or your own answer.")
        assertTrue(parsed != null)
        assertEquals(4, parsed!!.options.size)
        assertTrue(parsed.options[0].recommended)
    }

    @Test fun uncertainListRepromptsOnceThenRelaxedParseCardsRepeat() {
        val text = "Which approach?\n1. Fast path\n2. Safe path\nReply with a number."
        assertEquals(null, BoundedChoiceGuard.parse(text))
        assertTrue(BoundedChoiceGuard.isUncertain(text))
        val relaxed = BoundedChoiceGuard.parseRelaxed(text)
        assertTrue(relaxed != null)
        assertEquals(listOf("Fast path", "Safe path"), relaxed!!.options.map { it.label })
    }

    @Test fun explicitMultiSelectAndCustomFooterParse() {
        val parsed = BoundedChoiceGuard.parse(
            "Which scopes should I apply? Select all that apply.\n" +
                "1. **Domains** - Add every extracted source and image domain to the blocklist now.\n" +
                "2. **Packages** - Suspend every adult extension package while the guard is locked.\n" +
                "Reply with a number, the option text, or your own answer.")
        assertTrue(parsed != null)
        assertTrue(parsed!!.multiSelect)
    }

    @Test fun malformedFieldVariantsNormalizeBeforeOriginalCard() {
        val args = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"question":"Which?","options":[
              {"label":"Keep","descriptiondelta":"Leave rules as they are","recommended*":true},
              {"label":"Change","description":"Apply the fix","recommended*":false}],
             "recommended*":["Keep"]}""",
        ) as kotlinx.serialization.json.JsonObject
        val rich = AskUserOptions.parseRich(args["options"])
        assertEquals("Leave rules as they are", rich[0].description)
        assertTrue(rich[0].recommended)
        assertEquals(false, rich[1].recommended)
        assertEquals(listOf("Keep"), AskUserOptions.parseRecommended(args))
    }

    // Exact device case (2026-12-23): bounded choice presented as a
    // numbered text list, card fallback did not fire.
    private val exactChoice =
        "Before I change anything else, which option should I take?\n" +
            "1. Remove only `codeberg.org`, `komikku-app.github.io`, and " +
            "`static.cloudflareinsights.com` from `/data/adb/study-guard/blocked-websites.txt`, " +
            "regenerate, and re-apply. All gooner domains, Pornhub exclusion, app locks, and " +
            "Quetta usability stay untouched. Reversible: yes, by re-adding those three lines. (recommended)\n" +
            "2. Remove those three general hosts and also drop IP-address drops entirely, keeping " +
            "only hosts, wire-format DNS, prefs, and command-line layers. This eliminates " +
            "shared-IP breakage completely, but Quetta may load blocked sites again through its " +
            "built-in resolver.\n" +
            "3. Leave everything unchanged.\n" +
            "Reply with a number, the option text, or your own answer."

    @Test fun exactDec23ChoiceCardsWithRecommendedAndDescriptions() {
        val parsed = BoundedChoiceGuard.parse(exactChoice)
        assertTrue(parsed != null)
        assertEquals(3, parsed!!.options.size)
        assertEquals("Before I change anything else, which option should I take?", parsed.question)
        assertTrue(parsed.options[0].recommended)
        assertEquals(false, parsed.options[1].recommended)
        assertTrue(parsed.options[0].description!!.contains("codeberg.org"))
        assertTrue(parsed.options[0].description!!.contains("Pornhub exclusion"))
        assertTrue(parsed.options[0].description!!.contains("Reversible: yes"))
        assertTrue(parsed.options[1].description!!.contains("shared-IP breakage"))
        assertEquals("Leave everything unchanged.", parsed.options[2].label)
        assertEquals("", parsed.preamble)
        // Synthetic call carries the card; custom answer stays allowed
        // by the original ask_user semantics (no restriction is set).
        val call = BoundedChoiceGuard.syntheticCall(parsed, "ask-exact")
        assertEquals("ask_user", call.name)
        assertTrue(call.argumentsJson.contains("recommended"))
        assertTrue(!call.argumentsJson.contains("allow_custom"))
    }

    @Test fun precedingReportWithCodeFenceDoesNotBlockTrailingChoice() {
        val text = "Verified the current rules first:\n" +
            "```\n$ grep -c . blocked-websites.txt\n1. not an option\n```\n\n" +
            exactChoice
        val parsed = BoundedChoiceGuard.parse(text)
        assertTrue(parsed != null)
        assertEquals(3, parsed!!.options.size)
        assertTrue(parsed.options[0].recommended)
        assertEquals("Before I change anything else, which option should I take?", parsed.question)
        // The report is preserved beside the card, not discarded.
        assertTrue(parsed.preamble.contains("Verified the current rules"))
        assertTrue(parsed.preamble.contains("```"))
    }

    @Test fun precedingReportWithQuoteDoesNotBlockTrailingChoice() {
        val text = "Earlier note:\n" +
            "> 1. quoted line, not an option\n" +
            "> keep the locks as they are\n\n" +
            exactChoice
        val parsed = BoundedChoiceGuard.parse(text)
        assertTrue(parsed != null)
        assertEquals(3, parsed!!.options.size)
        assertTrue(parsed.preamble.contains("> keep the locks"))
    }

    @Test fun precedingStepListIsPreambleNotTheChoice() {
        val parsed = BoundedChoiceGuard.parse(
            "Done so far:\n1. Built the rules\n2. Verified them on device\n\n" + exactChoice)
        assertTrue(parsed != null)
        assertEquals(3, parsed!!.options.size)
        assertTrue(parsed.preamble.contains("Verified them on device"))
    }

    @Test fun fenceQuoteOrStudyInsideChoiceSectionStillRejected() {
        // Inline fence inside an option.
        assertEquals(null, BoundedChoiceGuard.parse(
            "Which option should I take?\n" +
                "1. Run ```rm rules``` and then verify the whole scope carefully afterwards\n" +
                "2. Leave everything exactly as it is and verify it later on instead\n" +
                "Reply with a number."))
        // Fence after the list: content the card would discard.
        assertEquals(null, BoundedChoiceGuard.parse(
            exactChoice + "\n\n```\n$ some command\n```"))
        // Study shape in the choice section itself.
        assertEquals(null, BoundedChoiceGuard.parse(
            "Quiz: which is correct?\n" +
                "1. Alpha, with a long explanation of the first scope option here\n" +
                "2. Beta, with a long explanation of the second scope option here\n" +
                "Reply with a number."))
        // Report text after the choice: not a final ask, never carded.
        assertEquals(null, BoundedChoiceGuard.parse(
            exactChoice + "\n\nAlso I changed three other files; here is the full report."))
    }

    // Second device case (2026-12-23 12:40): bounded choice after a
    // report paragraph again stayed a text list on the shipped build.
    private val secondChoice =
        "Before I make any further change, which option should I take?\n\n" +
            "1. Leave the current owner-only rules unchanged and you retest fmhy, " +
            "retrogametalk, and WeebCentral in Quetta plus one Wotaku-listed site " +
            "in AnimeTail (recommended)\n" +
            "2. Remove IP-address drops entirely, keeping only hosts, wire-format DNS, " +
            "prefs, and command-line layers. This guarantees no shared-IP breakage, " +
            "but Quetta may load blocked sites again through its built-in resolver.\n" +
            "3. Also block owner UDP 443 while locked to close the QUIC path. " +
            "This can slow or break HTTP/3 sites until they fall back to TCP.\n\n" +
            "Reply with a number, the option text, or your own answer."

    @Test fun secondDec23ChoiceCardsAfterReportParagraph() {
        val text = "...happened. They do not prove what the browser displayed.\n\n" +
            secondChoice
        val parsed = BoundedChoiceGuard.parse(text)
        assertTrue(parsed != null)
        assertEquals(3, parsed!!.options.size)
        assertEquals(
            "Before I make any further change, which option should I take?",
            parsed.question,
        )
        assertTrue(parsed.options[0].recommended)
        assertEquals(false, parsed.options[1].recommended)
        assertEquals(false, parsed.options[2].recommended)
        assertTrue(parsed.options[0].description!!.contains("WeebCentral"))
        assertTrue(parsed.options[1].description!!.contains("shared-IP breakage"))
        assertTrue(parsed.options[2].description!!.contains("QUIC path"))
        assertTrue(parsed.preamble.contains("do not prove what the browser displayed"))
    }

    @Test fun secondChoiceCardsAfterLongerReportWithFenceQuoteAndSteps() {
        val text = "Verified the owner-only rules on device:\n" +
            "1. Loaded the current rule set\n" +
            "2. Retested the blocked hosts\n" +
            "```\n$ iptables -S OUTPUT | head\n1. not an option\n```\n" +
            "> earlier note: keep the locks as they are\n\n" +
            "The checks passed and the block page happened. " +
            "They do not prove what the browser displayed.\n\n" +
            secondChoice
        val parsed = BoundedChoiceGuard.parse(text)
        assertTrue(parsed != null)
        assertEquals(3, parsed!!.options.size)
        assertTrue(parsed.options[0].recommended)
        assertTrue(parsed.preamble.contains("Verified the owner-only rules"))
        assertTrue(parsed.preamble.contains("```"))
        assertTrue(parsed.preamble.contains("> earlier note"))
    }

    @Test fun choiceCardsBesideTodoAndReadOnlyCallsOnly() {
        // No calls, final todo_write, and read-only calls cannot enact
        // an option, so the posed question is still pending.
        assertTrue(BoundedChoiceGuard.eligibleBesideCalls(emptyList()))
        assertTrue(BoundedChoiceGuard.eligibleBesideCalls(
            listOf("todo_write" to false)))
        assertTrue(BoundedChoiceGuard.eligibleBesideCalls(
            listOf("read_file" to true, "todo_write" to false)))
        // A mutating or unknown call means the model is already
        // acting; narration beside it never cards.
        assertEquals(false, BoundedChoiceGuard.eligibleBesideCalls(
            listOf("shell" to false)))
        assertEquals(false, BoundedChoiceGuard.eligibleBesideCalls(
            listOf("read_file" to true, "edit_file" to false)))
        assertEquals(false, BoundedChoiceGuard.eligibleBesideCalls(
            listOf("invented_tool" to false)))
    }

    @Test fun statusRecapListWithoutChooseCueIsNotGuarded() {
        assertEquals(null, BoundedChoiceGuard.parse(
            "Completed:\n1. Backup verified on device\n2. Questions carded in chat\n3. Cache identity recorded"))
        assertEquals(null, BoundedChoiceGuard.parse(
            "> 1. Quoted option with a long explanation that would otherwise look like a scope choice\n" +
                "> 2. Another quoted option with a long explanation for the reader\nReply with a number."))
    }

    @Test fun deviceReportDumpCardsAreRejectedVanillaOtherwise() {
        // Three looping device cards (4.1-78): heading, report-paragraph
        // options. Minimal check rejects; vanilla choices card as-is.
        val dump = listOf(
            AskUserOption("Search optimization",
                "acknowledged. No new online search was needed for this step, because " +
                    "package installation was verified directly with the package manager, " +
                    "which is authoritative for installed packages.", true),
            AskUserOption("No silent turn",
                "acknowledged. This turn is reported in full above with every element " +
                    "addressed and nothing left silent or unanswered for the user here."),
        )
        for (heading in listOf(
            "**Worldbook items in this turn**",
            "**Worldbook items in this turn, each addressed**",
            "**Worldbook entries in this turn, each addressed**",
        )) assertTrue(askUserReportDumpRejection(heading, dump) != null)
        // Vanilla: short options, imperative prompt, free-text ask pass.
        assertEquals(null, askUserReportDumpRejection(
            "Which scope should I build?",
            listOf(AskUserOption("Full fix"), AskUserOption("Backup only"))))
        assertEquals(null, askUserReportDumpRejection(
            "Choose the update channel",
            listOf(AskUserOption("Stable"), AskUserOption("Beta"))))
        assertEquals(null, askUserReportDumpRejection(
            "What should the new chat be called?", emptyList()))
        // Long explanation under a real question still cards (vanilla).
        assertEquals(null, askUserReportDumpRejection(
            "Should I continue with the migration?",
            listOf(AskUserOption("Continue", "x".repeat(300)), AskUserOption("Stop"))))
    }

    @Test fun secondConsecutiveReportDumpGetsTheHardStop() {
        val dump = listOf(AskUserOption("Search optimization", "x".repeat(250)))
        val first = askUserReportDumpRejection("**Worldbook items in this turn**", dump)
        assertTrue(first!!.contains("Report it in text"))
        val second = askUserReportDumpRejection(
            "**Worldbook items in this turn**", dump, priorRejections = 1)
        assertTrue(second!!.contains("Do not call ask_user again this turn"))
        assertTrue(second.contains("finish in plain text"))
        // A corrected genuine concise question after a rejection still cards.
        assertEquals(null, askUserReportDumpRejection(
            "Which scope should I build?",
            listOf(AskUserOption("Full fix"), AskUserOption("Backup only")),
            priorRejections = 1))
    }

    @Test fun syntheticChecklistDumpDoesNotCardGenuineChoiceStillDoes() {
        // Gemini line review (4.1-79): a trailing report checklist that
        // merely contains a choose cue must not become a synthetic
        // card skipping the report-dump check.
        val checklist = "**Worldbook items in this turn**\n" +
            "1. **Search optimization** - acknowledged. No new online search was needed " +
            "for this step, because package installation was verified directly with the " +
            "package manager, which is authoritative for installed packages, and the " +
            "broader website searches were already done in prior turns.\n" +
            "2. **Address every element** - acknowledged. This turn contained only " +
            "worldbook entries, with no attachments and no new task beyond the " +
            "verification reported in full above, and each entry is named here so " +
            "that nothing is skipped or left silent.\n" +
            "Reply with a number to select."
        assertEquals(null, BoundedChoiceGuard.parse(checklist))
        assertEquals(null, BoundedChoiceGuard.parseRelaxed(checklist))
        // Genuine pinned device choice still cards.
        assertTrue(BoundedChoiceGuard.parse(exactChoice) != null)
    }

    @Test fun syntheticCallEmitsVanillaStringOptions() {
        val parsed = BoundedChoiceGuard.parse(exactChoice)!!
        val call = BoundedChoiceGuard.syntheticCall(parsed, "ask-vanilla")
        val args = Json.parseToJsonElement(call.argumentsJson) as kotlinx.serialization.json.JsonObject
        val options = args["options"] as kotlinx.serialization.json.JsonArray
        // Vanilla shape: every option a plain string, no rich objects
        // teaching the model the legacy form in history.
        assertTrue(options.all { it is kotlinx.serialization.json.JsonPrimitive && it.isString })
        assertTrue(!call.argumentsJson.contains("\"label\""))
        assertTrue(!call.argumentsJson.contains("\"description\""))
        // Essential description folds into the string; recommended
        // rides the vanilla top-level field.
        assertTrue(call.argumentsJson.contains("codeberg.org"))
        assertTrue(call.argumentsJson.contains(" — "))
        assertEquals(
            listOf("1"),
            (args["recommended"] as kotlinx.serialization.json.JsonArray)
                .map { (it as kotlinx.serialization.json.JsonPrimitive).content },
        )
    }
}
