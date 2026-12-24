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

    @Test fun deviceReportDumpCardIsRejected() {
        // Exact device card (4.1-78): heading question, report-paragraph
        // options, recommended preselected with auto-continue.
        val rejection = AskUserQualityGuard.rejection(
            "**Worldbook items in this turn**",
            listOf(
                AskUserOption(
                    "Search optimization",
                    "no new online search was needed. This was direct on-device package " +
                        "verification, with package paths treated as authoritative. The " +
                        "broader website searches were already done in prior turns.",
                    recommended = true,
                ),
                AskUserOption(
                    "Address every element",
                    "your selected option text is fully covered above, including recheck " +
                        "first, edit only if missing, syntax check, both-packages " +
                        "verification, untouched website/network rules, and reversibility " +
                        "on unlock through the APPS list.",
                ),
                AskUserOption(
                    "Mistake recurrence check",
                    "pattern key is truncated-output-misread for the APPS line. The " +
                        "existing mistake log entry covers a different pattern, so no " +
                        "duplicate entry was created. Prevention used here was a full-line " +
                        "count check for both package names, followed by direct " +
                        "suspended-state readback for the exact scenario.",
                ),
                AskUserOption(
                    "Ask-user checkpoint",
                    "this edit was already approved by your option 1 selection. No " +
                        "further settings change was made beyond re-suspending the " +
                        "already locked packages.",
                ),
            ),
        )
        assertTrue(rejection != null)
        assertTrue(rejection!!.contains("not a question"))
        assertTrue(rejection.contains("report or approval dump"))
        assertTrue(rejection.contains("put the report in your text reply"))
    }

    @Test fun conciseRealChoicePassesQualityGuard() {
        assertEquals(null, AskUserQualityGuard.rejection(
            "Which scope should I build?",
            listOf(
                AskUserOption("Full fix", "Backup, questions, and cache, all verified.", true),
                AskUserOption("Backup only", "Just the daily backup repair."),
                AskUserOption("Questions only"),
            ),
        ))
        // Imperative prompt without a question mark is still a choice.
        assertEquals(null, AskUserQualityGuard.rejection(
            "Choose the update channel",
            listOf(AskUserOption("Stable"), AskUserOption("Beta")),
        ))
        // Open-ended free-text ask with no options stays allowed.
        assertEquals(null, AskUserQualityGuard.rejection(
            "What should the new chat be called?", emptyList(),
        ))
    }

    @Test fun paragraphLabelAndLongQuestionAreRejected() {
        val label = AskUserQualityGuard.rejection(
            "Should I continue?",
            listOf(
                AskUserOption(
                    "Continue with the full migration including every package, " +
                        "every rule, and the complete verification pass afterwards",
                ),
                AskUserOption("Stop"),
            ),
        )
        assertTrue(label!!.contains("paragraph, not a short label"))
        val question = AskUserQualityGuard.rejection(
            "Should I " + "really ".repeat(60) + "continue?",
            listOf(AskUserOption("Yes"), AskUserOption("No")),
        )
        assertTrue(question!!.contains("question is"))
    }

    @Test fun secondLoopingReportCardIsRejectedAsRepeat() {
        // Second device card, same turn: reworded heading, options gain
        // "acknowledged". Quality rejects it alone, and the turn tracker
        // rejects it as a near-duplicate even if paragraphs were trimmed.
        val tracker = AskUserQualityGuard.TurnTracker()
        val first = listOf(
            AskUserOption("Search optimization", "no new online search was needed.", true),
            AskUserOption("Address every element"),
            AskUserOption("Mistake recurrence check"),
            AskUserOption("Ask-user checkpoint"),
        )
        assertEquals(null, tracker.checkAndRecord("**Worldbook items in this turn**", first))
        val second = listOf(
            AskUserOption("Search optimization acknowledged", "Search optimization acknowledged as addressed.", true),
            AskUserOption("Address every input element acknowledged"),
            AskUserOption("Mistake recurrence gate"),
            AskUserOption("Ask-user checkpoint acknowledged"),
        )
        val repeat = tracker.checkAndRecord(
            "**Worldbook items in this turn, each addressed**", second)
        assertTrue(repeat!!.contains("near-duplicate"))
        // The full second card also fails quality on its own.
        assertTrue(AskUserQualityGuard.rejection(
            "**Worldbook items in this turn, each addressed**",
            second.map { it.copy(description = (it.description ?: it.label) +
                " This was already verified on device. Nothing further changed. " +
                "The earlier selection already approved it.") },
        ) != null)
        // A genuinely different decision later in the turn still passes.
        assertEquals(null, tracker.checkAndRecord(
            "Which backup destination should I use?",
            listOf(AskUserOption("Local folder"), AskUserOption("Cloud drive")),
        ))
    }
}
