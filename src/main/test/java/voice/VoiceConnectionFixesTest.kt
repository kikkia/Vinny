package voice

import com.bot.commands.traditional.VoiceCommand
import com.bot.commands.traditional.voice.RemoveTrackCommand
import com.bot.voice.GuildVoiceConnection
import com.bot.voice.GuildVoiceProvider
import com.bot.voice.LavaLinkClient
import com.bot.voice.QueuedAudioTrack
import com.bot.voice.TrackProvider
import com.jagrosh.jdautilities.command.CommandEvent
import dev.arbjerg.lavalink.client.Link
import dev.arbjerg.lavalink.client.LinkState
import dev.arbjerg.lavalink.client.player.Track
import dev.arbjerg.lavalink.protocol.v4.TrackInfo
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.GuildVoiceState
import net.dv8tion.jda.api.entities.SelfMember
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.CALLS_REAL_METHODS
import org.mockito.Mockito.anyInt
import org.mockito.Mockito.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.lang.reflect.Field

class VoiceConnectionFixesTest {

    private fun setField(target: Any, name: String, value: Any?, owner: Class<*> = target.javaClass) {
        val field: Field = owner.getDeclaredField(name)
        field.isAccessible = true
        field.set(target, value)
    }

    private fun mockQueuedTrack(title: String, uri: String): QueuedAudioTrack {
        val track = mock(Track::class.java)
        val info = mock(TrackInfo::class.java)
        `when`(track.info).thenReturn(info)
        `when`(info.title).thenReturn(title)
        `when`(info.uri).thenReturn(uri)
        return QueuedAudioTrack(track, "tester", 1L)
    }

    private fun newConnectionFixture(
        guildId: Long = 123L
    ): Triple<GuildVoiceConnection, LavaLinkClient, GuildVoiceState> {
        val conn = mock(GuildVoiceConnection::class.java, CALLS_REAL_METHODS)
        val guild = mock(Guild::class.java)
        val selfMember = mock(SelfMember::class.java)
        val voiceState = mock(GuildVoiceState::class.java)
        val lavalink = mock(LavaLinkClient::class.java)

        `when`(guild.idLong).thenReturn(guildId)
        `when`(guild.selfMember).thenReturn(selfMember)
        `when`(selfMember.voiceState).thenReturn(voiceState)

        setField(conn, "guild", guild, GuildVoiceConnection::class.java)
        setField(conn, "lavalink", lavalink, GuildVoiceConnection::class.java)
        setField(conn, "trackProvider", TrackProvider(), GuildVoiceConnection::class.java)
        return Triple(conn, lavalink, voiceState)
    }

    @Test
    fun testRemoveTrackByURLOrSearchRemovesSingleMatchingTrackByTitleOrUri() {
        val (conn, _, _) = newConnectionFixture()
        val providerField = GuildVoiceConnection::class.java.getDeclaredField("trackProvider")
        providerField.isAccessible = true
        val trackProvider = providerField.get(conn) as TrackProvider

        val nowPlaying = mockQueuedTrack("Now Playing", "https://example.com/np")
        val dup1 = mockQueuedTrack("Same Title", "https://example.com/1")
        val dup2 = mockQueuedTrack("Same Title", "https://example.com/2")
        val byUri = mockQueuedTrack("Unique Song", "https://example.com/unique")

        trackProvider.addTrack(nowPlaying)
        trackProvider.addTrack(dup1)
        trackProvider.addTrack(dup2)
        trackProvider.addTrack(byUri)

        val removedByTitle = conn.removeTrackByURLOrSearch("Same Title")
        assertSame(dup1, removedByTitle)
        assertEquals(2, conn.getQueuedTracks().size)
        assertSame(dup2, conn.getQueuedTracks()[0])
        assertSame(byUri, conn.getQueuedTracks()[1])

        val removedByUri = conn.removeTrackByURLOrSearch("https://example.com/unique")
        assertSame(byUri, removedByUri)
        assertEquals(1, conn.getQueuedTracks().size)
        assertSame(dup2, conn.getQueuedTracks()[0])

        assertNull(conn.removeTrackByURLOrSearch("does-not-exist"))
        assertEquals(1, conn.getQueuedTracks().size)
    }

    @Test
    fun testIsConnectedChecksCachedLinkAndInAudioChannel() {
        val (conn, lavalink, voiceState) = newConnectionFixture(guildId = 42L)
        val link = mock(Link::class.java)

        `when`(lavalink.getLinkIfCached(42L)).thenReturn(null)
        `when`(voiceState.inAudioChannel()).thenReturn(true)
        assertFalse(conn.isConnected())
        verify(lavalink, never()).getLink(42L, null)

        `when`(lavalink.getLinkIfCached(42L)).thenReturn(link)
        `when`(link.state).thenReturn(LinkState.CONNECTED)
        `when`(voiceState.inAudioChannel()).thenReturn(false)
        assertFalse(conn.isConnected())

        `when`(link.state).thenReturn(LinkState.DISCONNECTED)
        `when`(voiceState.inAudioChannel()).thenReturn(true)
        assertFalse(conn.isConnected())

        `when`(link.state).thenReturn(LinkState.CONNECTED)
        `when`(voiceState.inAudioChannel()).thenReturn(true)
        assertTrue(conn.isConnected())
    }

    @Test
    fun testRemoveTrackCommandDoesNotCreateConnectionWhenIdleAndReturnsOnEmptyQueue() {
        val command = mock(RemoveTrackCommand::class.java, CALLS_REAL_METHODS)
        val provider = mock(GuildVoiceProvider::class.java)
        val event = mock(CommandEvent::class.java)
        val guild = mock(Guild::class.java)

        setField(command, "guildVoiceProvider", provider, VoiceCommand::class.java)
        `when`(event.guild).thenReturn(guild)
        `when`(guild.idLong).thenReturn(99L)
        `when`(event.args).thenReturn("1")

        // Idle guild: must not allocate a GuildVoiceConnection
        `when`(provider.getGuildVoiceConnection(99L)).thenReturn(null)
        val exec = RemoveTrackCommand::class.java.getDeclaredMethod("executeCommand", CommandEvent::class.java)
        exec.isAccessible = true
        exec.invoke(command, event)

        verify(provider).getGuildVoiceConnection(99L)
        verify(provider, never()).getGuildVoiceConnection(guild)
        verify(event).replyWarning("I am not connected to a voice channel.")

        // Connected with empty queue: must return before removeTrackAtIndex/removeTrackByURLOrSearch
        val conn = mock(GuildVoiceConnection::class.java)
        `when`(provider.getGuildVoiceConnection(99L)).thenReturn(conn)
        `when`(conn.isConnected()).thenReturn(true)
        `when`(conn.getQueuedTracks()).thenReturn(emptyList())

        exec.invoke(command, event)

        verify(event).replyWarning("What? Boi the queue is empty! I can't remove anything.")
        verify(conn, never()).removeTrackAtIndex(anyInt())
        verify(conn, never()).removeTrackByURLOrSearch(anyString() ?: "")
    }
}
