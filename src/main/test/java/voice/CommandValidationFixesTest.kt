package voice

import com.bot.commands.slash.reddit.RedditSlashCommand
import com.bot.commands.traditional.voice.PlayCommand
import com.bot.exceptions.InvalidInputException
import com.bot.models.enums.RepeatMode
import com.bot.utils.VoiceUtils
import com.bot.voice.TrackProvider
import net.dean.jraw.models.SubredditSort
import net.dean.jraw.models.TimePeriod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CommandValidationFixesTest {

    @Test
    fun testPlayCommandFormatLoadingMessageTruncatesLongInput() {
        val hugeInput = "a".repeat(2500) + "\nsecond line"
        val formatted = PlayCommand.formatLoadingMessage(hugeInput)
        assertTrue("Expected length <= 2000, got ${formatted.length}", formatted.length <= 2000)
        assertTrue(formatted.endsWith("...]`"))

        assertEquals("\u231A Loading... `[never gonna give you up]`", PlayCommand.formatLoadingMessage("never gonna give you up"))
    }

    @Test
    fun testRedditSlashCommandParsesSortAndTimePeriodSafely() {
        assertEquals(SubredditSort.HOT, RedditSlashCommand.parseSort("hot"))
        assertEquals(SubredditSort.TOP, RedditSlashCommand.parseSort(" TOP "))
        assertNull(RedditSlashCommand.parseSort("sex"))

        assertEquals(TimePeriod.WEEK, RedditSlashCommand.parseTimePeriod("week"))
        assertEquals(TimePeriod.ALL, RedditSlashCommand.parseTimePeriod("ALL"))
        assertNull(RedditSlashCommand.parseTimePeriod("forever"))
    }

    @Test
    fun testVoiceUtilsParseSeekPosValidAndInvalidInputs() {
        assertEquals(90_000L, VoiceUtils.parseSeekPos("1:30"))
        assertEquals(9_260_000L, VoiceUtils.parseSeekPos("2:34:20"))
        assertEquals(-15_000L, VoiceUtils.parseSeekPos("-15"))

        val invalidInputs = listOf("", "   ", "-", "1m30s", "1:abc", "1:-30", "1:2:3:4")
        for (bad in invalidInputs) {
            try {
                VoiceUtils.parseSeekPos(bad)
                fail("Expected InvalidInputException for '$bad'")
            } catch (_: InvalidInputException) {
                // expected
            }
        }
    }

    @Test
    fun testTrackProviderRepeatAllHandlesNullNowPlaying() {
        val provider = TrackProvider()
        provider.setRepeatMode(RepeatMode.REPEAT_ALL)
        assertNull(provider.nextTrack(false))
        assertTrue(provider.getQueued().isEmpty())
    }
}
