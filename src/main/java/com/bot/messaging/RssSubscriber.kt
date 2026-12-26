package com.bot.messaging

import com.bot.ShardingManager
import com.bot.metrics.MetricsManager
import com.bot.models.RssProvider
import com.bot.models.RssUpdate
import com.bot.utils.Logger
import com.bot.utils.RssUtils
import com.bot.utils.VinnyConfig
import io.nats.client.Connection
import io.nats.client.Consumer
import io.nats.client.Dispatcher
import io.nats.client.ErrorListener
import io.nats.client.Message
import io.nats.client.Nats
import io.nats.client.Options
import net.dv8tion.jda.api.JDA
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class RssSubscriber internal constructor(
    val natsConnection: Connection,
    private val subject: String,
    val shardingManager: ShardingManager?,
    val metricsManager: MetricsManager?,
    private val workerPool: ExecutorService,
    private val shardLookup: (String) -> JDA? = { shardingManager?.getShardForChannel(it) },
    private val deliveryHandler: (RssUpdate, JDA) -> Unit = RssUtils::sendRssUpdate,
    val logger: Logger? = null
) : AutoCloseable {

    private val closed = AtomicBoolean(false)
    private val rssDispatcher: Dispatcher = natsConnection.createDispatcher { msg ->
        handleRawMessage(msg.data)
    }

    init {
        rssDispatcher.subscribe(subject)
    }

    constructor(config: VinnyConfig) : this(
        config = config,
        logger = Logger(RssSubscriber::class.java.simpleName),
        metricsManager = MetricsManager.instance
    )

    private constructor(
        config: VinnyConfig,
        logger: Logger,
        metricsManager: MetricsManager?
    ) : this(
        natsConnection = connectNats(config, logger),
        subject = requireNotNull(config.rssConfig.natsSubject) { "RSS NATS subject must not be null" },
        shardingManager = ShardingManager.getInstance(),
        metricsManager = metricsManager,
        workerPool = createWorkerPool(metricsManager, logger),
        logger = logger
    )

    internal fun handleRawMessage(data: ByteArray) {
        val update = try {
            val json = JSONObject(String(data, StandardCharsets.UTF_8))
            RssUtils.mapJsonToUpdate(json)
        } catch (e: Exception) {
            logger?.warning("Failed to parse malformed RSS message", e)
            metricsManager?.markRssEventMalformed()
            return
        }

        val provider = RssProvider.getProvider(update.provider)
        try {
            metricsManager?.markRssEventReceived(provider)
        } catch (e: Exception) {
            logger?.warning("Failed to record RSS received metric", e)
        }

        try {
            workerPool.execute {
                try {
                    val jda = shardLookup(update.channel)
                    if (jda == null) {
                        metricsManager?.markRssEventChannelNotFound(provider, update.channel)
                    } else {
                        deliveryHandler(update, jda)
                    }
                } catch (e: Exception) {
                    logger?.warning("Failed to deliver RSS update for channel ${update.channel}", e)
                }
            }
        } catch (e: RejectedExecutionException) {
            logger?.warning("RSS worker pool rejected RSS event for channel ${update.channel}", e)
            metricsManager?.markRssEventDropped()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            natsConnection.closeDispatcher(rssDispatcher)
        } catch (_: Exception) {
        }
        try {
            natsConnection.drain(Duration.ofSeconds(5))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            try {
                natsConnection.close()
            } catch (_: Exception) {
            }
        } catch (_: Exception) {
            try {
                natsConnection.close()
            } catch (_: Exception) {
            }
        }
        workerPool.shutdown()
        try {
            if (!workerPool.awaitTermination(5, TimeUnit.SECONDS)) {
                workerPool.shutdownNow()
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            workerPool.shutdownNow()
        }
    }

    companion object {
        private fun connectNats(config: VinnyConfig, logger: Logger): Connection {
            val options = Options.Builder()
                .server(config.rssConfig.natsAddress)
                .token(config.rssConfig.natsPassword)
                .maxReconnects(-1)
                .reconnectWait(Duration.ofSeconds(2))
                .connectionListener { _, type ->
                    logger.info("NATS connection state changed: $type")
                }
                .errorListener(object : ErrorListener {
                    override fun errorOccurred(conn: Connection, error: String) {
                        logger.warning("NATS error occurred: $error")
                    }

                    override fun exceptionOccurred(conn: Connection, exp: Exception) {
                        logger.warning("NATS exception occurred", exp)
                    }

                    override fun slowConsumerDetected(conn: Connection, consumer: Consumer) {
                        logger.warning("NATS slow consumer detected: $consumer")
                    }

                    override fun messageDiscarded(conn: Connection, msg: Message) {
                        logger.warning("NATS message discarded on subject ${msg.subject}")
                    }
                })
                .build()
            return Nats.connect(options)
        }

        internal fun createWorkerPool(metricsManager: MetricsManager?, logger: Logger?): ExecutorService {
            val threadCounter = AtomicInteger(1)
            val threadFactory = ThreadFactory { runnable ->
                Thread(runnable, "rss-worker-${threadCounter.getAndIncrement()}").apply {
                    isDaemon = true
                }
            }
            val rejectedHandler = RejectedExecutionHandler { _, _ ->
                logger?.warning("RSS worker pool saturated; dropping RSS event")
                metricsManager?.markRssEventDropped()
            }
            return ThreadPoolExecutor(
                4,
                8,
                60L,
                TimeUnit.SECONDS,
                ArrayBlockingQueue(1024),
                threadFactory,
                rejectedHandler
            )
        }
    }
}