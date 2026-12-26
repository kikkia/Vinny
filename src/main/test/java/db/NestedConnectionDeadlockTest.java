package db;

import com.bot.caching.GuildCache;
import com.bot.caching.TextChannelCache;
import com.bot.db.AliasDAO;
import com.bot.db.ChannelDAO;
import com.bot.db.GuildDAO;
import com.bot.db.RssDAO;
import com.bot.models.Alias;
import com.bot.models.InternalGuild;
import com.bot.models.InternalTextChannel;
import com.bot.models.RssChannelSubscription;
import com.bot.models.RssProvider;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.Before;
import org.junit.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class NestedConnectionDeadlockTest {

    @FunctionalInterface
    private interface SqlHandler {
        PreparedStatement prepare(String sql) throws SQLException;
    }

    private Semaphore poolPermit;
    private AtomicInteger checkoutCount;

    @Before
    public void setUp() {
        poolPermit = new Semaphore(1);
        checkoutCount = new AtomicInteger(0);
    }

    private HikariDataSource createSinglePermitDataSource(SqlHandler handler) throws SQLException {
        HikariDataSource ds = mock(HikariDataSource.class);
        when(ds.getConnection()).thenAnswer(inv -> {
            if (!poolPermit.tryAcquire()) {
                throw new AssertionError("Nested connection checkout detected!");
            }
            checkoutCount.incrementAndGet();
            AtomicBoolean closed = new AtomicBoolean(false);
            Connection conn = mock(Connection.class);
            when(conn.prepareStatement(anyString())).thenAnswer(stmtInv -> {
                String sql = stmtInv.getArgument(0);
                return handler.prepare(sql);
            });
            doAnswer(closeInv -> {
                if (closed.compareAndSet(false, true)) {
                    poolPermit.release();
                }
                return null;
            }).when(conn).close();
            return conn;
        });
        return ds;
    }

    private ResultSet mockGuildResultSet(String guildId) throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        when(rs.next()).thenReturn(true, false);
        when(rs.getString("id")).thenReturn(guildId);
        when(rs.getString("name")).thenReturn("Test Guild");
        when(rs.getInt("default_volume")).thenReturn(75);
        when(rs.getString("min_base_role_id")).thenReturn("r1");
        when(rs.getString("min_mod_role_id")).thenReturn("r2");
        when(rs.getString("min_nsfw_role_id")).thenReturn("r3");
        when(rs.getString("min_voice_role_id")).thenReturn("r4");
        when(rs.getString("prefixes")).thenReturn("!");
        when(rs.getBoolean("active")).thenReturn(true);
        return rs;
    }

    private ResultSet mockTextChannelResultSet(String channelId, String guildId) throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        when(rs.next()).thenReturn(true, false);
        when(rs.getString("id")).thenReturn(channelId);
        when(rs.getString("guild")).thenReturn(guildId);
        when(rs.getString("name")).thenReturn("general");
        when(rs.getBoolean("announcement")).thenReturn(false);
        when(rs.getBoolean("nsfw_enabled")).thenReturn(true);
        when(rs.getBoolean("commands_enabled")).thenReturn(true);
        when(rs.getBoolean("voice_enabled")).thenReturn(false);
        return rs;
    }

    private ResultSet mockAliasResultSet(String scopeColumn, String scopeId, String alias, String command, String author) throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        when(rs.next()).thenReturn(true, false);
        when(rs.getString("alias")).thenReturn(alias);
        when(rs.getString("command")).thenReturn(command);
        when(rs.getString(scopeColumn)).thenReturn(scopeId);
        when(rs.getString("author")).thenReturn(author);
        return rs;
    }

    private ResultSet mockJoinedRssResultSet(int channelSubId, String channelId, String author,
                                             int rssSubId, String subject, RssProvider provider,
                                             boolean nsfw, String displayName) throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        when(rs.next()).thenReturn(true, false);
        when(rs.getInt("channel_sub_id")).thenReturn(channelSubId);
        when(rs.getString("text_channel_id")).thenReturn(channelId);
        when(rs.getString("author")).thenReturn(author);
        when(rs.getInt("rss_sub_id")).thenReturn(rssSubId);
        when(rs.getString("rss_subject")).thenReturn(subject);
        when(rs.getInt("rss_provider")).thenReturn(provider.getValue());
        when(rs.getBoolean("rss_nsfw")).thenReturn(nsfw);
        when(rs.getString("rss_display_name")).thenReturn(displayName);
        return rs;
    }

    @Test
    public void testGuildDaoGetGuildByIdNoNestedCheckoutAndConcurrentAliases() throws SQLException {
        HikariDataSource ds = createSinglePermitDataSource(sql -> {
            PreparedStatement stmt = mock(PreparedStatement.class);
            if (sql.contains("FROM guild")) {
                ResultSet rs = mockGuildResultSet("g1");
                when(stmt.executeQuery()).thenReturn(rs);
            } else if (sql.contains("guild_aliases")) {
                ResultSet rs = mockAliasResultSet("guild", "g1", "hi", "ping", "u1");
                when(stmt.executeQuery()).thenReturn(rs);
            } else {
                throw new AssertionError("Unexpected SQL: " + sql);
            }
            return stmt;
        });

        AliasDAO aliasDAO = new AliasDAO(ds);
        GuildCache guildCache = mock(GuildCache.class);
        GuildDAO guildDAO = new GuildDAO(ds, aliasDAO, guildCache);

        InternalGuild guild = guildDAO.getGuildById("g1", false);

        assertNotNull(guild);
        assertEquals("g1", guild.getId());
        assertEquals("Test Guild", guild.getName());
        assertTrue(guild.getAliasList() instanceof ConcurrentHashMap);
        Alias alias = guild.getAliasList().get("hi");
        assertNotNull(alias);
        assertEquals("ping", alias.getCommand());
        assertEquals(2, checkoutCount.get());
        assertEquals(1, poolPermit.availablePermits());
        verify(guildCache).put("g1", guild);
    }

    @Test
    public void testChannelDaoGetTextChannelForIdNoNestedCheckoutAndCachesResult() throws SQLException {
        HikariDataSource ds = createSinglePermitDataSource(sql -> {
            PreparedStatement stmt = mock(PreparedStatement.class);
            if (sql.contains("FROM text_channel")) {
                ResultSet rs = mockTextChannelResultSet("c1", "g1");
                when(stmt.executeQuery()).thenReturn(rs);
            } else if (sql.contains("channel_aliases")) {
                ResultSet rs = mockAliasResultSet("channel", "c1", "play1", "play", "u2");
                when(stmt.executeQuery()).thenReturn(rs);
            } else {
                throw new AssertionError("Unexpected SQL: " + sql);
            }
            return stmt;
        });

        AliasDAO aliasDAO = new AliasDAO(ds);
        TextChannelCache textChannelCache = mock(TextChannelCache.class);
        ChannelDAO channelDAO = new ChannelDAO(ds, aliasDAO, textChannelCache);

        InternalTextChannel channel = channelDAO.getTextChannelForId("c1", false);

        assertNotNull(channel);
        assertEquals("c1", channel.getId());
        assertEquals("g1", channel.getGuildId());
        assertTrue(channel.getAliases() instanceof ConcurrentHashMap);
        assertEquals("play", channel.getAliases().get("play1").getCommand());
        assertEquals(2, checkoutCount.get());
        assertEquals(1, poolPermit.availablePermits());
        verify(textChannelCache).put(eq("c1"), eq(channel));
    }

    @Test
    public void testRssDaoListQueriesUseSingleConnectionCheckout() throws SQLException {
        // Guild subscriptions
        HikariDataSource guildDs = createSinglePermitDataSource(sql -> {
            assertTrue("Expected INNER JOIN on rss_subscription", sql.contains("INNER JOIN `rss_subscription`"));
            assertTrue("Expected INNER JOIN on text_channel", sql.contains("INNER JOIN `text_channel`"));
            PreparedStatement stmt = mock(PreparedStatement.class);
            ResultSet rs = mockJoinedRssResultSet(1, "c1", "u1", 10, "r/java", RssProvider.REDDIT, false, "Java");
            when(stmt.executeQuery()).thenReturn(rs);
            return stmt;
        });
        List<RssChannelSubscription> guildSubs = new RssDAO(guildDs).getSubscriptionsForGuild("g1");
        assertEquals(1, checkoutCount.get());
        assertEquals(1, poolPermit.availablePermits());
        assertEquals(1, guildSubs.size());
        assertEquals(1, guildSubs.get(0).getId());
        assertEquals(10, guildSubs.get(0).getRssSubscription().getId());
        assertEquals(RssProvider.REDDIT, guildSubs.get(0).getRssSubscription().getProvider());
        assertEquals("r/java", guildSubs.get(0).getRssSubscription().getSubject());
        assertEquals("Java", guildSubs.get(0).getRssSubscription().getDisplayName());
        assertEquals("c1", guildSubs.get(0).getChannel());
        assertEquals("u1", guildSubs.get(0).getAuthor());

        // Channel subscriptions
        checkoutCount.set(0);
        HikariDataSource channelDs = createSinglePermitDataSource(sql -> {
            assertTrue("Expected INNER JOIN on rss_subscription", sql.contains("INNER JOIN `rss_subscription`"));
            assertTrue("Expected channel filter", sql.contains("WHERE s.text_channel_id = ?"));
            PreparedStatement stmt = mock(PreparedStatement.class);
            ResultSet rs = mockJoinedRssResultSet(2, "c1", "u2", 20, "yt-chan", RssProvider.YOUTUBE, false, "YT");
            when(stmt.executeQuery()).thenReturn(rs);
            return stmt;
        });
        List<RssChannelSubscription> channelSubs = new RssDAO(channelDs).getSubscriptionsForChannel("c1");
        assertEquals(1, checkoutCount.get());
        assertEquals(1, poolPermit.availablePermits());
        assertEquals(1, channelSubs.size());
        assertEquals(2, channelSubs.get(0).getId());
        assertEquals(RssProvider.YOUTUBE, channelSubs.get(0).getRssSubscription().getProvider());
        assertEquals("yt-chan", channelSubs.get(0).getRssSubscription().getSubject());

        // Author subscriptions
        checkoutCount.set(0);
        HikariDataSource authorDs = createSinglePermitDataSource(sql -> {
            assertTrue("Expected INNER JOIN on rss_subscription", sql.contains("INNER JOIN `rss_subscription`"));
            assertTrue("Expected author filter", sql.contains("WHERE s.author = ?"));
            PreparedStatement stmt = mock(PreparedStatement.class);
            ResultSet rs = mockJoinedRssResultSet(3, "c9", "u1", 30, "twitch-user", RssProvider.TWITCH, true, "Streamer");
            when(stmt.executeQuery()).thenReturn(rs);
            return stmt;
        });
        List<RssChannelSubscription> authorSubs = new RssDAO(authorDs).getSubscriptionsForAuthor("u1");
        assertEquals(1, checkoutCount.get());
        assertEquals(1, poolPermit.availablePermits());
        assertEquals(1, authorSubs.size());
        assertEquals(3, authorSubs.get(0).getId());
        assertEquals(RssProvider.TWITCH, authorSubs.get(0).getRssSubscription().getProvider());
        assertTrue(authorSubs.get(0).getRssSubscription().getNsfw());
        assertEquals("u1", authorSubs.get(0).getAuthor());
    }

    @Test
    public void testRssDaoGetChannelSubByIdUsesSingleConnectionCheckout() throws SQLException {
        HikariDataSource ds = createSinglePermitDataSource(sql -> {
            assertTrue("Expected INNER JOIN on rss_subscription", sql.contains("INNER JOIN `rss_subscription`"));
            assertTrue("Expected id filter", sql.contains("WHERE s.id = ?"));
            PreparedStatement stmt = mock(PreparedStatement.class);
            ResultSet rs = mockJoinedRssResultSet(7, "c7", "u7", 70, "bsky.social", RssProvider.BLUESKY, false, "Bluesky");
            when(stmt.executeQuery()).thenReturn(rs);
            return stmt;
        });

        RssChannelSubscription sub = new RssDAO(ds).getChannelSubById(7);

        assertNotNull(sub);
        assertEquals(1, checkoutCount.get());
        assertEquals(1, poolPermit.availablePermits());
        assertEquals(7, sub.getId());
        assertEquals("c7", sub.getChannel());
        assertEquals("u7", sub.getAuthor());
        assertEquals(70, sub.getRssSubscription().getId());
        assertEquals("bsky.social", sub.getRssSubscription().getSubject());
        assertEquals(RssProvider.BLUESKY, sub.getRssSubscription().getProvider());
        assertEquals("Bluesky", sub.getRssSubscription().getDisplayName());
        assertFalse(sub.getRssSubscription().getNsfw());
    }

    @Test
    public void testGuildDaoReturnsNullAndDoesNotCacheWhenAliasLookupFails() throws SQLException {
        HikariDataSource ds = createSinglePermitDataSource(sql -> {
            PreparedStatement stmt = mock(PreparedStatement.class);
            if (sql.contains("FROM guild")) {
                ResultSet rs = mockGuildResultSet("g1");
                when(stmt.executeQuery()).thenReturn(rs);
            } else if (sql.contains("guild_aliases")) {
                when(stmt.executeQuery()).thenThrow(new SQLException("alias lookup failed"));
            } else {
                throw new AssertionError("Unexpected SQL: " + sql);
            }
            return stmt;
        });

        AliasDAO aliasDAO = new AliasDAO(ds);
        GuildCache guildCache = mock(GuildCache.class);
        GuildDAO guildDAO = new GuildDAO(ds, aliasDAO, guildCache);

        InternalGuild guild = guildDAO.getGuildById("g1", false);

        assertNull(guild);
        assertEquals(2, checkoutCount.get());
        assertEquals(1, poolPermit.availablePermits());
        verify(guildCache, never()).put(anyString(), any());
    }
}
