package tasks

import com.bot.ShardingManager
import com.bot.db.ScheduledCommandDAO
import com.bot.tasks.RunScheduledCommandsDeferredTask
import com.bot.tasks.RunScheduledCommandsDeferredTask.TargetResolution
import com.bot.utils.Logger
import net.dv8tion.jda.api.JDA
import org.h2.jdbcx.JdbcDataSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import java.sql.Connection
import java.util.UUID

class RunScheduledCommandsDeferredTaskTest {

    private data class RunRow(val commandsRun: Int, val failedCommands: Int)

    private fun createH2DataSource(): JdbcDataSource {
        val dbName = "sched_test_${UUID.randomUUID().toString().replace("-", "")}"
        val ds = JdbcDataSource()
        ds.setURL("jdbc:h2:mem:$dbName;MODE=MySQL;DB_CLOSE_DELAY=-1")
        ds.user = "sa"
        ds.password = ""
        ds.connection.use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute(
                    """
                    CREATE TABLE scheduled_command (
                        id INT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                        command VARCHAR(511) NOT NULL,
                        guild VARCHAR(255) NOT NULL,
                        channel VARCHAR(255) NOT NULL,
                        author VARCHAR(255) NOT NULL,
                        interval_time BIGINT NOT NULL,
                        last_run BIGINT NOT NULL
                    )
                    """.trimIndent()
                )
                stmt.execute(
                    """
                    CREATE TABLE scheduled_command_runs (
                        id INT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                        finished TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                        runtime BIGINT NOT NULL,
                        commands_run INT NOT NULL,
                        failed_commands INT
                    )
                    """.trimIndent()
                )
                stmt.execute(
                    """
                    CREATE TABLE scheduled_command_failures (
                        id INT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                        command_id INT NOT NULL,
                        attempted TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                        message TEXT NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }
        return ds
    }

    private fun insertCommand(
        conn: Connection,
        command: String,
        guild: String,
        channel: String,
        author: String,
        intervalTime: Long,
        lastRun: Long
    ): Int {
        conn.prepareStatement(
            "INSERT INTO scheduled_command(command, guild, channel, author, interval_time, last_run) VALUES (?,?,?,?,?,?)",
            java.sql.Statement.RETURN_GENERATED_KEYS
        ).use { ps ->
            ps.setString(1, command)
            ps.setString(2, guild)
            ps.setString(3, channel)
            ps.setString(4, author)
            ps.setLong(5, intervalTime)
            ps.setLong(6, lastRun)
            ps.executeUpdate()
            ps.generatedKeys.use { rs ->
                assertTrue(rs.next())
                return rs.getInt(1)
            }
        }
    }

    private fun getLastRun(ds: JdbcDataSource, id: Int): Long? {
        ds.connection.use { conn ->
            conn.prepareStatement("SELECT last_run FROM scheduled_command WHERE id = ?").use { ps ->
                ps.setInt(1, id)
                ps.executeQuery().use { rs ->
                    return if (rs.next()) rs.getLong(1) else null
                }
            }
        }
    }

    private fun getFailureCount(ds: JdbcDataSource, commandId: Int): Int {
        ds.connection.use { conn ->
            conn.prepareStatement("SELECT COUNT(*) FROM scheduled_command_failures WHERE command_id = ?").use { ps ->
                ps.setInt(1, commandId)
                ps.executeQuery().use { rs ->
                    assertTrue(rs.next())
                    return rs.getInt(1)
                }
            }
        }
    }

    private fun getRuns(ds: JdbcDataSource): List<RunRow> {
        val runs = mutableListOf<RunRow>()
        ds.connection.use { conn ->
            conn.prepareStatement("SELECT commands_run, failed_commands FROM scheduled_command_runs ORDER BY id ASC").use { ps ->
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        runs.add(RunRow(rs.getInt("commands_run"), rs.getInt("failed_commands")))
                    }
                }
            }
        }
        return runs
    }

    private fun <T> withMockedLogger(block: () -> T): T {
        return mockConstruction(Logger::class.java).use {
            block()
        }
    }

    @Test
    fun testOtherShardAndFailingCommandsDoNotStarveHealthyCommandsAndBackOff() {
        withMockedLogger {
            val ds = createH2DataSource()
            val dao = ScheduledCommandDAO(ds)
            val jda = mock(JDA::class.java)

            val interval = 600_000L // 10 minutes
            val failureBackoff = 300_000L // 5 minutes
            var now = 1_000_000_000L

            val otherShardIds = mutableSetOf<Int>()
            val failingIds = mutableSetOf<Int>()
            val healthyIds = mutableSetOf<Int>()

            ds.connection.use { conn ->
                // Seed 70 other-shard commands with earliest due time so they sort FIRST
                for (i in 1..70) {
                    val id = insertCommand(conn, "~ping", "other-$i", "ch-other", "u1", interval, now - interval - 10_000L + i)
                    otherShardIds.add(id)
                }
                // Seed 10 failing commands next
                for (i in 1..10) {
                    val id = insertCommand(conn, "~fail", "fail-$i", "ch-fail", "u1", interval, now - interval - 5_000L + i)
                    failingIds.add(id)
                }
                // Seed 30 healthy commands after them
                for (i in 1..30) {
                    val id = insertCommand(conn, "~ok", "ok-$i", "ch-ok", "u1", interval, now - interval - 1_000L + i)
                    healthyIds.add(id)
                }
            }

            val dispatched = mutableListOf<Int>()
            val task = RunScheduledCommandsDeferredTask(
                scheduledCommandDAO = dao,
                metrics = null,
                resolveTarget = { cmd ->
                    if (cmd.id in otherShardIds) TargetResolution.NotOwned else TargetResolution.Ready(jda)
                },
                dispatchCommand = { cmd, _ ->
                    dispatched.add(cmd.id)
                    if (cmd.id in failingIds) {
                        throw RuntimeException("simulated failure for ${cmd.id}")
                    }
                },
                clock = { now },
                maxToRun = 60,
                fetchLimit = 500,
                missingPruneThreshold = 3,
                failureBackoffMs = failureBackoff,
                logger = null
            )

            // Tick 1
            val tick1Time = now
            task.run()

            // Other-shard commands are silently skipped and never starve healthy commands
            for (id in otherShardIds) {
                assertFalse("Other-shard command $id must not be dispatched", id in dispatched)
                assertEquals("Other-shard command $id must not record failures", 0, getFailureCount(ds, id))
                val lastRun = getLastRun(ds, id)!!
                assertTrue("Other-shard command $id last_run must remain before due threshold", lastRun < tick1Time - interval)
            }

            // All 30 healthy commands ran on tick 1
            val ranHealthy = dispatched.filter { it in healthyIds }.toSet()
            assertEquals("All 30 healthy commands should run on tick 1", healthyIds, ranHealthy)
            for (id in healthyIds) {
                assertEquals(tick1Time, getLastRun(ds, id))
                assertEquals(0, getFailureCount(ds, id))
            }

            // All 10 failing commands failed once and backed off
            val attemptedFailing = dispatched.filter { it in failingIds }.toSet()
            assertEquals("All 10 failing commands should be attempted on tick 1", failingIds, attemptedFailing)
            val expectedBackoffLastRun = tick1Time + failureBackoff - interval
            for (id in failingIds) {
                assertEquals(1, getFailureCount(ds, id))
                assertEquals(expectedBackoffLastRun, getLastRun(ds, id))
            }

            val runsAfterTick1 = getRuns(ds)
            assertEquals(1, runsAfterTick1.size)
            assertEquals(RunRow(commandsRun = 30, failedCommands = 10), runsAfterTick1[0])

            // Tick 2: 9 seconds later — backed-off failing commands must NOT be due again
            dispatched.clear()
            now += 9_000L
            task.run()

            assertTrue("No commands should run or retry 9s later, but saw: $dispatched", dispatched.isEmpty())
            for (id in failingIds) {
                assertEquals("Failing command $id should still have only 1 failure", 1, getFailureCount(ds, id))
            }
            val runsAfterTick2 = getRuns(ds)
            assertEquals(2, runsAfterTick2.size)
            assertEquals(RunRow(commandsRun = 0, failedCommands = 0), runsAfterTick2[1])
        }
    }

    @Test
    fun testMissingResourcePrunesAfterThresholdWhileShardNotReadyNeverFailsOrPrunes() {
        withMockedLogger {
            val ds = createH2DataSource()
            val dao = ScheduledCommandDAO(ds)

            val interval = 600_000L
            val failureBackoff = 300_000L
            var now = 2_000_000_000L
            val initialLastRun = now - interval - 1_000L

            var notReadyId = 0
            var missingId = 0
            ds.connection.use { conn ->
                notReadyId = insertCommand(conn, "~ping", "guild-not-ready", "ch-1", "u1", interval, initialLastRun)
                missingId = insertCommand(conn, "~ping", "guild-missing", "ch-2", "u1", interval, initialLastRun)
            }

            val task = RunScheduledCommandsDeferredTask(
                scheduledCommandDAO = dao,
                metrics = null,
                resolveTarget = { cmd ->
                    when (cmd.id) {
                        notReadyId -> TargetResolution.ShardNotReady
                        missingId -> TargetResolution.MissingResource("Guild not found")
                        else -> TargetResolution.NotOwned
                    }
                },
                dispatchCommand = { _, _ -> fail("Should not dispatch non-ready commands") },
                clock = { now },
                maxToRun = 60,
                fetchLimit = 500,
                missingPruneThreshold = 3,
                failureBackoffMs = failureBackoff,
                logger = null
            )

            // Miss 1
            task.run()
            assertEquals(1, getFailureCount(ds, missingId))
            assertEquals(now + failureBackoff - interval, getLastRun(ds, missingId))
            assertEquals(0, getFailureCount(ds, notReadyId))
            assertEquals(initialLastRun, getLastRun(ds, notReadyId))

            // Miss 2 (advance past backoff)
            now += failureBackoff + 1_000L
            task.run()
            assertEquals(2, getFailureCount(ds, missingId))
            assertEquals(now + failureBackoff - interval, getLastRun(ds, missingId))
            assertEquals(0, getFailureCount(ds, notReadyId))
            assertEquals(initialLastRun, getLastRun(ds, notReadyId))

            // Miss 3 -> pruned
            now += failureBackoff + 1_000L
            task.run()
            assertEquals(3, getFailureCount(ds, missingId))
            assertNull("Missing command should be pruned after 3 consecutive misses", getLastRun(ds, missingId))
            assertEquals(0, getFailureCount(ds, notReadyId))
            assertEquals(initialLastRun, getLastRun(ds, notReadyId))

            // Ticks 4 & 5 -> ShardNotReady still never fails or prunes
            repeat(2) {
                now += failureBackoff + 1_000L
                task.run()
                assertEquals(0, getFailureCount(ds, notReadyId))
                assertEquals(initialLastRun, getLastRun(ds, notReadyId))
            }
            assertEquals(3, getFailureCount(ds, missingId))
        }
    }

    @Test
    fun testComputeShardIdUsesDiscordFormulaAndValidatesTotalShards() {
        val guildIds = listOf(
            "175928847299117063",
            "81384788765712384",
            "123456789012345678",
            "999999999999999999",
            "18446744073709551615" // max unsigned 64-bit
        )
        val shardCounts = listOf(1, 2, 4, 8, 16)

        for (guildId in guildIds) {
            val raw = java.lang.Long.parseUnsignedLong(guildId)
            for (totalShards in shardCounts) {
                val expected = ((raw ushr 22) % totalShards).toInt()
                assertEquals(
                    "Mismatch for guildId=$guildId, totalShards=$totalShards",
                    expected,
                    ShardingManager.computeShardId(guildId, totalShards)
                )
            }
        }

        for (invalid in listOf(0, -1, -10)) {
            try {
                ShardingManager.computeShardId("175928847299117063", invalid)
                fail("Expected IllegalArgumentException for totalShards=$invalid")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun testUndeliverableBacksOffThrottlesFailuresAndPrunesAfter24Hours() {
        mockConstruction(Logger::class.java).use {
            val ds = createH2DataSource()
            val dao = ScheduledCommandDAO(ds)
            val interval = 10 * 60 * 1000L // 10 min
            val hourMs = 60 * 60 * 1000L
            val dayMs = 24 * hourMs
            var now = 5_000_000_000L
            val initialLastRun = now - interval - 1_000L

            var cmdId = 0
            ds.connection.use { conn ->
                cmdId = insertCommand(conn, "~r34 test", "guild-1", "ch-1", "u1", interval, initialLastRun)
            }

            val task = RunScheduledCommandsDeferredTask(
                scheduledCommandDAO = dao,
                metrics = null,
                resolveTarget = { TargetResolution.Undeliverable("No SEND_MESSAGES or MANAGE_WEBHOOKS") },
                dispatchCommand = { _, _ -> fail("Should not dispatch undeliverable command") },
                clock = { now },
                undeliverableBackoffMs = hourMs,
                undeliverablePruneMinCount = 3,
                undeliverablePruneDurationMs = dayMs,
                undeliverableFailureLogIntervalMs = hourMs,
                logger = null
            )

            // Hit 1 at t=0: backs off, logs 1 failure, NOT pruned
            task.run()
            assertEquals(1, getFailureCount(ds, cmdId))
            assertEquals(now, getLastRun(ds, cmdId)) // clamped to <= now since backoff(1h) > interval(10m)

            // Hit 2 at t=10m: still within 1h log throttle & < 24h duration
            now += 10 * 60 * 1000L
            task.run()
            assertEquals(1, getFailureCount(ds, cmdId))
            assertEquals(now, getLastRun(ds, cmdId))

            // Hit 3 at t=20m: 3 hits total, still < 24h duration & within 1h throttle -> NOT pruned
            now += 10 * 60 * 1000L
            task.run()
            assertEquals(1, getFailureCount(ds, cmdId))
            assertEquals(now, getLastRun(ds, cmdId))

            // Hit 4 at t=24h+1m: >= 3 hits AND >= 24h -> pruned + prune failure recorded
            now = 5_000_000_000L + dayMs + 60_000L
            task.run()
            assertNull("Undeliverable command should be pruned after 24h+", getLastRun(ds, cmdId))
            assertEquals(2, getFailureCount(ds, cmdId))
        }
    }

    @Test
    fun testUndeliverableStateResetsWhenPermissionRecovers() {
        mockConstruction(Logger::class.java).use {
            val ds = createH2DataSource()
            val dao = ScheduledCommandDAO(ds)
            val interval = 10 * 60 * 1000L
            val hourMs = 60 * 60 * 1000L
            val dayMs = 24 * hourMs
            var now = 8_000_000_000L
            val initialLastRun = now - interval - 1_000L
            val jda = mock(JDA::class.java)
            var currentResolution: TargetResolution = TargetResolution.Undeliverable("No perms")
            var dispatchCount = 0

            var cmdId = 0
            ds.connection.use { conn ->
                cmdId = insertCommand(conn, "~say hi", "guild-1", "ch-1", "u1", interval, initialLastRun)
            }

            val task = RunScheduledCommandsDeferredTask(
                scheduledCommandDAO = dao,
                metrics = null,
                resolveTarget = { currentResolution },
                dispatchCommand = { _, _ -> dispatchCount++ },
                clock = { now },
                undeliverableBackoffMs = hourMs,
                undeliverablePruneMinCount = 3,
                undeliverablePruneDurationMs = dayMs,
                undeliverableFailureLogIntervalMs = hourMs,
                logger = null
            )

            // Undeliverable at t=0 and t=12h
            task.run()
            now += 12 * hourMs
            task.run()
            assertEquals(2, getFailureCount(ds, cmdId))
            assertEquals(now, getLastRun(ds, cmdId))

            // Permission restored at t=18h -> resets tracking
            now += 6 * hourMs
            currentResolution = TargetResolution.Ready(jda)
            task.run()
            assertEquals(1, dispatchCount)

            // Undeliverable again at t=25h (past original t=0 + 24h) -> must NOT prune
            now += 7 * hourMs
            currentResolution = TargetResolution.Undeliverable("No perms again")
            task.run()
            assertEquals(now, getLastRun(ds, cmdId))
            assertEquals(3, getFailureCount(ds, cmdId))
        }
    }
}
