package voice

import com.bot.commands.traditional.BaseCommand
import com.bot.commands.traditional.VoiceCommand
import com.bot.commands.traditional.voice.DefaultVolumeCommand
import com.bot.commands.traditional.voice.VolumeCommand
import com.bot.db.GuildDAO
import com.bot.db.models.OauthConfig
import com.bot.metrics.MetricsManager
import com.bot.models.enums.RepeatMode
import com.bot.utils.FormattingUtils
import com.bot.voice.GuildVoiceConnection
import com.bot.voice.GuildVoiceProvider
import com.bot.voice.LavaLinkClient
import com.bot.voice.QueuedAudioTrack
import com.bot.voice.TrackProvider
import com.jagrosh.jdautilities.command.CommandClient
import com.jagrosh.jdautilities.command.CommandEvent
import dev.arbjerg.lavalink.client.LavalinkNode
import dev.arbjerg.lavalink.client.Link
import dev.arbjerg.lavalink.client.loadbalancing.VoiceRegion
import dev.arbjerg.lavalink.client.player.PlayerUpdateBuilder
import dev.arbjerg.lavalink.client.player.Track
import dev.arbjerg.lavalink.protocol.v4.TrackInfo
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.Permission
import net.dv8tion.jda.api.components.MessageTopLevelComponent
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.GuildVoiceState
import net.dv8tion.jda.api.entities.MessageEmbed
import net.dv8tion.jda.api.entities.SelfMember
import net.dv8tion.jda.api.entities.channel.concrete.StageChannel
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion
import net.dv8tion.jda.api.managers.DirectAudioController
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction
import org.apache.log4j.Logger
import org.junit.Assert.assertSame
import org.junit.Test
import org.mockito.Mockito
import org.mockito.Mockito.CALLS_REAL_METHODS
import org.mockito.Mockito.any
import org.mockito.Mockito.anyInt
import org.mockito.Mockito.anyLong
import org.mockito.Mockito.anyString
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import reactor.core.Disposable
import java.lang.reflect.Field

class Cluster2VoiceFixesTest {

    private fun setField(target: Any, name: String, value: Any?, owner: Class<*> = target.javaClass) {
        val field: Field = owner.getDeclaredField(name)
        field.isAccessible = true
        field.set(target, value)
    }

    private fun newConnectionFixture(guildId: Long = 123L): Triple<GuildVoiceConnection, LavaLinkClient, Guild> {
        val conn = mock(GuildVoiceConnection::class.java, CALLS_REAL_METHODS)
        val guild = mock(Guild::class.java)
        val selfMember = mock(SelfMember::class.java)
        val voiceState = mock(GuildVoiceState::class.java)
        val lavalink = mock(LavaLinkClient::class.java)
        val metrics = mock(MetricsManager::class.java)
        val logger = mock(Logger::class.java)

        `when`(guild.idLong).thenReturn(guildId)
        `when`(guild.id).thenReturn(guildId.toString())
        `when`(guild.selfMember).thenReturn(selfMember)
        `when`(selfMember.voiceState).thenReturn(voiceState)

        setField(conn, "guild", guild, GuildVoiceConnection::class.java)
        setField(conn, "lavalink", lavalink, GuildVoiceConnection::class.java)
        setField(conn, "metricsManager", metrics, GuildVoiceConnection::class.java)
        setField(conn, "logger", logger, GuildVoiceConnection::class.java)
        setField(conn, "trackProvider", TrackProvider(), GuildVoiceConnection::class.java)
        setField(conn, "volume", 100, GuildVoiceConnection::class.java)
        setField(conn, "loginReqProvider", "__never_match__", GuildVoiceConnection::class.java)
        setField(conn, "loginReqRegex", Regex("(?!)"), GuildVoiceConnection::class.java)
        return Triple(conn, lavalink, guild)
    }

    private fun mockQueuedTrack(title: String, uri: String, lengthMs: Long = 10_000L): Pair<QueuedAudioTrack, Track> {
        val track = mock(Track::class.java)
        val info = mock(TrackInfo::class.java)
        `when`(track.info).thenReturn(info)
        `when`(info.title).thenReturn(title)
        `when`(info.uri).thenReturn(uri)
        `when`(info.sourceName).thenReturn("youtube")
        `when`(info.length).thenReturn(lengthMs)
        return QueuedAudioTrack(track, "tester", 1L) to track
    }

    @Test
    fun testPlayTrackSetsTrackBeforePositionAndClampsAndNeverBlocks() {
        val (conn, lavalink, _) = newConnectionFixture(guildId = 77L)
        val link = mock(Link::class.java)
        val builder = mock(PlayerUpdateBuilder::class.java)
        val disposable = mock(Disposable::class.java)
        val (queued, track) = mockQueuedTrack("Song", "https://example.com/song", lengthMs = 10_000L)

        `when`(lavalink.getLink(77L, null)).thenReturn(link)
        `when`(link.createOrUpdatePlayer()).thenReturn(builder)
        `when`(builder.setVolume(anyInt())).thenReturn(builder)
        `when`(builder.setTrack(track)).thenReturn(builder)
        `when`(builder.setPosition(anyLong())).thenReturn(builder)
        doReturn(disposable).`when`(builder).subscribe(any(), any())

        // Normal start position: setTrack MUST precede setPosition on the single PlayerUpdateBuilder
        conn.playTrack(queued, startPosition = 5_000L)
        val order = inOrder(builder)
        order.verify(builder).setVolume(100)
        order.verify(builder).setTrack(track)
        order.verify(builder).setPosition(5_000L)
        verify(builder, never()).block()

        // Negative position clamps to 0L
        conn.playTrack(queued, startPosition = -5L)
        verify(builder).setPosition(0L)

        // Position past length clamps to track length (10_000L)
        conn.playTrack(queued, startPosition = 99_999L)
        verify(builder).setPosition(10_000L)

        verify(builder, never()).block()
    }

    @Test
    fun testGetCurrentVoiceChannelAndJoinStageChannel() {
        val (conn, _, guild) = newConnectionFixture(guildId = 88L)
        val selfMember = guild.selfMember
        val voiceState = selfMember.voiceState!!
        val stageChannel = mock(
            StageChannel::class.java,
            Mockito.withSettings().extraInterfaces(AudioChannelUnion::class.java)
        )
        val jda = mock(JDA::class.java)
        val audioController = mock(DirectAudioController::class.java)
        val guildDAO = mock(GuildDAO::class.java)

        `when`(voiceState.channel).thenReturn(stageChannel as AudioChannelUnion)
        assertSame(stageChannel, conn.getCurrentVoiceChannel())

        // Prepare joinChannel on StageChannel: do NOT grant VOICE_SPEAK
        `when`(voiceState.channel).thenReturn(null)
        `when`(stageChannel.guild).thenReturn(guild)
        `when`(stageChannel.jda).thenReturn(jda)
        `when`(stageChannel.userLimit).thenReturn(0)
        `when`(jda.directAudioController).thenReturn(audioController)
        `when`(selfMember.hasPermission(stageChannel, Permission.VIEW_CHANNEL)).thenReturn(true)
        `when`(selfMember.hasPermission(stageChannel, Permission.VOICE_CONNECT)).thenReturn(true)
        `when`(selfMember.hasPermission(stageChannel, Permission.VOICE_SPEAK)).thenReturn(false)

        conn.region = VoiceRegion.US_EAST
        conn.oauthConfig = mock(OauthConfig::class.java)

        Mockito.mockStatic(GuildDAO::class.java).use { mockedGuildDAO ->
            mockedGuildDAO.`when`<GuildDAO> { GuildDAO.getInstance() }.thenReturn(guildDAO)
            conn.joinChannel(stageChannel)
        }

        verify(audioController).connect(stageChannel)
        verify(selfMember, never()).hasPermission(stageChannel, Permission.VOICE_SPEAK)
        verify(guildDAO).updateLastVoiceConnectTime("88")
    }

    @Test
    fun testSendNowPlayingUpdatePermissions() {
        val (conn, lavalink, guild) = newConnectionFixture(guildId = 55L)
        val selfMember = guild.selfMember
        val textChannel = mock(GuildMessageChannel::class.java)
        val link = mock(Link::class.java)
        val node = mock(LavalinkNode::class.java)
        val embed = mock(MessageEmbed::class.java)
        val createAction = mock(MessageCreateAction::class.java)
        val (queued, _) = mockQueuedTrack("NP Track", "https://example.com/np")

        val trackProvider = TrackProvider()
        trackProvider.addTrack(queued)
        setField(conn, "trackProvider", trackProvider, GuildVoiceConnection::class.java)
        conn.lastTextChannel = textChannel

        `when`(lavalink.getLink(55L, null)).thenReturn(link)
        `when`(link.node).thenReturn(node)
        `when`(node.name).thenReturn("test-node")

        Mockito.mockStatic(FormattingUtils::class.java).use { mockedFmt ->
            mockedFmt.`when`<MessageEmbed> {
                FormattingUtils.getAudioTrackEmbed(queued, 100, RepeatMode.REPEAT_NONE, false, "test-node")
            }.thenReturn(embed)

            // Case 1: cannot talk -> return silently
            `when`(textChannel.canTalk()).thenReturn(false)
            conn.sendNowPlayingUpdate("")
            verify(textChannel, never()).history
            verify(textChannel, never()).sendMessageEmbeds(embed)

            // Case 2: can talk, lacks MESSAGE_EMBED_LINKS -> return silently
            `when`(textChannel.canTalk()).thenReturn(true)
            `when`(selfMember.hasPermission(textChannel, Permission.MESSAGE_EMBED_LINKS)).thenReturn(false)
            conn.sendNowPlayingUpdate("")
            verify(textChannel, never()).history
            verify(textChannel, never()).sendMessageEmbeds(embed)

            // Case 3: can talk + MESSAGE_EMBED_LINKS, lacks MESSAGE_HISTORY -> send embed directly without history
            `when`(selfMember.hasPermission(textChannel, Permission.MESSAGE_EMBED_LINKS)).thenReturn(true)
            `when`(selfMember.hasPermission(textChannel, Permission.MESSAGE_HISTORY)).thenReturn(false)
            `when`(textChannel.sendMessageEmbeds(embed)).thenReturn(createAction)
            `when`(createAction.addComponents(any(MessageTopLevelComponent::class.java))).thenReturn(createAction)
            `when`(createAction.addContent(anyString())).thenReturn(createAction)

            conn.sendNowPlayingUpdate("")
            verify(textChannel, never()).history
            verify(textChannel).sendMessageEmbeds(embed)
        }
    }

    @Test
    fun testVolumeAndDefaultVolumeCommandsHandleEmptyAndWhitespaceArgs() {
        // VolumeCommand
        val volumeCommand = mock(VolumeCommand::class.java, CALLS_REAL_METHODS)
        val provider = mock(GuildVoiceProvider::class.java)
        val conn = mock(GuildVoiceConnection::class.java)
        val event = mock(CommandEvent::class.java)
        val guild = mock(Guild::class.java)

        setField(volumeCommand, "guildVoiceProvider", provider, VoiceCommand::class.java)
        `when`(event.guild).thenReturn(guild)
        `when`(guild.idLong).thenReturn(11L)
        `when`(guild.id).thenReturn("11")
        `when`(provider.getGuildVoiceConnection(11L)).thenReturn(conn)
        `when`(conn.isConnected()).thenReturn(true)
        `when`(conn.getVolume()).thenReturn(50)

        val execVolume = VolumeCommand::class.java.getDeclaredMethod("executeCommand", CommandEvent::class.java)
        execVolume.isAccessible = true

        `when`(event.args).thenReturn("")
        execVolume.invoke(volumeCommand, event)
        `when`(event.args).thenReturn("   ")
        execVolume.invoke(volumeCommand, event)

        verify(event, times(2)).replyWarning(anyString())
        verify(conn, never()).setVolume(anyInt())

        // DefaultVolumeCommand
        val defaultVolumeCommand = mock(DefaultVolumeCommand::class.java, CALLS_REAL_METHODS)
        val guildDAO = mock(GuildDAO::class.java)
        val client = mock(CommandClient::class.java)
        setField(defaultVolumeCommand, "guildDAO", guildDAO, BaseCommand::class.java)
        `when`(event.client).thenReturn(client)
        `when`(client.warning).thenReturn("!")

        val execDefault = DefaultVolumeCommand::class.java.getDeclaredMethod("executeCommand", CommandEvent::class.java)
        execDefault.isAccessible = true

        `when`(event.args).thenReturn("")
        execDefault.invoke(defaultVolumeCommand, event)
        `when`(event.args).thenReturn("   ")
        execDefault.invoke(defaultVolumeCommand, event)

        verify(event, times(2)).reply("! You must enter a volume between 0 and 200")
        verify(guildDAO, never()).updateGuildVolume(anyString(), anyInt())
    }
}
