package com.bot.db;

import com.bot.caching.TextChannelCache;
import com.bot.db.mappers.TextChannelMapper;
import com.bot.db.mappers.VoiceChannelMapper;
import com.bot.models.Alias;
import com.bot.models.InternalTextChannel;
import com.bot.models.InternalVoiceChannel;
import com.bot.utils.DbHelpers;
import com.bot.utils.Logger;
import com.zaxxer.hikari.HikariDataSource;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

public class ChannelDAO {
    private static final Logger LOGGER = new Logger(ChannelDAO.class.getName());

    private HikariDataSource write;
    private static ChannelDAO instance;
    private AliasDAO aliasDAO;
    private TextChannelCache cache;

    private ChannelDAO() {
        initialize();
    }

    // This constructor is only to be used by integration tests so we can pass in a connection to the integration-db
    public ChannelDAO(HikariDataSource dataSource, AliasDAO aliasDAO) {
        this.write = dataSource;
        this.aliasDAO = aliasDAO;
    }

    public ChannelDAO(HikariDataSource dataSource, AliasDAO aliasDAO, TextChannelCache cache) {
        this.write = dataSource;
        this.aliasDAO = aliasDAO;
        this.cache = cache;
    }


    public static ChannelDAO getInstance() {
        if (instance == null) {
            instance = new ChannelDAO();
        }
        return instance;
    }

    private void initialize() {
        this.write = ConnectionPool.getDataSource();
        this.aliasDAO = AliasDAO.getInstance();
        this.cache = TextChannelCache.getInstance();
    }

    public void addVoiceChannel(VoiceChannel voiceChannel) {
        String query = "INSERT INTO voice_channel(id, guild, name) VALUES (?,?,?) ON DUPLICATE KEY UPDATE name=VALUES(name)";
        PreparedStatement preparedStatement = null;
        Connection connection = null;
        try {
            connection = write.getConnection();
            preparedStatement = connection.prepareStatement(query);
            preparedStatement.setString(1, voiceChannel.getId());
            preparedStatement.setString(2, voiceChannel.getGuild().getId());
            preparedStatement.setString(3, voiceChannel.getName());
            preparedStatement.execute();
        } catch (SQLException e) {
            LOGGER.log(Level.SEVERE, "Failed to add voice channel to the db " + e.getMessage() + voiceChannel.toString());
        } finally {
            DbHelpers.INSTANCE.close(preparedStatement, null, connection);
        }
    }

    public void addTextChannel(TextChannel textChannel) {
        String query = "INSERT INTO text_channel(id, guild, name, nsfw_enabled) VALUES (?,?,?,?) ON DUPLICATE KEY UPDATE name=VALUES(name), nsfw_enabled=VALUES(nsfw_enabled)";
        PreparedStatement preparedStatement = null;
        Connection connection = null;

        try {
            connection = write.getConnection();
            preparedStatement = connection.prepareStatement(query);
            preparedStatement.setString(1, textChannel.getId());
            preparedStatement.setString(2, textChannel.getGuild().getId());
            preparedStatement.setString(3, textChannel.getName());
            preparedStatement.setBoolean(4, textChannel.isNSFW());
            preparedStatement.execute();
        } catch (SQLException e) {
            LOGGER.log(Level.SEVERE, "Failed to add text channel to the db: " + e.getMessage());
            return;
        } finally {
            DbHelpers.INSTANCE.close(preparedStatement, null, connection);
        }

        if (cache != null) {
            cache.remove(textChannel.getId());
        }
    }

    public void removeVoiceChannel(VoiceChannel channel) {
        String query = "DELETE FROM voice_channel WHERE id = ?";
        PreparedStatement preparedStatement = null;
        Connection connection = null;

        try {
            connection = write.getConnection();
            preparedStatement = connection.prepareStatement(query);
            preparedStatement.setString(1, channel.getId());
            preparedStatement.execute();
        } catch (SQLException e) {
            LOGGER.log(Level.SEVERE, "Failed to remove a voice channel from db: " +e.getMessage());
        } finally {
            DbHelpers.INSTANCE.close(preparedStatement, null, connection);
        }
    }

    public void removeTextChannel(TextChannel channel) {
        String query = "DELETE FROM text_channel WHERE id = ?";
        PreparedStatement preparedStatement = null;
        Connection connection = null;

        try {
            connection = write.getConnection();
            preparedStatement = connection.prepareStatement(query);
            preparedStatement.setString(1, channel.getId());
            preparedStatement.execute();
        } catch (SQLException e) {
            LOGGER.log(Level.SEVERE, "Failed to remove a text channel from db: " +e.getMessage());
            return;
        } finally {
            DbHelpers.INSTANCE.close(preparedStatement, null, connection);
        }

        if (cache != null) {
            cache.remove(channel.getId());
        }
    }

    // Updates a voice channels enabled status, creates the channel as a failsafe
    public boolean setVoiceChannelEnabled(VoiceChannel channel, boolean enabled) {
        String query = "INSERT INTO voice_channel(id, name, guild, voice_enabled) VALUES(?,?,?,?) ON DUPLICATE KEY UPDATE voice_enabled = VALUES(voice_enabled)";
        PreparedStatement statement = null;
        Connection connection = null;

        try {
            connection = write.getConnection();
            statement = connection.prepareStatement(query);
            statement.setString(1, channel.getId());
            statement.setString(2, channel.getName());
            statement.setString(3, channel.getGuild().getId());
            statement.setBoolean(4, enabled);
            statement.execute();
        } catch (SQLException e) {
            LOGGER.log(Level.SEVERE, "Failed to update channel voice: " + e.getMessage());
            return false;
        } finally {
            DbHelpers.INSTANCE.close(statement, null, connection);
        }
        return true;
    }

    public boolean setTextChannelNSFW(TextChannel textChannel, boolean enabled) {
        String query = "INSERT INTO text_channel (id, name, guild, nsfw_enabled) VALUES (?,?,?,?) ON DUPLICATE KEY UPDATE nsfw_enabled = VALUES(nsfw_enabled)";
        PreparedStatement statement = null;
        Connection connection = null;

        try {
            connection = write.getConnection();
            statement = connection.prepareStatement(query);
            statement.setString(1, textChannel.getId());
            statement.setString(2, textChannel.getName());
            statement.setString(3, textChannel.getGuild().getId());
            statement.setBoolean(4, enabled);
            statement.execute();
        } catch (SQLException e) {
            LOGGER.log(Level.SEVERE, "Failed to update channel nsfw: " + e.getMessage());
            return false;
        } finally {
            DbHelpers.INSTANCE.close(statement, null, connection);
        }

        if (cache != null) {
            cache.remove(textChannel.getId());
        }
        return true;
    }

    public List<InternalVoiceChannel> getVoiceChannelsForGuild(String guildId) {
        String query = "Select c.id, c.name, c.guild, c.voice_enabled FROM voice_channel c WHERE c.guild = ?";
        return getVoiceChannelsForQuery(guildId, query);
    }

    public List<InternalTextChannel> getTextChannelsForGuild(String guildId) {
        String query = "Select c.id, c.name, c.guild, c.voice_enabled, c.announcement, c.nsfw_enabled, c.commands_enabled FROM text_channel c WHERE c.guild = ?";
        return getTextChannelsForQuery(guildId, query);
    }

    public InternalTextChannel getTextChannelForId(String channelId) {
        return getTextChannelForId(channelId, true);
    }

    public InternalTextChannel getTextChannelForId(String channelId, boolean useCache) {
        String query = "SELECT c.id, c.name, c.guild, c.voice_enabled, c.announcement, c.nsfw_enabled, c.commands_enabled FROM text_channel c WHERE c.id = ?";
        InternalTextChannel toReturn = null;

        if (useCache && cache != null) {
            toReturn = cache.get(channelId);
        }

        if (toReturn != null) {
            return toReturn;
        }

        try (Connection connection = write.getConnection();
             PreparedStatement statement = connection.prepareStatement(query)) {
            statement.setString(1, channelId);
            try (ResultSet set = statement.executeQuery()) {
                if (set.next()) {
                    toReturn = TextChannelMapper.mapSetToInternalTextChannel(set);
                }
            }
        } catch (SQLException e) {
            LOGGER.severe("Failed to get Text channel: " + channelId + " for id..", e);
            return null;
        }

        if (toReturn != null) {
            try {
                Map<String, Alias> aliases = aliasDAO.getChannelAliases(channelId);
                toReturn.setAliases(new ConcurrentHashMap<>(aliases != null ? aliases : Collections.emptyMap()));
            } catch (SQLException e) {
                LOGGER.severe("Failed to get aliases for text channel: " + channelId, e);
                return null;
            }
            if (cache != null) {
                cache.put(channelId, toReturn);
            }
        }

        return toReturn;
    }

    public InternalVoiceChannel getVoiceChannelForId(String channelId) {
        String query = "SELECT c.id, c.name, c.voice_enabled, c.guild FROM voice_channel c WHERE c.id = ?";
        PreparedStatement statement = null;
        InternalVoiceChannel toReturn = null;
        Connection connection = null;
        ResultSet set = null;

        try {
            connection = write.getConnection();
            statement = connection.prepareStatement(query);
            statement.setString(1, channelId);
            set = statement.executeQuery();

            if (set.next()) {
                toReturn = VoiceChannelMapper.mapSetToInternalVoiceChannel(set);
            }
        } catch (SQLException e) {
            LOGGER.severe("Failed to get voiceChannel: "+ channelId + " for id..", e);
        } finally {
            DbHelpers.INSTANCE.close(statement, set, connection);
        }
        return toReturn;
    }

    private List<InternalTextChannel> getTextChannelsForQuery(String guildId, String query) {
        List<InternalTextChannel> channels = null;
        PreparedStatement statement = null;
        ResultSet set = null;
        Connection connection = null;

        try {
            connection = write.getConnection();
            statement = connection.prepareStatement(query);
            statement.setString(1, guildId);
            set = statement.executeQuery();
            channels = new ArrayList<>();
            while (set.next()) {
                channels.add(TextChannelMapper.mapSetToInternalTextChannel(set));
            }
        } catch (SQLException e) {
            LOGGER.log(Level.SEVERE, e.getMessage());
        } finally {
            DbHelpers.INSTANCE.close(statement, set, connection);
        }

        return channels;
    }

    private List<InternalVoiceChannel> getVoiceChannelsForQuery(String guildId, String query) {
        List<InternalVoiceChannel> channels = null;
        PreparedStatement statement = null;
        ResultSet set = null;
        Connection connection = null;

        try {
            connection = write.getConnection();
            statement = connection.prepareStatement(query);
            statement.setString(1, guildId);
            set = statement.executeQuery();
            channels = new ArrayList<>();
            while (set.next()) {
                channels.add(VoiceChannelMapper.mapSetToInternalVoiceChannel(set));
            }
        } catch (SQLException e) {
            LOGGER.log(Level.SEVERE, e.getMessage());
        } finally {
            DbHelpers.INSTANCE.close(statement, set, connection);
        }

        return channels;
    }

    private void updateChannelInCache(String channelId) {
        InternalTextChannel channel = getTextChannelForId(channelId, false);
        if (cache != null && channel != null) {
            cache.put(channelId, channel);
        }
    }
}
