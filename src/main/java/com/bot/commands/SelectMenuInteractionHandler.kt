package com.bot.commands

import com.bot.commands.control.MenuSelectControlEvent
import com.bot.db.PlaylistDAO
import com.bot.exceptions.NotInVoiceException
import com.bot.exceptions.UserExposableException
import com.bot.exceptions.newstyle.UserVisibleException
import com.bot.i18n.Translator
import com.bot.utils.Logger
import com.bot.voice.GuildVoiceProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent
import net.dv8tion.jda.api.hooks.ListenerAdapter

class SelectMenuInteractionHandler(
    private val playlistDAOProvider: () -> PlaylistDAO = { PlaylistDAO.getInstance() },
    private val voiceProviderProvider: () -> GuildVoiceProvider = { GuildVoiceProvider.getInstance() },
    private val translatorProvider: () -> Translator.BotTranslator = { Translator.getInstance() },
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO
) : ListenerAdapter() {

    constructor() : this(
        playlistDAOProvider = { PlaylistDAO.getInstance() },
        voiceProviderProvider = { GuildVoiceProvider.getInstance() },
        translatorProvider = { Translator.getInstance() },
        dispatcher = Dispatchers.IO
    )

    private val logger = Logger(SelectMenuInteractionHandler::class.java.simpleName)

    // Since these menus are only created by direct commands and are one use we dont need to do so much metrics or other
    // similar stuff as in the button commands.
    override fun onStringSelectInteraction(event: StringSelectInteractionEvent) {
        if (!event.isFromGuild || event.guild == null || event.member == null) return

        val parsedId = event.componentId.split("-", limit = 2)
        if (parsedId.size < 2) return
        val action = parsedId.first()

        when (action) {
            "loadplaylist" -> handlePlaylistLoad(event, parsedId[1])
        }

        super.onStringSelectInteraction(event)
    }

    private fun handlePlaylistLoad(event: StringSelectInteractionEvent, ownerUserId: String) {
        if (ownerUserId != event.user.id) {
            event.reply("You cannot use someone else's playlist menu.").setEphemeral(true).queue()
            return
        }

        event.deferEdit().queue(
            {
                CoroutineScope(dispatcher).launch {
                    val translator = translatorProvider()
                    val locale = event.userLocale.locale
                    try {
                        if (event.member?.voiceState?.inAudioChannel() != true) {
                            event.hook.editOriginal(translator.translate("VOICE_NOT_IN_CHANNEL", locale))
                                .setComponents()
                                .queue()
                            return@launch
                        }

                        val playlistId = event.values.firstOrNull()?.toIntOrNull()
                        if (playlistId == null) {
                            event.hook.editOriginal(translator.translate("VOICE_PLAYLIST_NOT_FOUND", locale))
                                .setComponents()
                                .queue()
                            return@launch
                        }

                        val playlist = playlistDAOProvider().getPlaylistByIdForUserOrGuild(
                            playlistId,
                            event.user.id,
                            event.guild!!.id
                        )
                        if (playlist == null) {
                            event.hook.editOriginal(translator.translate("VOICE_PLAYLIST_NOT_FOUND", locale))
                                .setComponents()
                                .queue()
                            return@launch
                        }

                        val urls = playlist.getTracks().orEmpty().mapNotNull { it.url }
                        if (urls.isEmpty()) {
                            event.hook.editOriginal("That playlist has no tracks.")
                                .setComponents()
                                .queue()
                            return@launch
                        }

                        event.hook.editOriginal("Loading playlist ${playlist.name}...")
                            .setComponents()
                            .queue()

                        val conn = voiceProviderProvider().getGuildVoiceConnection(event.guild!!)
                        val loadingMessage = event.channel.sendMessage("Starting load of playlist ${playlist.name}").complete()
                        conn.queuePlaylist(
                            urls,
                            MenuSelectControlEvent(event),
                            loadingMessage
                        )
                    } catch (e: UserVisibleException) {
                        event.hook.editOriginal(translator.translate(e.outputId, locale))
                            .setComponents()
                            .queue()
                    } catch (e: UserExposableException) {
                        event.hook.editOriginal(e.message ?: "Unable to load playlist.")
                            .setComponents()
                            .queue()
                    } catch (e: NotInVoiceException) {
                        event.hook.editOriginal(e.message ?: translator.translate("VOICE_NOT_IN_CHANNEL", locale))
                            .setComponents()
                            .queue()
                    } catch (e: Exception) {
                        logger.severe("Failed to load playlist from select menu", e)
                        event.hook.editOriginal("Something went wrong loading the playlist.")
                            .setComponents()
                            .queue()
                    }
                }
            },
            {
                logger.warning("Failed to defer select menu interaction: ${it.message}", it as? Exception)
            }
        )
    }
}