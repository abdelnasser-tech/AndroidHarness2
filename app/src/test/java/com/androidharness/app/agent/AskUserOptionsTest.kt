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

    @Test fun statusRecapListWithoutChooseCueIsNotGuarded() {
        assertEquals(null, BoundedChoiceGuard.parse(
            "Completed:\n1. Backup verified on device\n2. Questions carded in chat\n3. Cache identity recorded"))
        assertEquals(null, BoundedChoiceGuard.parse(
            "> 1. Quoted option with a long explanation that would otherwise look like a scope choice\n" +
                "> 2. Another quoted option with a long explanation for the reader\nReply with a number."))
    }
}
