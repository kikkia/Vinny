package commands

import com.bot.commands.slash.BaseSlashCommand
import com.bot.commands.slash.ExtSlashCommandEvent
import com.bot.commands.slash.voice.SavePlaylistSlashCommand
import com.bot.db.GuildDAO
import com.bot.db.MembershipDAO
import com.bot.db.PlaylistDAO
import com.bot.db.UserDAO
import com.bot.i18n.Translator
import com.bot.utils.Logger
import com.bot.voice.BaseAudioTrack
import com.bot.voice.GuildVoiceConnection
import com.bot.voice.GuildVoiceProvider
import com.jagrosh.jdautilities.command.CommandClient
import com.jagrosh.jdautilities.command.SlashCommandEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.User
import net.dv8tion.jda.api.interactions.InteractionHook
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction
import org.junit.Assert.assertSame
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyList
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import java.util.function.Consumer

class BaseSlashCommandUserEnsureTest {

    private interface LifecycleTracker {
        fun preExecute(event: ExtSlashCommandEvent?)
        fun runCommand(event: ExtSlashCommandEvent?)
        fun postExecute(event: ExtSlashCommandEvent?)
    }

    private class TestSlashCommand(
        private val tracker: LifecycleTracker
    ) : BaseSlashCommand() {
        init {
            this.name = "test"
            this.category = Category("test")
        }

        override fun createScope(): CoroutineScope = CoroutineScope(Dispatchers.Unconfined)

        fun callExecute(command: SlashCommandEvent?) {
            execute(command)
        }

        override fun preExecute(command: ExtSlashCommandEvent) {
            tracker.preExecute(command)
        }

        override fun runCommand(command: ExtSlashCommandEvent) {
            tracker.runCommand(command)
        }

        override fun postExecute(command: ExtSlashCommandEvent) {
            tracker.postExecute(command)
        }
    }

    private fun mockSlashEvent(user: User, guild: Guild?): SlashCommandEvent {
        val event = mock(SlashCommandEvent::class.java)
        val deferAction = mock(ReplyCallbackAction::class.java)
        val hook = mock(InteractionHook::class.java)
        val client = mock(CommandClient::class.java)
        val jda = mock(JDA::class.java)

        `when`(event.user).thenReturn(user)
        `when`(event.guild).thenReturn(guild)
        `when`(event.client).thenReturn(client)
        `when`(event.jda).thenReturn(jda)
        `when`(event.responseNumber).thenReturn(1L)
        `when`(event.deferReply(false)).thenReturn(deferAction)

        doAnswer { inv ->
            @Suppress("UNCHECKED_CAST")
            val onSuccess = inv.getArgument<Consumer<InteractionHook>>(0)
            onSuccess.accept(hook)
            null
        }.`when`(deferAction).queue(any(), any())

        return event
    }

    private fun withMockedTranslator(translator: Translator.BotTranslator, block: () -> Unit) {
        val field = Translator::class.java.getDeclaredField("instance")
        field.isAccessible = true
        val previous = field.get(null)
        field.set(null, translator)
        try {
            block()
        } finally {
            field.set(null, previous)
        }
    }

    private fun withMockedGuildVoiceProvider(provider: GuildVoiceProvider, block: () -> Unit) {
        val field = GuildVoiceProvider::class.java.getDeclaredField("instance")
        field.isAccessible = true
        val previous = field.get(null)
        field.set(null, provider)
        try {
            block()
        } finally {
            field.set(null, previous)
        }
    }

    @Test
    fun testExecuteEnsuresGuildMembershipBeforePreExecuteAndRunCommand() {
        val translator = mock(Translator.BotTranslator::class.java)
        val guildDAO = mock(GuildDAO::class.java)
        val userDAO = mock(UserDAO::class.java)
        val membershipDAO = mock(MembershipDAO::class.java)
        val tracker = mock(LifecycleTracker::class.java)

        val user = mock(User::class.java)
        val guild = mock(Guild::class.java)
        `when`(user.id).thenReturn("user-123")
        `when`(guild.id).thenReturn("guild-456")

        mockConstruction(Logger::class.java).use {
            withMockedTranslator(translator) {
                mockStatic(GuildDAO::class.java).use { guildDaoStatic ->
                    mockStatic(UserDAO::class.java).use { userDaoStatic ->
                        mockStatic(MembershipDAO::class.java).use { membershipDaoStatic ->
                            guildDaoStatic.`when`<GuildDAO> { GuildDAO.getInstance() }.thenReturn(guildDAO)
                            userDaoStatic.`when`<UserDAO> { UserDAO.getInstance() }.thenReturn(userDAO)
                            membershipDaoStatic.`when`<MembershipDAO> { MembershipDAO.getInstance() }.thenReturn(membershipDAO)

                            val cmd = TestSlashCommand(tracker)
                            val event = mockSlashEvent(user, guild)

                            val seenEvents = mutableListOf<ExtSlashCommandEvent>()
                            doAnswer { inv ->
                                seenEvents.add(inv.getArgument(0))
                                null
                            }.`when`(tracker).preExecute(any())
                            doAnswer { inv ->
                                seenEvents.add(inv.getArgument(0))
                                null
                            }.`when`(tracker).runCommand(any())
                            doAnswer { inv ->
                                seenEvents.add(inv.getArgument(0))
                                null
                            }.`when`(tracker).postExecute(any())

                            cmd.callExecute(event)

                            val order = inOrder(membershipDAO, guildDAO, userDAO, tracker)
                            order.verify(membershipDAO).addUserToGuild(user, guild)
                            order.verify(guildDAO).updateLastCommandRanTime("guild-456")
                            order.verify(userDAO).updateLastCommandRanTime("user-123")
                            order.verify(tracker).preExecute(any())
                            order.verify(tracker).runCommand(any())
                            order.verify(tracker).postExecute(any())

                            verify(membershipDAO, never()).ensureUserExists(any())
                            assertSame("Same ExtSlashCommandEvent should be passed to preExecute and runCommand", seenEvents[0], seenEvents[1])
                            assertSame("Same ExtSlashCommandEvent should be passed to runCommand and postExecute", seenEvents[1], seenEvents[2])
                        }
                    }
                }
            }
        }
    }

    @Test
    fun testExecuteEnsuresUserExistsWhenGuildIsNull() {
        val translator = mock(Translator.BotTranslator::class.java)
        val guildDAO = mock(GuildDAO::class.java)
        val userDAO = mock(UserDAO::class.java)
        val membershipDAO = mock(MembershipDAO::class.java)
        val tracker = mock(LifecycleTracker::class.java)

        val user = mock(User::class.java)
        `when`(user.id).thenReturn("user-789")

        mockConstruction(Logger::class.java).use {
            withMockedTranslator(translator) {
                mockStatic(GuildDAO::class.java).use { guildDaoStatic ->
                    mockStatic(UserDAO::class.java).use { userDaoStatic ->
                        mockStatic(MembershipDAO::class.java).use { membershipDaoStatic ->
                            guildDaoStatic.`when`<GuildDAO> { GuildDAO.getInstance() }.thenReturn(guildDAO)
                            userDaoStatic.`when`<UserDAO> { UserDAO.getInstance() }.thenReturn(userDAO)
                            membershipDaoStatic.`when`<MembershipDAO> { MembershipDAO.getInstance() }.thenReturn(membershipDAO)

                            val cmd = TestSlashCommand(tracker)
                            val event = mockSlashEvent(user, null)

                            cmd.callExecute(event)

                            val order = inOrder(membershipDAO, userDAO, tracker)
                            order.verify(membershipDAO).ensureUserExists(user)
                            order.verify(userDAO).updateLastCommandRanTime("user-789")
                            order.verify(tracker).preExecute(any())
                            order.verify(tracker).runCommand(any())
                            order.verify(tracker).postExecute(any())

                            verify(membershipDAO, never()).addUserToGuild(any(), any())
                            verifyNoInteractions(guildDAO)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun testSavePlaylistSlashCommandRepliesErrorWhenCreatePlaylistForUserReturnsFalse() {
        val translator = mock(Translator.BotTranslator::class.java)
        val guildDAO = mock(GuildDAO::class.java)
        val userDAO = mock(UserDAO::class.java)
        val membershipDAO = mock(MembershipDAO::class.java)
        val playlistDAO = mock(PlaylistDAO::class.java)
        val voiceProvider = mock(GuildVoiceProvider::class.java)
        val voiceConn = mock(GuildVoiceConnection::class.java)
        val nowPlaying = mock(BaseAudioTrack::class.java)

        val guild = mock(Guild::class.java)
        val user = mock(User::class.java)
        val commandEvent = mock(ExtSlashCommandEvent::class.java)

        `when`(guild.id).thenReturn("guild-1")
        `when`(user.id).thenReturn("user-1")
        `when`(translator.getCommandNameTranslations(anyString())).thenReturn(emptyMap())
        `when`(translator.getCommandDescTranslations(anyString())).thenReturn(emptyMap())
        `when`(voiceProvider.getGuildVoiceConnection(guild)).thenReturn(voiceConn)
        `when`(voiceConn.nowPlaying()).thenReturn(nowPlaying)
        `when`(voiceConn.getQueuedTracks()).thenReturn(emptyList())

        `when`(commandEvent.optString("name")).thenReturn("my-playlist")
        `when`(commandEvent.optBoolean("guild")).thenReturn(false)
        `when`(commandEvent.guild).thenReturn(guild)
        `when`(commandEvent.user).thenReturn(user)
        `when`(playlistDAO.createPlaylistForUser(eq("user-1"), eq("my-playlist"), anyList())).thenReturn(false)

        mockConstruction(Logger::class.java).use {
            withMockedTranslator(translator) {
                mockStatic(GuildDAO::class.java).use { guildDaoStatic ->
                    mockStatic(UserDAO::class.java).use { userDaoStatic ->
                        mockStatic(MembershipDAO::class.java).use { membershipDaoStatic ->
                            mockStatic(PlaylistDAO::class.java).use { playlistDaoStatic ->
                                withMockedGuildVoiceProvider(voiceProvider) {
                                    guildDaoStatic.`when`<GuildDAO> { GuildDAO.getInstance() }.thenReturn(guildDAO)
                                    userDaoStatic.`when`<UserDAO> { UserDAO.getInstance() }.thenReturn(userDAO)
                                    membershipDaoStatic.`when`<MembershipDAO> { MembershipDAO.getInstance() }.thenReturn(membershipDAO)
                                    playlistDaoStatic.`when`<PlaylistDAO> { PlaylistDAO.getInstance() }.thenReturn(playlistDAO)

                                    val cmd = SavePlaylistSlashCommand()
                                    cmd.runCommand(commandEvent)

                                    verify(commandEvent).replyGenericError()
                                    verify(commandEvent, never()).replySuccessTranslated("VOICE_PLAYLIST_CREATE")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
