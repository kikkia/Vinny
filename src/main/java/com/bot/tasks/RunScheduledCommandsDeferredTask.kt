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
    private val undeliverableBackoffMs: Long = 60 * 60 * 1000L,
    private val undeliverablePruneMinCount: Int = 3,
    private val undeliverablePruneDurationMs: Long = 24 * 60 * 60 * 1000L,
    private val undeliverableFailureLogIntervalMs: Long = 60 * 60 * 1000L,
    private val logger: Logger? = Logger(RunScheduledCommandsDeferredTask::class.java.name)
) : Runnable {

    sealed class TargetResolution {
        object NotOwned : TargetResolution()
        object ShardNotReady : TargetResolution()
        data class MissingResource(val reason: String) : TargetResolution()
        data class Undeliverable(val reason: String) : TargetResolution()
        data class Ready(val jda: JDA) : TargetResolution()
    }

    private data class UndeliverableState(
        val firstSeenAtMs: Long,
        val failureCount: Int,
        val lastFailureRecordedAtMs: Long
    )

    constructor() : this(
        scheduledCommandDAO = ScheduledCommandDAO.getInstance(),
        metrics = MetricsManager.instance,
        resolveTarget = ::defaultResolveTarget,
        dispatchCommand = ::defaultDispatchCommand,
        logger = Logger(RunScheduledCommandsDeferredTask::class.java.name)
    )

    private val consecutiveMissingCounts = ConcurrentHashMap<Int, Int>()
    private val undeliverableStates = ConcurrentHashMap<Int, UndeliverableState>()

    private fun computeBackoffLastRun(sCommand: ScheduledCommand, now: Long, backoffMs: Long = failureBackoffMs): Long {
        val effectiveBackoff = minOf(backoffMs, sCommand.interval.coerceAtLeast(1L))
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
                            undeliverableStates.remove(sCommand.id)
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

                    is TargetResolution.Undeliverable -> {
                        val prev = undeliverableStates[sCommand.id]
                        val shouldLogFailure: Boolean
                        val state = if (prev == null) {
                            shouldLogFailure = true
                            UndeliverableState(firstSeenAtMs = now, failureCount = 1, lastFailureRecordedAtMs = now)
                        } else {
                            shouldLogFailure = (now - prev.lastFailureRecordedAtMs) >= undeliverableFailureLogIntervalMs
                            prev.copy(
                                failureCount = prev.failureCount + 1,
                                lastFailureRecordedAtMs = if (shouldLogFailure) now else prev.lastFailureRecordedAtMs
                            )
                        }
                        undeliverableStates[sCommand.id] = state

                        val durationMs = now - state.firstSeenAtMs
                        if (state.failureCount >= undeliverablePruneMinCount && durationMs >= undeliverablePruneDurationMs) {
                            scheduledCommandDAO.recordFailure(
                                sCommand,
                                "Pruned after ${state.failureCount} undeliverable checks over ${durationMs / 3_600_000L}h: ${resolution.reason}"
                            )
                            try {
                                scheduledCommandDAO.removeScheduledCommand(sCommand.id)
                            } catch (e: Exception) {
                                logger?.warning("Failed to prune undeliverable scheduled command ${sCommand.id}", e)
                            }
                            undeliverableStates.remove(sCommand.id)
                            consecutiveMissingCounts.remove(sCommand.id)
                            logger?.warning("Pruned undeliverable scheduled command ${sCommand.id} after ${state.failureCount} checks over ${durationMs / 3_600_000L}h: ${resolution.reason}")
                        } else {
                            if (shouldLogFailure) {
                                scheduledCommandDAO.recordFailure(sCommand, resolution.reason)
                            }
                            try {
                                scheduledCommandDAO.updateLastRun(
                                    sCommand.id,
                                    computeBackoffLastRun(sCommand, now, undeliverableBackoffMs)
                                )
                            } catch (e: Exception) {
                                logger?.warning("Failed to update backoff last_run for undeliverable scheduled command ${sCommand.id}", e)
                            }
                        }
                        failedCount++
                    }

                    is TargetResolution.Ready -> {
                        try {
                            dispatchCommand(sCommand, resolution.jda)
                            scheduledCommandDAO.updateLastRun(sCommand.id, now)
                            consecutiveMissingCounts.remove(sCommand.id)
                            undeliverableStates.remove(sCommand.id)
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
            val channel = jda.getTextChannelById(cmd.channel)
                ?: return TargetResolution.MissingResource("Channel ${cmd.channel} not found in guild ${cmd.guild}")
            if (!ScheduledCommandUtils.canDeliverToChannel(channel)) {
                return TargetResolution.Undeliverable("Cannot send messages or manage webhooks in channel ${cmd.channel} in guild ${cmd.guild}")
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