package com.bot.preferences;

import com.bot.db.GuildDAO;
import com.bot.models.InternalGuild;
import com.bot.utils.Logger;
import com.jagrosh.jdautilities.command.GuildSettingsManager;
import net.dv8tion.jda.api.entities.Guild;

import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;


public class GuildPreferencesManager implements GuildSettingsManager {
    private static final Logger LOGGER = new Logger(GuildPreferencesManager.class.getName());

    private final GuildDAO guildDAO;
    private final Executor executor;
    private final Set<String> pendingGuildAdds = ConcurrentHashMap.newKeySet();

    public GuildPreferencesManager() {
        this(GuildDAO.getInstance(), createDefaultExecutor());
    }

    public GuildPreferencesManager(GuildDAO guildDAO, Executor executor) {
        this.guildDAO = guildDAO;
        this.executor = executor;
    }

    private static Executor createDefaultExecutor() {
        AtomicInteger counter = new AtomicInteger(1);
        return new ThreadPoolExecutor(
                2,
                4,
                60L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(512),
                runnable -> {
                    Thread thread = new Thread(runnable, "guild-prefs-add-" + counter.getAndIncrement());
                    thread.setDaemon(true);
                    return thread;
                },
                (runnable, pool) -> LOGGER.warning("Dropping async addFreshGuild task: queue full")
        );
    }

    @Override
    public GuildPreferencesProvider getSettings(Guild g) {

        InternalGuild guild = guildDAO.getGuildById(g.getId(), true);
        if (guild == null) {
            // If guild is not in the db return nothing and insert asynchronously
            String guildId = g.getId();
            LOGGER.warning("Guild not found in db when getting settings: " + guildId);
            if (pendingGuildAdds.add(guildId)) {
                try {
                    executor.execute(() -> {
                        try {
                            guildDAO.addFreshGuild(g);
                        } catch (Exception e) {
                            LOGGER.warning("Failed async addFreshGuild for " + guildId, e);
                        } finally {
                            pendingGuildAdds.remove(guildId);
                        }
                    });
                } catch (RuntimeException e) {
                    pendingGuildAdds.remove(guildId);
                    LOGGER.warning("Failed to schedule async addFreshGuild for " + guildId, e);
                }
            }
            return null;
        }
        return guild.getGuildPreferencesProvider();
    }
}
