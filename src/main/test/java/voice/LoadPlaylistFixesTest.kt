package voice

import com.bot.commands.SelectMenuInteractionHandler
import com.bot.commands.control.MenuSelectControlEvent
import com.bot.commands.slash.voice.DeletePlaylistSlashCommand
import com.bot.commands.slash.voice.LoadPlaylistSlashCommand
import com.bot.db.PlaylistDAO
import com.bot.i18n.Translator
import com.bot.models.AudioTrack
import com.bot.models.Playlist
import com.bot.voice.GuildVoiceConnection
import com.bot.voice.GuildVoiceProvider
import kotlinx.coroutines.Dispatchers
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.GuildVoiceState
import net.dv8tion.jda.api.entities.Member
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.entities.User
import net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent
import net.dv8tion.jda.api.interactions.DiscordLocale
import net.dv8tion.jda.api.interactions.InteractionHook
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction
import net.dv8tion.jda.api.requests.restaction.WebhookMessageEditAction
import net.dv8tion.jda.api.requests.restaction.interactions.MessageEditCallbackAction
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.util.function.Consumer

class LoadPlaylistFixesTest {

    private fun <T> eqNonNull(value: T): T = Mockito.eq(value) ?: value

    private fun <T> anyNonNull(fallback: T): T = Mockito.any<T>() ?: fallback

    private fun <T> anyOfType(type: Class<T>, fallback: T): T = Mockito.any(type) ?: fallback

    @Test
    fun testWrongUserSelectRejectedEphemerallyWithoutDaoOrVoiceCall() {
        val playlistDAO = mock(PlaylistDAO::class.java)
        val voiceProvider = mock(GuildVoiceProvider::class.java)
        val translator = mock(Translator.BotTranslator::class.java)
        val handler = SelectMenuInteractionHandler(
            playlistDAOProvider = { playlistDAO },
            voiceProviderProvider = { voiceProvider },
            translatorProvider = { translator },
            dispatcher = Dispatchers.Unconfined
        )

        val event = mock(StringSelectInteractionEvent::class.java)
        val guild = mock(Guild::class.java)
        val member = mock(Member::class.java)
        val user = mock(User::class.java)
        val replyAction = mock(ReplyCallbackAction::class.java)

        `when`(event.isFromGuild).thenReturn(true)
        `when`(event.guild).thenReturn(guild)
        `when`(event.member).thenReturn(member)
        `when`(event.user).thenReturn(user)
        `when`(user.id).thenReturn("other-user")
        `when`(event.componentId).thenReturn("loadplaylist-owner-user")
        `when`(event.reply(anyString())).thenReturn(replyAction)
        `when`(replyAction.setEphemeral(true)).thenReturn(replyAction)

        handler.onStringSelectInteraction(event)

        verify(replyAction).setEphemeral(true)
        verify(replyAction).queue()
        verify(event, never()).deferEdit()
        verify(playlistDAO, never()).getPlaylistByIdForUserOrGuild(Mockito.anyInt(), anyString(), anyString())
        verify(voiceProvider, never()).getGuildVoiceConnection(anyOfType(Guild::class.java, guild))
    }

    @Test
    fun testValidSelectCallsDeferEditBeforeHook() {
        val playlistDAO = mock(PlaylistDAO::class.java)
        val voiceProvider = mock(GuildVoiceProvider::class.java)
        val voiceConnection = mock(GuildVoiceConnection::class.java)
        val translator = mock(Translator.BotTranslator::class.java)
        val handler = SelectMenuInteractionHandler(
            playlistDAOProvider = { playlistDAO },
            voiceProviderProvider = { voiceProvider },
            translatorProvider = { translator },
            dispatcher = Dispatchers.Unconfined
        )

        val event = mock(StringSelectInteractionEvent::class.java)
        val guild = mock(Guild::class.java)
        val member = mock(Member::class.java)
        val voiceState = mock(GuildVoiceState::class.java)
        val user = mock(User::class.java)
        val channel = mock(MessageChannelUnion::class.java)
        val createMsgAction = mock(MessageCreateAction::class.java)
        val loadingMsg = mock(Message::class.java)
        val deferEditAction = mock(MessageEditCallbackAction::class.java)
        val hook = mock(InteractionHook::class.java)
        @Suppress("UNCHECKED_CAST")
        val editAction = mock(WebhookMessageEditAction::class.java) as WebhookMessageEditAction<Message>

        `when`(event.isFromGuild).thenReturn(true)
        `when`(event.guild).thenReturn(guild)
        `when`(guild.id).thenReturn("guild-1")
        `when`(event.member).thenReturn(member)
        `when`(member.voiceState).thenReturn(voiceState)
        `when`(voiceState.inAudioChannel()).thenReturn(true)
        `when`(event.user).thenReturn(user)
        `when`(user.id).thenReturn("user-1")
        `when`(event.componentId).thenReturn("loadplaylist-user-1")
        `when`(event.values).thenReturn(listOf("42"))
        `when`(event.userLocale).thenReturn(DiscordLocale.ENGLISH_US)
        `when`(event.deferEdit()).thenReturn(deferEditAction)
        `when`(event.hook).thenReturn(hook)
        `when`(hook.editOriginal(anyString())).thenReturn(editAction)
        `when`(editAction.setComponents()).thenReturn(editAction)
        `when`(event.channel).thenReturn(channel)
        `when`(channel.sendMessage(anyString())).thenReturn(createMsgAction)
        `when`(createMsgAction.complete()).thenReturn(loadingMsg)

        val playlist = Playlist(42, "user-1", "Favorites", mutableListOf(AudioTrack("https://example.com/1", "Song", 1)))
        `when`(playlistDAO.getPlaylistByIdForUserOrGuild(42, "user-1", "guild-1")).thenReturn(playlist)
        `when`(voiceProvider.getGuildVoiceConnection(guild)).thenReturn(voiceConnection)

        doAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val onSuccess = invocation.getArgument<Consumer<InteractionHook>>(0)
            onSuccess.accept(hook)
            null
        }.`when`(deferEditAction).queue(any(), any())

        handler.onStringSelectInteraction(event)

        val order = inOrder(event, deferEditAction, hook)
        order.verify(event).deferEdit()
        order.verify(deferEditAction).queue(any(), any())
        order.verify(hook).editOriginal("Loading playlist Favorites...")
        verify(voiceConnection).queuePlaylist(
            eqNonNull(listOf("https://example.com/1")),
            anyOfType(MenuSelectControlEvent::class.java, MenuSelectControlEvent(event)),
            eqNonNull(loadingMsg)
        )
    }

    @Test
    fun testBuildPlaylistSelectMenuCapsDeduplicatesAndTruncates() {
        val translator = mock(Translator.BotTranslator::class.java)
        val longDesc = "d".repeat(150)
        `when`(translator.translate(anyString(), anyString(), anyNonNull(""))).thenReturn(longDesc)

        val playlists = mutableListOf<Playlist>()
        // Duplicate ID 1
        playlists.add(Playlist(1, "user-1", "a".repeat(150), mutableListOf()))
        playlists.add(Playlist(1, "user-1", "Duplicate Name", mutableListOf()))
        // Add 30 more unique playlists
        for (i in 2..31) {
            playlists.add(Playlist(i, "guild-1", "Playlist $i", mutableListOf()))
        }

        val menu = LoadPlaylistSlashCommand.buildPlaylistSelectMenu("user-1", playlists, "en-US", translator)

        assertEquals("loadplaylist-user-1", menu.customId)
        assertEquals(25, menu.options.size)
        assertEquals(100, menu.options[0].label.length)
        assertEquals(100, menu.options[0].description!!.length)
        assertEquals(25, menu.options.map { it.value }.distinct().size)
    }

    @Test
    fun testBuildAutocompleteChoicesFiltersCapsAndTruncates() {
        val playlists = mutableListOf<Playlist>()
        playlists.add(Playlist(1, "user-1", "Chill " + "x".repeat(120), mutableListOf()))
        for (i in 2..35) {
            playlists.add(Playlist(i, "user-1", "Chill Mix $i", mutableListOf()))
        }
        playlists.add(Playlist(100, "user-1", "Metal Classics", mutableListOf()))

        val filtered = DeletePlaylistSlashCommand.buildAutocompleteChoices(playlists, "chill")
        assertEquals(25, filtered.size)
        assertTrue(filtered.all { it.name.length <= 100 })
        assertTrue(filtered.none { it.name.contains("Metal") })

        val single = DeletePlaylistSlashCommand.buildAutocompleteChoices(playlists, "metal")
        assertEquals(1, single.size)
        assertEquals(100L, single[0].asLong)
    }

    @Test
    fun testLoadPlaylistSlashCommandIsEphemeral() {
        // Use CALLS_REAL_METHODS to avoid triggering DB/Redis singleton initialization in BaseSlashCommand constructor
        val command = mock(LoadPlaylistSlashCommand::class.java, Mockito.CALLS_REAL_METHODS)
        assertTrue(command.ephemeral)
    }

    @Test
    fun testMenuSelectControlEventGetArgs() {
        val eventWithVal = mock(StringSelectInteractionEvent::class.java)
        `when`(eventWithVal.values).thenReturn(listOf("99", "100"))
        assertEquals("99", MenuSelectControlEvent(eventWithVal).getArgs())

        val eventEmpty = mock(StringSelectInteractionEvent::class.java)
        `when`(eventEmpty.values).thenReturn(emptyList())
        assertEquals("", MenuSelectControlEvent(eventEmpty).getArgs())
    }
}
