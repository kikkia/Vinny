package com.bot.tasks

import com.bot.ShardingManager
import com.bot.db.ScheduledCommandDAO
import com.bot.metrics.MetricsManager
import com.bot.models.ScheduledCommand
import com.bot.utils.Logger
import com.bot.utils.ScheduledCommandUtils
import net.dv8tion.jda.api.JDA
import org.slf4j.MDC
import java.util.concurrent.ConcurrentHashMap

class RunScheduledCommandsDeferredTask internal constructor(
    private val scheduledCommandDAO: ScheduledCommandDAO,
    private val metrics: MetricsManager?,
    private val resolveTarget: (ScheduledCommand) -> TargetResolution,
    private val dispatchCommand: (ScheduledCommand, JDA) -> Unit,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val maxToRun: Int = 60,
    private val fetchLimit: Int = 500,
    private val missingPruneThreshold: Int = 3,
    private val failureBackoffMs: Long = 5 * 60 * 1000L,
    private val logger: Logger? = Logger(RunScheduledCommandsDeferredTask::class.java.name)
) : Runnable {

    sealed class TargetResolution {
        object NotOwned : TargetResolution()
        object ShardNotReady : TargetResolution()
        data class MissingResource(val reason: String) : TargetResolution()
        data class Ready(val jda: JDA) : TargetResolution()
    }

    constructor() : this(
        scheduledCommandDAO = ScheduledCommandDAO.getInstance(),
        metrics = MetricsManager.instance,
        resolveTarget = ::defaultResolveTarget,
        dispatchCommand = ::defaultDispatchCommand,
        logger = Logger(RunScheduledCommandsDeferredTask::class.java.name)
    )

    private val consecutiveMissingCounts = ConcurrentHashMap<Int, Int>()

    private fun computeBackoffLastRun(sCommand: ScheduledCommand, now: Long): Long {
        val effectiveBackoff = minOf(failureBackoffMs, sCommand.interval.coerceAtLeast(1L))
        return (now + effectiveBackoff - sCommand.interval).coerceAtMost(now)
    }

    override fun run() {
        try {
            val now = clock()
            val startTime = now
            val dueCommands: List<ScheduledCommand> = scheduledCommandDAO.getDueScheduledCommands(now, fetchLimit)

            var commandRanCount = 0
            var failedCount = 0

            for (sCommand in dueCommands) {
                when (val resolution = resolveTarget(sCommand)) {
                    TargetResolution.NotOwned, TargetResolution.ShardNotReady -> {
                        continue
                    }

                    is TargetResolution.MissingResource -> {
                        val misses = consecutiveMissingCounts.merge(sCommand.id, 1, Int::plus)!!
                        scheduledCommandDAO.recordFailure(sCommand, resolution.reason)
                        if (misses >= missingPruneThreshold) {
                            try {
                                scheduledCommandDAO.removeScheduledCommand(sCommand.id)
                            } catch (e: Exception) {
                                logger?.warning("Failed to prune scheduled command ${sCommand.id}", e)
                            }
                            consecutiveMissingCounts.remove(sCommand.id)
                            logger?.warning("Pruned scheduled command ${sCommand.id} after $misses consecutive missing resource checks: ${resolution.reason}")
                        } else {
                            try {
                                scheduledCommandDAO.updateLastRun(sCommand.id, computeBackoffLastRun(sCommand, now))
                            } catch (e: Exception) {
                                logger?.warning("Failed to update backoff last_run for scheduled command ${sCommand.id}", e)
                            }
                        }
                        failedCount++
                    }

                    is TargetResolution.Ready -> {
                        try {
                            dispatchCommand(sCommand, resolution.jda)
                            scheduledCommandDAO.updateLastRun(sCommand.id, now)
                            consecutiveMissingCounts.remove(sCommand.id)
                            metrics?.markScheduledCommandRan(sCommand)
                            commandRanCount++
                        } catch (e: Exception) {
                            try {
                                MDC.put("commandId", "" + sCommand.id)
                                logger?.warning("Failed to run scheduled command: " + sCommand.id, e)
                                scheduledCommandDAO.recordFailure(sCommand, e.toString())
                                try {
                                    scheduledCommandDAO.updateLastRun(sCommand.id, computeBackoffLastRun(sCommand, now))
                                } catch (updateErr: Exception) {
                                    logger?.warning("Failed to update backoff last_run for scheduled command ${sCommand.id}", updateErr)
                                }
                                failedCount++
                            } finally {
                                MDC.clear()
                            }
                        }
                    }
                }

                if (commandRanCount + failedCount >= maxToRun) {
                    break
                }
            }

            val runtime = (clock() - startTime).coerceAtLeast(0L)
            scheduledCommandDAO.recordRunComplete(commandRanCount, runtime, failedCount)
            logger?.info("Finished scheduled command task. Commands run: $commandRanCount")
        } catch (e: Exception) {
            logger?.severe("Problem in scheduled command task", e)
        }
    }

    companion object {
        private fun defaultResolveTarget(cmd: ScheduledCommand): TargetResolution {
            val shardingManager = ShardingManager.getInstance() ?: return TargetResolution.ShardNotReady
            if (!shardingManager.ownsGuildShard(cmd.guild)) {
                return TargetResolution.NotOwned
            }
            val shard = shardingManager.getLocalShardForGuild(cmd.guild)
            if (shard == null || shard.jda.status != JDA.Status.CONNECTED) {
                return TargetResolution.ShardNotReady
            }
            val jda = shard.jda
            if (jda.getGuildById(cmd.guild) == null) {
                return TargetResolution.MissingResource("Guild ${cmd.guild} not found on connected shard ${shard.id}")
            }
            if (jda.getTextChannelById(cmd.channel) == null) {
                return TargetResolution.MissingResource("Channel ${cmd.channel} not found in guild ${cmd.guild}")
            }
            return TargetResolution.Ready(jda)
        }

        private fun defaultDispatchCommand(cmd: ScheduledCommand, jda: JDA) {
            val event = ScheduledCommandUtils.generateSimulatedMessageReceivedEvent(cmd, jda)
            val client = ShardingManager.getInstance().commandClientImpl
                ?: throw IllegalStateException("CommandClientImpl is not initialized")
            client.onEvent(event)
        }
    }
}