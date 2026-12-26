package com.bot;

import com.bot.db.*;
import com.bot.metrics.MetricsManager;
import com.bot.models.BannedImage;
import com.bot.models.InternalGuild;
import com.bot.models.InternalShard;
import com.bot.models.UsageLevel;
import com.bot.tasks.AddFreshGuildDeferredTask;
import com.bot.tasks.LeaveGuildDeferredTask;
import com.bot.tasks.ResumeAudioTask;
import com.bot.utils.AliasUtils;
import com.bot.utils.HttpUtils;
import com.bot.utils.Logger;
import com.bot.utils.VinnyConfig;
import com.bot.voice.GuildVoiceConnection;
import com.bot.voice.GuildVoiceProvider;
import com.jagrosh.jdautilities.command.impl.CommandClientImpl;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel;
import net.dv8tion.jda.api.events.GenericEvent;
import net.dv8tion.jda.api.events.channel.ChannelCreateEvent;
import net.dv8tion.jda.api.events.channel.ChannelDeleteEvent;
import net.dv8tion.jda.api.events.channel.update.ChannelUpdateNameEvent;
import net.dv8tion.jda.api.events.guild.GuildJoinEvent;
import net.dv8tion.jda.api.events.guild.GuildLeaveEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberJoinEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberRemoveEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberRoleAddEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberRoleRemoveEvent;
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.events.session.ShutdownEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import org.jetbrains.annotations.NotNull;

import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;

public class Bot extends ListenerAdapter {
	private final Logger LOGGER;

	private final VinnyConfig config;

	private final GuildDAO guildDAO;
	private final MembershipDAO membershipDAO;
	private final ChannelDAO channelDAO;
	private final BannedImageDAO bannedImageDAO;
	private final UserDAO userDAO;
	private final MetricsManager metricsManager;
	private final ExecutorService executor;
	private final GuildVoiceProvider guildVoiceProvider;
	private final ShardingManager shardingManager;

	public final static String SUPPORT_INVITE_LINK = "https://discord.gg/XMwyzxZ";


	Bot() {
		this((ShardingManager) null);
	}

	Bot(ShardingManager shardingManager) {
		this.config = VinnyConfig.Companion.instance();

		guildDAO = GuildDAO.getInstance();
		membershipDAO = MembershipDAO.getInstance();
		channelDAO = ChannelDAO.getInstance();
		userDAO = UserDAO.getInstance();
		bannedImageDAO = BannedImageDAO.getInstance();

		LOGGER = new Logger(Bot.class.getName());
		metricsManager = MetricsManager.Companion.getInstance();
		executor = createBoundedExecutor(LOGGER);
		guildVoiceProvider = GuildVoiceProvider.Companion.getInstance();
		this.shardingManager = shardingManager;
	}

	Bot(VinnyConfig config,
		GuildDAO guildDAO,
		MembershipDAO membershipDAO,
		ChannelDAO channelDAO,
		BannedImageDAO bannedImageDAO,
		UserDAO userDAO,
		MetricsManager metricsManager,
		ExecutorService executor,
		GuildVoiceProvider guildVoiceProvider,
		ShardingManager shardingManager) {
		this.config = config;
		this.guildDAO = guildDAO;
		this.membershipDAO = membershipDAO;
		this.channelDAO = channelDAO;
		this.bannedImageDAO = bannedImageDAO;
		this.userDAO = userDAO;
		this.metricsManager = metricsManager;
		this.executor = executor;
		this.guildVoiceProvider = guildVoiceProvider;
		this.shardingManager = shardingManager;
		this.LOGGER = null;
	}

	private static ExecutorService createBoundedExecutor(Logger logger) {
		AtomicInteger threadIndex = new AtomicInteger(1);
		return new ThreadPoolExecutor(
				16,
				64,
				60L,
				TimeUnit.SECONDS,
				new ArrayBlockingQueue<>(2048),
				runnable -> {
					Thread thread = new Thread(runnable, "bot-event-worker-" + threadIndex.getAndIncrement());
					thread.setDaemon(true);
					return thread;
				},
				(runnable, exec) -> {
					if (logger != null) {
						logger.warning("Dropping event task because bot event executor queue is full (active="
								+ exec.getActiveCount() + ", queueSize=" + exec.getQueue().size() + ")");
					}
				}
		);
	}

	private void logInfo(String message) {
		if (LOGGER != null) {
			LOGGER.info(message);
		}
	}

	private void logWarning(String message) {
		if (LOGGER != null) {
			LOGGER.warning(message);
		}
	}

	private void logWarning(String message, Exception e) {
		if (LOGGER != null) {
			LOGGER.warning(message, e);
		}
	}

	private void logSevere(String message, Exception e) {
		if (LOGGER != null) {
			LOGGER.log(Level.SEVERE, message, e);
		}
	}

	@Override
	public void onReady(ReadyEvent event) {
		ShardingManager manager = this.shardingManager != null ? this.shardingManager : ShardingManager.getInstance();
		if (manager != null) {
			manager.putShard(new InternalShard(event.getJDA()));
		} else {
			logWarning("ShardingManager was null during onReady");
		}
		logInfo("Shard: " + event.getJDA().getShardInfo().getShardId() + " ready");

		if (config != null && config.getBotConfig().getDataLoader()) {
			DataLoader.LoadThread t = null;
			try {
				t = new DataLoader.LoadThread(event.getJDA(), System.currentTimeMillis());
				t.start();
			} catch (SQLException e) {
				e.printStackTrace();
			}
		}

		executor.submit(new ResumeAudioTask(event));

		super.onReady(event);
	}

	@Override
	public void onMessageReceived(@NotNull MessageReceivedEvent event) {
		if (event.isFromGuild()) {
			onGuildMessageReceived(event);
		}
		super.onMessageReceived(event);
	}

	public void onGuildMessageReceived(MessageReceivedEvent event) {
		if (event.getAuthor().isBot() || event.isWebhookMessage()) {
			return;
		}
		executor.execute(() -> {
			InternalGuild guild = guildDAO.getGuildById(event.getGuild().getId());
			if (guild == null) {
				logWarning("Guild not present when message received");
				guildDAO.addFreshGuild(event.getGuild());
				guild = guildDAO.getGuildById(event.getGuild().getId(), false);
			}
			MessageReceivedEvent aliasEvent = AliasUtils.getAliasMessageEvent(event, guild, null, null);

			if (aliasEvent != null) {
				// Alias matched, send it!
				ShardingManager manager = this.shardingManager != null ? this.shardingManager : ShardingManager.getInstance();
				if (manager != null) {
					CommandClientImpl client = manager.getCommandClientImpl();
					// Null check cause we need to get the impl class here
					if (client != null) {
						// Execute the forged alias command
						client.onEvent(aliasEvent);
					}
					else {
						logWarning("Command client was null???");
					}
				} else {
					logWarning("ShardingManager was null when handling alias command");
				}
			}

			// Experimental, testing banned images based on neuralhash
			if (event.getMessage().getAttachments().size() > 0 && event.getMessage().getAttachments().get(0).isImage()) {
				// Scan for banned image
				List<BannedImage> bannedImages = bannedImageDAO.getAllInGuild(event.getGuild().getId());
				if (bannedImages.size() > 0) {
					String hash = HttpUtils.getHashforImage(event.getMessage().getAttachments().get(0).getUrl());
					if (bannedImages.stream().anyMatch(i -> i.getHash().equals(hash))) {
						// Banned image found, delete
						event.getMessage().delete().queue();
					}
				}
			}

		});
	}

	@Override
	public void onGenericEvent(@NotNull GenericEvent event) {
		metricsManager.markDiscordEvent(event.getJDA().getShardInfo().getShardId());
		super.onGenericEvent(event);
	}

	@Override
	public void onGuildVoiceUpdate(@NotNull GuildVoiceUpdateEvent event) {
		executor.execute(() -> checkVoiceLobby(event));
		super.onGuildVoiceUpdate(event);
	}

	@Override
	public void onGuildMemberJoin(GuildMemberJoinEvent event) {
		executor.execute(() -> membershipDAO.addUserToGuild(event.getUser(), event.getGuild()));
	}

	@Override
	public void onGuildMemberRemove(@NotNull GuildMemberRemoveEvent event) {
		executor.execute(() -> membershipDAO.removeUserMembershipToGuild(event.getUser().getId(), event.getGuild().getId()));
		super.onGuildMemberRemove(event);
	}

	@Override
	public void onGuildJoin(GuildJoinEvent guildJoinEvent) {
		executor.submit(new AddFreshGuildDeferredTask(guildJoinEvent));
	}

	@Override
	public void onGuildLeave(GuildLeaveEvent guildLeaveEvent) {
		executor.submit(new LeaveGuildDeferredTask(guildLeaveEvent));
	}

	@Override
	public void onGuildMemberRoleAdd(@NotNull GuildMemberRoleAddEvent event) {
		// Hardcoded for now since not much time to work on project, and really needs a rework anyways.
		// Checks for donor role assigned on support server

		// TODO: Generify this into some Eval level from roles for member helper
		if (event.getGuild().getId().equals("294900956078800897")) {
			String assignedId = event.getRoles().get(0).getId();
			if (assignedId.equals("638201929591423010") || assignedId.equals("638202019152265226") || assignedId.equals("1106473246230073364")) {
				try {
					userDAO.setUsageLevel(UsageLevel.DONOR, event.getUser().getId());
				} catch (SQLException throwable) {
					logSevere("Failed to assign usage level", throwable);
				}
			}
			else if (assignedId.equals("1106638822252490832") || assignedId.equals("1106473242551664651")) {
				try {
					userDAO.setUsageLevel(UsageLevel.UNLIMITED, event.getUser().getId());
				} catch (SQLException throwable) {
					logSevere("Failed to assign usage level", throwable);
				}
			}
		}
		super.onGuildMemberRoleAdd(event);
	}

	@Override
	public void onGuildMemberRoleRemove(@NotNull GuildMemberRoleRemoveEvent event) {
		// Hardcoded for now since not much time to work on project, and really needs a rework anyways.
		// Checks for donor role removed on support server

		// TODO: Generify this into some Eval level from roles for member helper
		if (event.getGuild().getId().equals("294900956078800897")) {
			String assignedId = event.getRoles().get(0).getId();
			if (assignedId.equals("638201929591423010")
					|| assignedId.equals("638202019152265226")
					|| assignedId.equals("1106473242551664651")
					|| assignedId.equals("1106473246230073364")) {
				try {
					userDAO.setUsageLevel(UsageLevel.BASIC, event.getUser().getId());
					membershipDAO.removeAllPremium(event.getUser().getId());
				} catch (SQLException throwables) {
					logSevere("Failed to assign usage level", throwables);
				}
			}
		}
		super.onGuildMemberRoleRemove(event);
	}

	@Override
	public void onChannelCreate(@NotNull ChannelCreateEvent event) {
		if (event.isFromType(ChannelType.TEXT) && event.isFromGuild()) {
			onTextChannelCreate(event);
		} else if (event.isFromGuild() && event.isFromType(ChannelType.VOICE)) {
			onVoiceChannelCreate(event);
		}

		super.onChannelCreate(event);
	}

	public void onTextChannelCreate(ChannelCreateEvent event) {
		executor.execute(() -> channelDAO.addTextChannel(event.getChannel().asTextChannel()));
	}

	public void onVoiceChannelCreate(ChannelCreateEvent event) {
		executor.execute(() -> channelDAO.addVoiceChannel(event.getChannel().asVoiceChannel()));
	}

	@Override
	public void onChannelDelete(@NotNull ChannelDeleteEvent event) {
		if (event.isFromGuild() && event.isFromType(ChannelType.TEXT)) {
			onTextChannelDelete(event);
		} else if (event.isFromGuild() && event.isFromType(ChannelType.VOICE)) {
			onVoiceChannelDelete(event);
		}

		super.onChannelDelete(event);
	}

	public void onTextChannelDelete(ChannelDeleteEvent event) {
		executor.execute(() -> {
			try {
				ScheduledCommandDAO.getInstance().removeAllScheduledInChannel(event.getChannel().getId());
				RssDAO.getInstance().removeAllSubsInChannel(event.getChannel().getId());
				channelDAO.removeTextChannel(event.getChannel().asTextChannel());
			} catch (SQLException e) {
				logWarning("Ran into error when removing text channel from db", e);
			}
		});
	}

	public void onVoiceChannelDelete(ChannelDeleteEvent event) {
		executor.execute(() -> channelDAO.removeVoiceChannel(event.getChannel().asVoiceChannel()));
	}

	@Override
	public void onChannelUpdateName(@NotNull ChannelUpdateNameEvent event) {
		if (event.isFromGuild() && event.isFromType(ChannelType.TEXT)) {
			onTextChannelUpdateName(event);
		} else if (event.isFromGuild() && event.isFromType(ChannelType.VOICE)) {
			onVoiceChannelUpdateName(event);
		}

		super.onChannelUpdateName(event);
	}

	public void onTextChannelUpdateName(ChannelUpdateNameEvent event) {
		executor.execute(() -> channelDAO.addTextChannel(event.getChannel().asTextChannel()));
	}

	public void onVoiceChannelUpdateName(ChannelUpdateNameEvent event) {
		executor.execute(() -> channelDAO.addVoiceChannel(event.getChannel().asVoiceChannel()));
	}

	@Override
	public void onShutdown(@NotNull ShutdownEvent event) {
		String shardId = event.getJDA() != null && event.getJDA().getShardInfo() != null
				? String.valueOf(event.getJDA().getShardInfo().getShardId())
				: "unknown";
		logInfo("Shard " + shardId + " shut down (code=" + event.getCloseCode() + "); keeping shared executor active");
		super.onShutdown(event);
	}

	public void shutdown() {
		executor.shutdown();
	}

	boolean isExecutorShutdown() {
		return executor.isShutdown();
	}

	private void checkVoiceLobby(GuildVoiceUpdateEvent event) {
		Guild guild = event.getGuild();
		GuildVoiceConnection conn = guildVoiceProvider.getGuildVoiceConnection(guild.getIdLong());
		if (conn == null) {
			return;
		}
		if (event.getMember().equals(guild.getSelfMember())) {
			if (event.getChannelJoined() == null) {
				// Kicked from voice, maybe message or save tmp playlist
				conn.cleanupPlayer();
				return;
			}
			// If we were moving channel we need to restart the ll connections. It seems to hang.
			if (event.getChannelLeft() != null) {
				conn.reconnect();
			}
		}

		if (conn.getGuild().getSelfMember().getVoiceState() == null || !conn.getGuild().getSelfMember().getVoiceState().inAudioChannel()) {
			conn.cleanupPlayer();
			return;
		}

		// if there are no humans left, then leave
		AudioChannel channel = conn.getCurrentVoiceChannel();
		if (channel == null) {
			conn.cleanupPlayer();
			return;
		}
		int users = 0;
		for (Member member : channel.getMembers()) {
			if (!member.getUser().isBot())
				users++;
		}
		if (users < 1) {
			conn.sendMessageToChannel("Leaving voice, no one is in the channel.");
			conn.cleanupPlayer();
		}
	}
}
