package utils

import com.bot.commands.slash.nsfw.R34SlashCommand
import com.bot.utils.R34Utils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class R34UtilsTest {

    @Test
    fun testBuildXXUrlUsesHttpsPreservesMultiTagSeparatorsAndEncodesSpecialChars() {
        val url = R34Utils.buildXXUrl(" fox  tag&one #two [three] \"four\" ", null, null)
        assertEquals(
            "https://api.rule34.xxx/index.php?page=dapi&s=post&q=index&limit=200&tags=fox+tag%26one+%23two+%5Bthree%5D+%22four%22",
            url
        )
        assertFalse(url.contains("%2B"))
    }

    @Test
    fun testBuildXXUrlOmitsCredentialsWhenNullOrBlankAndIncludesWhenBothPresent() {
        val base = "https://api.rule34.xxx/index.php?page=dapi&s=post&q=index&limit=200&tags=fox+wolf"
        assertEquals(base, R34Utils.buildXXUrl("fox+wolf", null, null))
        assertEquals(base, R34Utils.buildXXUrl("fox+wolf", "key", null))
        assertEquals(base, R34Utils.buildXXUrl("fox+wolf", null, "123"))
        assertEquals(base, R34Utils.buildXXUrl("fox+wolf", "   ", "123"))
        assertEquals(base, R34Utils.buildXXUrl("fox+wolf", "key", ""))

        val withCreds = R34Utils.buildXXUrl("fox+wolf", "my&key+1", "user#42")
        assertEquals(
            "$base&api_key=my%26key%2B1&user_id=user%2342",
            withCreds
        )
    }

    @Test
    fun testBuildBooruUrlUsesHttpsEncodesSpecialCharsAndPreservesPlus() {
        val url = R34Utils.buildBooruUrl("fox tag&one+order:score #two")
        assertEquals(
            "https://yande.re/post.xml?limit=200&tags=fox+tag%26one+order%3Ascore+%23two",
            url
        )
        assertTrue(url.startsWith("https://yande.re/"))
    }

    @Test
    fun testBuildPahealUrlRejectsTraversalAndEmptyInput() {
        assertNull(R34Utils.buildPahealUrl(""))
        assertNull(R34Utils.buildPahealUrl("   "))
        assertNull(R34Utils.buildPahealUrl("."))
        assertNull(R34Utils.buildPahealUrl(".."))
        assertNull(R34Utils.buildPahealUrl("../foo"))
        assertNull(R34Utils.buildPahealUrl("foo/.."))
        assertNull(R34Utils.buildPahealUrl("%2e%2e"))
        assertNull(R34Utils.buildPahealUrl("%2E%2E%2Fsecret"))
    }

    @Test
    fun testBuildPahealUrlEncodesSpecialCharsAndSpacesAsPercent20() {
        assertEquals(
            "https://rule34.paheal.net/rss/images/red%20fox/1",
            R34Utils.buildPahealUrl(" red  fox ")
        )
        assertEquals(
            "https://rule34.paheal.net/rss/images/a%2Fb%3Fc%23d%20tag/1",
            R34Utils.buildPahealUrl("a/b?c#d tag")
        )
    }

    @Test
    fun testBuildPahealUrlRejectsMoreThanThreeTags() {
        assertEquals(
            "https://rule34.paheal.net/rss/images/a%20b%20c/1",
            R34Utils.buildPahealUrl("a b c")
        )
        assertNull(R34Utils.buildPahealUrl("a b c d"))
        assertNull(R34Utils.buildPahealUrl("a+b+c+d"))
    }

    @Test
    fun testBuildAutocompleteUrlUsesHttpsAndEncodesSpecialChars() {
        val url = R34Utils.buildAutocompleteUrl("red fox&co#1[2]")
        assertEquals(
            "https://ac.rule34.xxx/autocomplete.php?q=red+fox%26co%231%5B2%5D",
            url
        )
    }

    @Test
    fun testToChoicesCapsAt25AndTruncatesNameAndValueTo100() {
        val longName = "n".repeat(140)
        val longValue = "v".repeat(130)
        val pairs = buildList {
            add("   " to "ignored")
            add("ignored" to "")
            add(longName to longValue)
            repeat(30) { index ->
                add("label-$index" to "value-$index")
            }
        }

        val choices = R34SlashCommand.toChoices(pairs)
        assertEquals(25, choices.size)
        assertEquals(100, choices[0].name.length)
        assertEquals(100, choices[0].asString.length)
        assertEquals("n".repeat(100), choices[0].name)
        assertEquals("v".repeat(100), choices[0].asString)
        assertEquals("label-0", choices[1].name)
        assertEquals("value-0", choices[1].asString)
        assertEquals("label-23", choices[24].name)
        assertEquals("value-23", choices[24].asString)
    }
}
