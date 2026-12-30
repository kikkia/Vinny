package com.bot.voice

import com.bot.commands.control.CommandControlEvent
import com.bot.db.GuildDAO
import com.bot.db.OauthConfigDAO
import com.bot.db.models.OauthClientType
import com.bot.db.models.OauthConfig
import com.bot.db.models.ResumeAudioGuild
import com.bot.exceptions.InvalidInputException
import com.bot.exceptions.NotInVoiceException
import com.bot.exceptions.OauthRefreshException
import com.bot.exceptions.UserExposableException
import com.bot.exceptions.newstyle.OauthNotEnabledException
import com.bot.exceptions.newstyle.UserVisibleException
import com.bot.i18n.Translator
import com.bot.metrics.MetricsManager
import com.bot.models.enums.RepeatMode
import com.bot.utils.*
import com.bot.voice.radio.*
import com.jagrosh.jdautilities.menu.OrderedMenu.Builder
import dev.arbjerg.lavalink.client.Link
import dev.arbjerg.lavalink.client.LinkState
import dev.arbjerg.lavalink.client.event.TrackEndEvent
import dev.arbjerg.lavalink.client.event.TrackExceptionEvent
import dev.arbjerg.lavalink.client.loadbalancing.VoiceRegion
import dev.arbjerg.lavalink.client.player.Track
import net.dv8tion.jda.api.Permission
import net.dv8tion.jda.api.components.actionrow.ActionRow
import net.dv8tion.jda.api.components.buttons.Button
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel
import net.dv8tion.jda.api.exceptions.InsufficientPermissionException
import org.apache.log4j.Logger
import reactor.kotlin.core.publisher.toMono
import java.time.Instant
import java.time.temporal.ChronoField
import java.util.*
import java.util.concurrent.ConcurrentHashMap

class GuildVoiceConnection(val guild: Guild) {
    val logger = Logger.getLogger(this::class.java.name)
    val translator = Translator.getInstance()
    val lavalink: LavaLinkClient = LavaLinkClient.getInstance()
    val metricsManager = MetricsManager.instance!!
    private val trackProvider = TrackProvider()
    private val autoplayQueue = LinkedList<String>()
    var lastTextChannel: MessageChannel? = null
    var nowPlayingMessage: Message? = null
    private var isPaused = false
    private var volume = GuildDAO.getInstance().getGuildById(guild.id).volume ?: 100
    var autoplay = GuildDAO.getInstance().isGuildPremium(guild.id)
    var volumeLocked = false
    private var created = Instant.now()
    @Volatile
    var region: VoiceRegion? = null
    private var _oauthConfigs: ConcurrentHashMap<OauthClientType, OauthConfig>? = ConcurrentHashMap()
    val oauthConfigs: ConcurrentHashMap<OauthClientType, OauthConfig>
        get() = _oauthConfigs ?: ConcurrentHashMap<OauthClientType, OauthConfig>().also { _oauthConfigs = it }
    var oauthConfig: OauthConfig?
        get() = oauthConfigs[OauthClientType.TV] ?: oauthConfigs.values.firstOrNull()
        set(value) {
            if (value == null) {
                oauthConfigs.clear()
            } else {
                @Suppress("USELESS_ELVIS")
                val type = value.clientType ?: OauthClientType.TV
                oauthConfigs[type] = value
            }
        }
    var oauthConfigDAO = OauthConfigDAO.getInstance()
    var failedAttempt = 0
    val loginReqRegex = Regex(VinnyConfig.instance().voiceConfig.loginReqRegex)
    val loginReqProvider = VinnyConfig.instance().voiceConfig.loginSearchProvider
    var radioStation: LofiRadioStation? = null

    fun setPaused(pause: Boolean) {
        lavalink.getLink(guild.idLong).getPlayer()
            .flatMap { it.setPaused(pause).toMono() }.subscribe{ this.isPaused = it.paused }
        sendNowPlayingUpdate()
    }

    fun getPaused() : Boolean {
        return isPaused
    }

    fun setRadio(controlEvent: CommandControlEvent) {
        joinChannel(controlEvent)
        lastTextChannel = controlEvent.getChannel()
        val station = LofiRadioService.randomStation()
            ?: throw UserExposableException("Radio stations are currently unavailable. Please try again later.")
        setRadio(station, 0)
    }

    fun setRadio(station: LofiRadioStation, retryCount: Int = 0) {
        // Clear tracks for now, maybe we can hold them if they exist
        trackProvider.clearAll()
        radioStation = station
        loadRadioTrack(retryCount)
    }

    fun loadRadioTrack(retryCount: Int = 0) {
        val station = radioStation ?: return
        val toPlay = station.getNowPlaying()
        if (toPlay == null) {
            sendMessageToChannel("Failed to load radio station playlist, stopping radio.")
            stopRadio()
            return
        }
        getLink().loadItem("${LofiRadioService.RADIO_PREFIX}${station.id}")
            .subscribe(LLLRadioHandler(this, toPlay, retryCount))
    }

    fun isRadio(): Boolean {
        return radioStation != null
    }

    fun stopRadio() {
        if (isRadio()) {
            radioStation = null
            trackProvider.clearAll()
        }
    }

    fun joinChannel(controlEvent: CommandControlEvent) {
        val toJoin = controlEvent.getMember().voiceState?.channel
            ?: throw NotInVoiceException("You are not in a voice channel! Please join one to use this command.")
        try {
            joinChannel(toJoin)
        } catch (e: UserExposableException) {
            throw e
        } catch (e: UserVisibleException) {
            throw e
        } catch (e: Exception) {
            controlEvent.replyWarning("Failed to join voice channel: ${e.message}")
            cleanupPlayer()
            throw e
        }
    }

    fun joinChannel(channel: AudioChannel) {
        if (channel == channel.guild.selfMember.voiceState?.channel && isConnected()) {
            if (!hasAllEnabledOauthConfigs()) {
                findOauth(channel)
            }
            return
        }

        if (!channel.guild.selfMember.hasPermission(channel, Permission.VIEW_CHANNEL)) {
            throw UserExposableException("I do not have permissions to view that channel")
        }

        if (!channel.guild.selfMember.hasPermission(channel, Permission.VOICE_CONNECT)) {
            throw UserExposableException("I do not have permissions to connect to that channel")
        }

        if (channel is VoiceChannel && !channel.guild.selfMember.hasPermission(channel, Permission.VOICE_SPEAK)) {
            throw UserExposableException("I do not have permissions to speak in that channel")
        }

        if (channel.userLimit > 0 && channel.userLimit <= channel.members.size) {
            throw UserExposableException("Your voice channel is full")
        }

        findOauth(channel)

        try {
            channel.jda.directAudioController.connect(channel)
            var checks = 0
            val timeout = 10
            // This wait will slow down execution until we receive the event back from discord
            // indicating successful connection. This will allow us to loadbalance over region.
            // Without the region info (getLink() before we get that event back) will nullify regional loadbalancing.
            while (true) {
                if (checks >= timeout) {
                    break
                }
                if (region != null) {
                    break
                }
                checks++
                Thread.sleep(200)
            }
        } catch (e: Exception) {
            logger.error("Failed to join voice channel $channel", e)
            throw e
        }
        GuildDAO.getInstance().updateLastVoiceConnectTime(guild.id)
    }

    fun loadTrack(toLoad: String, controlEvent: CommandControlEvent) {
        joinChannel(controlEvent)
        val link = getLink()

        checkOauth(toLoad)
        lastTextChannel = controlEvent.getChannel()
        metricsManager.markTrackLoaded()
        link.loadItem(toLoad).subscribe(LLLoadHandler(this, controlEvent))
    }

    private fun loadAutoplayTrack(toLoad: String) {
        val link = getLink()
        checkOauth(toLoad)
        metricsManager.markTrackLoaded()
        link.loadItem(toLoad).subscribe(AutoplayLoadHandler(this))
    }

    fun queueTrack(track: QueuedAudioTrack) {
        checkOauth(track.track.info.uri!!)
        stopRadio()
        trackProvider.addTrack(track)
        if (trackProvider.getNowPlaying() == track) {
            playTrack(track)
        } else {
            lastTextChannel?.sendMessage("Queued up `${track.track.info.title}`.")?.queue()
        }
    }

    fun queueLoadedPlaylist(tracks: List<QueuedAudioTrack>) {
        for (track in tracks) {
            checkOauth(track.track.info.uri!!)
        }
        stopRadio()
        for (track in tracks) {
            trackProvider.addTrack(track)
            if (trackProvider.getNowPlaying() == track) {
                playTrack(track)
            }
        }
        lastTextChannel?.sendMessage("Queued up ${tracks.size} tracks.")?.queue()
    }

    // Queue up track from playlist and then start load if there is a next track
    fun queuePlaylistTrack(queuedTrack: QueuedAudioTrack?, controlEvent: CommandControlEvent, loadingMessage: Message,
                           tracks: List<String>, index: Int, failedCount: Int) {
        val link = getLink()

        val newIndex = index+1
        updateLoadingMessage(loadingMessage, tracks, newIndex, failedCount)
        if (queuedTrack != null) {
            checkOauth(queuedTrack.track.info.uri!!)
            stopRadio()
            trackProvider.addTrack(queuedTrack)
            if (trackProvider.getNowPlaying() == queuedTrack) {
                playTrack(queuedTrack)
            }
        } else {
            stopRadio()
        }
        if (newIndex == tracks.size) {
            return
        }
        checkOauth(tracks[newIndex])
        metricsManager.markTrackLoaded()
        link.loadItem(tracks[newIndex]).subscribe(
            PlaylistLLLoadHandler(this, controlEvent, loadingMessage, tracks, newIndex, failedCount))
    }


    fun queuePlaylist(tracks: List<String>, controlEvent: CommandControlEvent, loadingMessage: Message) {
        if (tracks.isEmpty()) {
            controlEvent.replyWarning("That playlist has no tracks.")
            return
        }
        joinChannel(controlEvent)
        stopRadio()
        val link = getLink()

        checkOauth(tracks[0])
        lastTextChannel = controlEvent.getChannel()
        metricsManager.markTrackLoaded()
        link.loadItem(tracks[0]).subscribe(PlaylistLLLoadHandler(this, controlEvent, loadingMessage, tracks, 0, 0))
    }

    fun queueResumeTrack(queuedTrack: QueuedAudioTrack?, loadingMessage: Message, resumeSetup: ResumeAudioGuild, index: Int, failedCount: Int) {
        val link = getLink()

        val newIndex = index+1
        updateLoadingMessage(loadingMessage, resumeSetup.tracks, newIndex, failedCount)
        if (queuedTrack != null) {
            trackProvider.addTrack(queuedTrack)
            if (trackProvider.getNowPlaying() == queuedTrack) {
                playTrack(queuedTrack, resumeSetup.tracks[index].position)
            }
        }
        if (newIndex == resumeSetup.tracks.size) {
            return
        }
        checkOauth(resumeSetup.tracks[newIndex].trackUrl)
        metricsManager.markTrackLoaded()
        link.loadItem(resumeSetup.tracks[newIndex].trackUrl).subscribe(
            ResumeLLLoadHandler(this, loadingMessage, resumeSetup, newIndex, failedCount))
    }

    fun queueRadioTrack(track: RadioQueuedAudioTrack) {
        trackProvider.addTrack(track)
        if (trackProvider.getNowPlaying() == track) {
            playTrack(track, track.playlistItem.getCurrentTime())
        } else {
            lastTextChannel?.sendMessage("Queued up `${track.getTitle()}`.")?.queue()
        }
    }

    fun resumeAudioAfterReboot(resumeSetup: ResumeAudioGuild, channel: AudioChannel) {
        volume = resumeSetup.volume
        volumeLocked = resumeSetup.volumeLocked
        if (resumeSetup.oauth != null) {
            val enabledTypes = VinnyConfig.instance().voiceConfig.enabledOauthClientTypes().toSet()
            for (config in oauthConfigDAO.getOauthConfigs(resumeSetup.oauth)) {
                if (config.healthy && config.clientType in enabledTypes) {
                    updateOauthConfig(config)
                }
            }
        }
        try {
            joinChannel(channel)
        } catch (e: Exception) {
            if (e is OauthNotEnabledException) {
                sendMessageToChannel(translator.translate(e.outputId, guild.locale.locale))
                return
            }
        }

        val link = getLink()

        if (resumeSetup.tracks[0].trackUrl.startsWith(LofiRadioService.RADIO_PREFIX)) {
            radioStation = LofiRadioService.getStation(resumeSetup.tracks[0].trackUrl.replace(LofiRadioService.RADIO_PREFIX, ""))
        }

        val textChannel = lastTextChannel ?: return
        textChannel.sendMessage(translator.translate("VOICE_REBOOT_RESUME", guild.locale.locale)).queue()
        val loadingMessage = textChannel.sendMessage("Loading previous queue...").complete()
        checkOauth(resumeSetup.tracks[0].trackUrl)
        metricsManager.markTrackLoaded()
        link.loadItem(resumeSetup.tracks[0].trackUrl).subscribe(ResumeLLLoadHandler(this, loadingMessage, resumeSetup, 0, 0))
    }

    fun searchForTrack(search: String, controlEvent: CommandControlEvent, message: Message, builder: Builder) {
        joinChannel(controlEvent)
        val link = getLink()

        checkOauth(search)
        lastTextChannel = controlEvent.getChannel()
        metricsManager.markTrackLoaded()
        link.loadItem(search).subscribe(SearchLLLoadHandler(this, controlEvent, message, builder))
    }


    fun onTrackEnd(event: TrackEndEvent) {
        val endReason = event.endReason
        metricsManager.markTrackEnd(endReason.name, endReason.mayStartNext)

        failedAttempt = if (endReason.name == "LOAD_FAILED") failedAttempt + 1 else 0

        if (failedAttempt >= 5) {
            sendMessageToChannel(translator.translate("VOICE_MANY_FAILED_TRACKS", guild.locale.locale))
            cleanupPlayer()
            return
        } else if (failedAttempt > 1 && isRadio()) { // > 1 allows for 1 retry at the failed track first just incase.
            val station = LofiRadioService.randomStation()
            if (station == null) {
                sendMessageToChannel("Radio stations are currently unavailable, stopping radio.")
                stopRadio()
            } else {
                setRadio(station)
            }
            return
        }

        if (endReason.mayStartNext) {
            try {
                nextTrack(false)
            } catch (u: UserExposableException) {
                sendMessageToChannel(u.message ?: "Unknown error")
            } catch (u: UserVisibleException) {
                sendMessageToChannel(translator.translate(u.outputId, guild.locale.locale))
                cleanupPlayer()
            }
        }
    }

    fun nextTrack(skipping: Boolean) {
        // Make sure autoplay is populated before going to next track
        refreshAutoPlay()

        val next = trackProvider.nextTrack(skipping)
        if (next == null) {
            if (isRadio()) {
                loadRadioTrack()
            } else if (autoplay) {
                // Autoplay failed to load tracks and we have no now playing. Fail softly.
                if (autoplayQueue.isEmpty()) {
                    sendMessageToChannel("Sadge, autoplay failed to keep the jams going. Feel free to queue up more " +
                            "music, and report the issue in the support server if this keeps up.")
                    cleanupPlayer()
                    return
                }
                loadAutoplayTrack(autoplayQueue.poll())
            } else {
                sendMessageToChannel(translator.translate("VOICE_OUT_OF_TRACKS", guild.locale.locale))
                cleanupPlayer()
                return
            }

        } else {
            playTrack(next)
        }
    }

    // TODO: Move this func call path to provider remove func.
    fun cleanupPlayer() {
        try {
            lavalink.getLinkIfCached(guild.idLong)?.destroy()?.block()
        } catch (e: Exception) {
            // Likely session not found on LL, so skip and continue cleanup
        }
        guild.jda.directAudioController.disconnect(guild)
        trackProvider.clearAll()
        isPaused = false
        nowPlayingMessage?.delete()?.queue()
        GuildVoiceProvider.getInstance().remove(guild.idLong)
        GuildDAO.getInstance().recordTimeInVoice(guild.id, getAge().toInt())
        stopRadio()
    }

    fun isConnected(): Boolean {
        val link = lavalink.getLinkIfCached(guild.idLong)
        return link?.state == LinkState.CONNECTED && guild.selfMember.voiceState?.inAudioChannel() == true
    }

    fun clearQueue() {
        trackProvider.clearQueue()
    }

    fun setRepeatMode(mode: RepeatMode) {
        trackProvider.setRepeatMode(mode)
        sendNowPlayingUpdate(translator.translate("VOICE_REPEAT_MODE_CHANGE", guild.locale.locale, mode.name))
    }

    fun nextRepeatMode() {
        when (getRepeatMode()) {
            RepeatMode.REPEAT_ALL -> setRepeatMode(RepeatMode.REPEAT_ONE)
            RepeatMode.REPEAT_ONE -> setRepeatMode(RepeatMode.REPEAT_NONE)
            RepeatMode.REPEAT_NONE -> setRepeatMode(RepeatMode.REPEAT_ALL)
        }
    }

    fun getRepeatMode() : RepeatMode {
        return trackProvider.getRepeateMode()
    }

    fun getVolume() : Int {
        return volume
    }

    // Gets the age in minutes
    fun getAge() : Long {
        return Instant.now().minusMillis(created.toEpochMilli()).getLong(ChronoField.INSTANT_SECONDS) / 60
    }

    fun setVolume(newVolume: Int) {
        if (newVolume > 200 || newVolume < 0) {
            throw NumberFormatException()
        }
        if (volumeLocked) {
            throw InvalidInputException(translator.translate("VOICE_VOLUME_LOCKED", guild.locale.locale))
        }
        volume = newVolume
        getLink().createOrUpdatePlayer().setVolume(volume).block()
    }

    fun seek(pos: Long, track: BaseAudioTrack) {
        if (pos < 0 || pos > track.track.info.length) {
            throw InvalidInputException("Cannot seek to less than 0 or longer than the current track is.")
        }
        getLink().createOrUpdatePlayer().setPosition(pos).block()
    }

    fun nowPlaying() : BaseAudioTrack? {
        return trackProvider.getNowPlaying()
    }

    fun getPosition() : Long? {
        return getLink().getPlayer().block()?.position
    }

    fun getQueuedTracks() : List<BaseAudioTrack> {
        return trackProvider.getQueued()
    }

    private fun getLink() : Link {
        return lavalink.getLink(guild.idLong, region)
    }

    internal fun playTrack(track: BaseAudioTrack, startPosition: Long? = null) {
        metricsManager.markTrackPlayed(autoplay, track.track.info.sourceName)
        logger.info(track.track.info.sourceName)
        track.track.info.uri?.let { uri ->
            checkOauth(uri)
            if (isInjectRequired(uri)) {
                val userData = buildOauthUserData()
                if (userData.isNotEmpty()) {
                    track.track.setUserData(userData)
                }
            }
        }
        val update = getLink().createOrUpdatePlayer()
            .setVolume(volume)
            .setTrack(track.track)
        if (startPosition != null) {
            val len = track.track.info.length
            val clamped = if (len > 0) startPosition.coerceIn(0L, len) else startPosition.coerceAtLeast(0L)
            update.setPosition(clamped)
        }
        update.subscribe(
            {
                if (lastTextChannel != null && getRepeatMode() != RepeatMode.REPEAT_ONE) {
                    sendNowPlayingUpdate()
                }
            },
            { err ->
                logger.error("Failed to play track in guild ${guild.id}", err)
            }
        )
    }

    private fun updateLoadingMessage(loadingMessage: Message, tracks: List<Any>, index: Int, failedCount: Int) {
        if (shouldUpdateLoadingMessage(tracks, index)) {
            var msg = "Loading playlist: ${index}/${tracks.size} completed. "
            if (failedCount > 0) {
                msg = msg.plus("Failed to load $failedCount tracks.")
            }
            loadingMessage.editMessage(msg).queue()
        }
    }

    // To not spam ratelimit, on larger playlists update less frequently
    private fun shouldUpdateLoadingMessage(tracks: List<Any>, index: Int): Boolean {
        val updateInterval = (tracks.size / 5).coerceAtLeast(1)
        return index % updateInterval == 0 || tracks.size == index
    }

    internal fun buildOauthUserData(
        enabledTypes: List<OauthClientType> = VinnyConfig.instance().voiceConfig.enabledOauthClientTypes()
    ): Map<String, String> {
        val data = LinkedHashMap<String, String>()
        for (type in enabledTypes) {
            oauthConfigs[type]?.accessToken?.let { token ->
                data[type.userDataKey] = token
            }
        }
        return data
    }

    fun hasOauthConfig(
        enabledTypes: List<OauthClientType> = VinnyConfig.instance().voiceConfig.enabledOauthClientTypes()
    ): Boolean {
        return enabledTypes.any { oauthConfigs.containsKey(it) }
    }

    private fun hasAllEnabledOauthConfigs(
        enabledTypes: List<OauthClientType> = VinnyConfig.instance().voiceConfig.enabledOauthClientTypes()
    ): Boolean {
        return enabledTypes.all { oauthConfigs.containsKey(it) }
    }

    fun getOauthConfig(clientType: OauthClientType): OauthConfig? {
        return oauthConfigs[clientType]
    }

    fun removeOauthConfigsForUser(userId: String) {
        oauthConfigs.entries.removeIf { it.value.userId == userId }
    }

    private fun checkOauth(ident: String) {
        if (!isInjectRequired(ident)) {
            // can skip
            return
        }

        val enabledTypes = VinnyConfig.instance().voiceConfig.enabledOauthClientTypes()
        var refreshFailed = false

        for (type in enabledTypes) {
            val current = oauthConfigs[type] ?: continue
            if (current.needsRefresh()) {
                try {
                    updateOauthConfig(Oauth2Utils.refreshAccessToken(current))
                } catch (e: OauthRefreshException) {
                    logger.warn("Failed to refresh cached ${type.name} oauth token for user ${current.userId}, searching channel for another", e)
                    oauthConfigs.remove(type)
                    refreshFailed = true
                }
            }
        }

        if (!hasOauthConfig(enabledTypes) || refreshFailed) {
            findOauth()
        }

        if (!hasOauthConfig(enabledTypes)) {
            throw OauthNotEnabledException("VOICE_NO_OAUTH_FOUND")
        }
    }

    private fun isInjectRequired(ident: String): Boolean {
        return ident.contains(loginReqProvider) || loginReqRegex.containsMatchIn(ident)
    }

    private fun findOauth() {
        val channel = guild.selfMember.voiceState?.channel ?: return
        findOauth(channel)
    }

    private fun findOauth(channel: AudioChannel) {
        val enabledTypes = VinnyConfig.instance().voiceConfig.enabledOauthClientTypes()
        val missingTypes = enabledTypes.filter { !oauthConfigs.containsKey(it) }.toMutableSet()
        if (missingTypes.isEmpty()) {
            return
        }

        // Search for healthy oauth configs to use for anyone in channel
        // Refresh if needed, skipping unhealthy or failing configs.
        for (m in channel.members) {
            if (m.user.isBot) continue
            val configs = oauthConfigDAO.getOauthConfigs(m.user.id)
            for (rawConfig in configs) {
                if (rawConfig.clientType !in missingTypes || !rawConfig.healthy) continue
                var config = rawConfig
                try {
                    if (config.needsRefresh()) {
                        config = Oauth2Utils.refreshAccessToken(config)
                    }
                    updateOauthConfig(config)
                    missingTypes.remove(config.clientType)
                    if (missingTypes.isEmpty()) {
                        return
                    }
                } catch (e: OauthRefreshException) {
                    logger.warn("Failed to refresh ${config.clientType.name} oauth token for user ${m.user.id} in guild ${guild.id}, trying next member", e)
                }
            }
        }
    }

    fun toggleVolumeLock() : Boolean {
        volumeLocked = !volumeLocked
        return volumeLocked
    }

    // Shuffles tracks, or changes radio station if radio is on
    fun shuffleTracks() {
        if (!isRadio()) {
            trackProvider.shuffleQueue()
            sendNowPlayingUpdate(translator.translate("VOICE_TRACKS_SHUFFLED", guild.locale.locale))
        } else {
            val station = LofiRadioService.randomStation()
            if (station == null) {
                sendMessageToChannel("Radio stations are currently unavailable, stopping radio.")
                stopRadio()
            } else {
                setRadio(station)
                sendNowPlayingUpdate(translator.translate("VOICE_RADIO_CHANGED", guild.locale.locale))
            }
        }
    }

    fun removeTrackAtIndex(index: Int): BaseAudioTrack {
        val tracks = trackProvider.getQueued()
        if (index > tracks.size) {
            throw InvalidInputException("Provided track index: $index is more than the total tracks queued: ${tracks.size}")
        } else if (index < 1) (
            throw InvalidInputException("Provided track index: $index must be >= 1.")
        )
        val newTracks = tracks.toMutableList()
        val toRemove = newTracks.removeAt(index-1)
        trackProvider.setTracks(newTracks)
        return toRemove
    }

    fun removeTrackByURLOrSearch(url: String): BaseAudioTrack? {
        val newTracks = trackProvider.getQueued().toMutableList()
        val index = newTracks.indexOfFirst { it.track.info.title == url || it.track.info.uri == url }
        if (index < 0) {
            return null
        }
        val toRemove = newTracks.removeAt(index)
        trackProvider.setTracks(newTracks)
        return toRemove
    }

    fun autoplayFail() {
        lastTextChannel?.sendMessage("Failed to load autoplay track, trying to load another.")?.queue()
        nextTrack(false)
    }

    private fun refreshAutoPlay() {
        if (autoplay) {
            // Refresh if we are on the last track
            if (trackProvider.getQueued().isEmpty()) {
                val np = trackProvider.getNowPlaying() ?: return
                // If we are autoplaying, only update the queue when at the end.
                if (!np.isAutoplay()) {
                    // If not autoplaying right now, clear the autoplay queue so we refresh it all to whats just finished.
                    autoplayQueue.clear()
                } else if (!autoplayQueue.isEmpty()) {
                    // If we are autoplaying and there is some queue left, no need to refresh till last track.
                    return
                }

                try {
                    if (np.track.info.sourceName.contains(VinnyConfig.instance().voiceConfig.autoplaySource ?: "NONE")) {
                        autoplayQueue.addAll(AutoplayClient.VideoRequester.getRecommendedVideoIds(np.track.info.identifier))
                    } else if (VinnyConfig.instance().voiceConfig.autoplaySearch != null) {
                        // If the current track is not from preferred autoplay provider, then we can do some cool search magic to
                        // transition the preferred platform.
                        autoplayQueue.addAll(AutoplayClient.VideoRequester.getRecommendedVideoIdsSearch(np.track.info.title))
                    } else {
                        sendMessageToChannel("Attempted to prep auto play tracks, but autoplay is not supported for " +
                                "that audio source at this time. Sorry, feel free to request it as a feature on our discord server.")
                    }
                } catch (e: Exception) {
                    logger.warn("Failed to refresh autoplay queue for guild ${guild.id}: ${e.message}", e)
                }
            }
        }
    }

    fun markFailedLoad(failed: Track, exceptionEvent: TrackExceptionEvent) {
        sendMessageToChannel("Failed to load track `${failed.info.title}`. The error I received was: `${exceptionEvent.exception.message}`.")
    }

    fun sendMessageToChannel(msg: String) {
        try {
            lastTextChannel?.sendMessage(msg)?.queue()
        } catch (e: Exception) {
            logger.error("Guild voice: could not send message to channel", e)
        }
    }

    fun updateOauthConfig(config: OauthConfig) {
        @Suppress("USELESS_ELVIS")
        val type = config.clientType ?: OauthClientType.TV
        oauthConfigs[type] = config
    }

    private fun sendNowPlayingUpdate() {
        sendNowPlayingUpdate("")
    }

    private fun sendFreshNowPlaying(textChannel: MessageChannel, embed: net.dv8tion.jda.api.entities.MessageEmbed, msg: String) {
        // Delete our last playing message and put a new one at the bottom
        this.nowPlayingMessage?.delete()?.queue({}, { err ->
            logger.warn("Failed to delete previous now playing message in guild ${guild.id}", err)
        })
        textChannel.sendMessageEmbeds(embed)
            .addComponents(actionBar())
            .addContent(msg)
            .queue(
                { this.nowPlayingMessage = it },
                { err -> logger.warn("Failed to send now playing message in guild ${guild.id}", err) }
            )
    }

    internal fun sendNowPlayingUpdate(msg: String) {
        val textChannel = lastTextChannel ?: return
        val canReadHistory = if (textChannel is GuildMessageChannel) {
            if (!textChannel.canTalk() || !guild.selfMember.hasPermission(textChannel, Permission.MESSAGE_EMBED_LINKS)) {
                return
            }
            guild.selfMember.hasPermission(textChannel, Permission.MESSAGE_HISTORY)
        } else {
            true
        }

        if (!canReadHistory) {
            val currentTrack = trackProvider.getNowPlaying() ?: return
            val embed = FormattingUtils.getAudioTrackEmbed(currentTrack, volume, trackProvider.getRepeateMode(), autoplay, getNodeName())
            sendFreshNowPlaying(textChannel, embed, msg)
            return
        }

        try {
            // If we sent the last message in the channel then just edit it
            textChannel.history.retrievePast(1).queue(
                { m ->
                    val currentTrack = trackProvider.getNowPlaying() ?: return@queue
                    val lastMessage: Message? = m.firstOrNull()
                    val embed = FormattingUtils.getAudioTrackEmbed(currentTrack, volume, trackProvider.getRepeateMode(), autoplay, getNodeName())

                    if (lastMessage != null && lastMessage.author.id == textChannel.jda.selfUser.id && lastMessage.embeds.isNotEmpty()) {
                        lastMessage.editMessageEmbeds(embed)
                            .setComponents(actionBar())
                            .setContent(msg)
                            .queue(
                                { this.nowPlayingMessage = it },
                                { err -> logger.warn("Failed to edit now playing message in guild ${guild.id}", err) }
                            )
                    } else {
                        sendFreshNowPlaying(textChannel, embed, msg)
                    }
                },
                { err ->
                    logger.warn("Failed to retrieve channel history in guild ${guild.id}", err)
                }
            )
        } catch (e: InsufficientPermissionException) {
            logger.warn("Missing history permission when updating now playing in guild ${guild.id}", e)
            val currentTrack = trackProvider.getNowPlaying() ?: return
            val embed = FormattingUtils.getAudioTrackEmbed(currentTrack, volume, trackProvider.getRepeateMode(), autoplay, getNodeName())
            sendFreshNowPlaying(textChannel, embed, msg)
        }
    }

    private fun actionBar() : ActionRow {
        // Paused state shows play button and vice versa
        val playPauseButton = if (isPaused) Button.success("voicecontrol-playpause", ConstantEmojis.playEmoji)
            else Button.secondary("voicecontrol-playpause", ConstantEmojis.pauseEmoji)
        val stopButton = Button.danger("voicecontrol-stop", ConstantEmojis.stopEmoji)
        val items = mutableListOf(playPauseButton, stopButton)

        if (!isRadio()) {
            val nextButton = Button.primary("voicecontrol-next", ConstantEmojis.nextEmoji)
            items.add(nextButton)
            val repeatButton = Button.primary("voicecontrol-repeat", getRepeatMode().emoji)
            items.add(repeatButton)
        }

        val shuffleButton = Button.primary("voicecontrol-shuffle", ConstantEmojis.shuffleEmoji)
        items.add(shuffleButton)

        return ActionRow.of(items.toMutableList())
    }

    fun getCurrentVoiceChannel(): AudioChannel? {
        return guild.selfMember.voiceState?.channel
    }

    fun moveTrack(trackPos: Int, newPos: Int) {
        trackProvider.moveTrack(trackPos, newPos)
    }

    fun getNodeName(): String {
        return getLink().node.name
    }

    fun jdaReconnect() {
        val channel = guild.selfMember.voiceState?.channel ?: return
        guild.jda.directAudioController.reconnect(channel)
    }

    fun reconnect() {
        val nowPlaying = nowPlaying()
        val link = getLink()
        link.getPlayer()
            .map { it.position }
            .onErrorReturn(0L)
            .defaultIfEmpty(0L)
            .flatMap { pos ->
                link.destroy()
                    .onErrorComplete()
                    .thenReturn(pos)
            }
            .subscribe(
                { pos ->
                    if (nowPlaying != null) {
                        playTrack(nowPlaying, pos)
                    } else {
                        getLink()
                    }
                },
                { err ->
                    logger.warn("Failed to reconnect voice player for guild ${guild.id}", err)
                }
            )
    }
}