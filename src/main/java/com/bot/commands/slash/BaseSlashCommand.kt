package com.bot.commands.slash

import com.bot.db.GuildDAO
import com.bot.db.MembershipDAO
import com.bot.db.UserDAO
import com.bot.exceptions.UserExposableException
import com.bot.exceptions.newstyle.UserVisibleException
import com.bot.i18n.Translator
import com.bot.metrics.MetricsManager
import com.jagrosh.jdautilities.command.SlashCommand
import com.jagrosh.jdautilities.command.SlashCommandEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

abstract class BaseSlashCommand : SlashCommand() {
    protected val logger = com.bot.utils.Logger(this.javaClass.getSimpleName())
    protected val metrics = MetricsManager.instance
    protected val translator = Translator.getInstance()
    protected val guildDAO: GuildDAO = GuildDAO.getInstance()
    protected val userDAO: UserDAO = UserDAO.getInstance()
    protected val membershipDAO: MembershipDAO = MembershipDAO.getInstance()

    protected open val ephemeral: Boolean = false

    init {
        guildOnly = true
    }

    // Atm this just handles localization due to how kotlin handles inheritance and init
    // Just avoids doing this manually in every command for now.
    protected fun postInit() {
        try {
            this.nameLocalization = translator.getCommandNameTranslations(this.name)
            this.descriptionLocalization = translator.getCommandDescTranslations(this.name)
        } catch (e: Exception) {
            logger.warning("Command translations not found for ${this.name}")
        }
    }

    protected open fun createScope(): CoroutineScope = CoroutineScope(Dispatchers.IO)

    override fun execute(command: SlashCommandEvent?) {
        command!!.deferReply(ephemeral).queue(
            {
                val scope = createScope()

                scope.launch {
                    runDeferredExecution(command)
                }
            },
            {
                logger.warning("Failed to defer slash command ${this.name}: ${it.message}", it as? Exception)
            }
        )
        metrics?.markCommand(this.name, this.category.name, command.user, command.guild,
            scheduled = false,
            slash = true
        )
    }

    internal fun runDeferredExecution(
        command: SlashCommandEvent,
        commandEvent: ExtSlashCommandEvent = ExtSlashCommandEvent.fromCommandEvent(command)
    ) {
        try {
            val guild = command.guild
            if (guild != null) {
                membershipDAO.addUserToGuild(command.user, guild)
            } else {
                membershipDAO.ensureUserExists(command.user)
            }
            // Update last command used timestamp for eventual stale guild purge
            guild?.id?.let { guildDAO.updateLastCommandRanTime(it) }
            userDAO.updateLastCommandRanTime(command.user.id)

            preExecute(commandEvent)
            runCommand(commandEvent)
            postExecute(commandEvent)
        } catch (e: UserVisibleException) {
            commandEvent.replyWarningTranslated(e.outputId)
        } catch (e: UserExposableException) {
            commandEvent.replyWarning(e.message ?: "Unable to run command.")
        } catch (e: Exception) {
            logger.severe("Failed slash command", e)
            commandEvent.replyGenericError()
        }
    }

    open fun preExecute(command: ExtSlashCommandEvent) {

    }

    open fun postExecute(command: ExtSlashCommandEvent) {

    }

    abstract fun runCommand(command: ExtSlashCommandEvent)
}