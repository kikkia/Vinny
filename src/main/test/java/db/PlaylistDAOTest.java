package db;

import com.bot.db.PlaylistDAO;
import com.bot.models.Playlist;
import com.bot.voice.BaseAudioTrack;
import com.bot.voice.QueuedAudioTrack;
import com.zaxxer.hikari.HikariDataSource;
import dev.arbjerg.lavalink.client.player.Track;
import dev.arbjerg.lavalink.protocol.v4.TrackInfo;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class PlaylistDAOTest {

    private HikariDataSource dataSource;
    private Connection conn;
    private PlaylistDAO dao;

    @Before
    public void setUp() throws SQLException {
        dataSource = mock(HikariDataSource.class);
        conn = mock(Connection.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.getAutoCommit()).thenReturn(true);
        dao = new PlaylistDAO(dataSource);
    }

    private BaseAudioTrack makeTrack(String uri, String title) {
        Track track = mock(Track.class);
        TrackInfo info = new TrackInfo("id", true, "author", 1000L, false, 0, title, uri, "source", "artwork", "src");
        when(track.getInfo()).thenReturn(info);
        return new QueuedAudioTrack(track, "requester", 1L);
    }

    @Test
    public void testAddPlaylistDuplicateTrackFallbackUsesParameterizedSelect() throws SQLException {
        String maliciousUri = "https://example.com/watch?v=1\" OR 1=1 --";
        BaseAudioTrack track = makeTrack(maliciousUri, "My Track");

        PreparedStatement playlistStmt = mock(PreparedStatement.class);
        ResultSet playlistKeys = mock(ResultSet.class);
        when(conn.prepareStatement(contains("INSERT INTO playlist ("), eq(Statement.RETURN_GENERATED_KEYS)))
                .thenReturn(playlistStmt);
        when(playlistStmt.getGeneratedKeys()).thenReturn(playlistKeys);
        when(playlistKeys.next()).thenReturn(true);
        when(playlistKeys.getInt(1)).thenReturn(10);

        PreparedStatement trackInsertStmt = mock(PreparedStatement.class);
        ResultSet trackKeys = mock(ResultSet.class);
        when(conn.prepareStatement(contains("INSERT INTO track ("), eq(Statement.RETURN_GENERATED_KEYS)))
                .thenReturn(trackInsertStmt);
        when(trackInsertStmt.getGeneratedKeys()).thenReturn(trackKeys);
        // Simulate duplicate key returning no generated keys
        when(trackKeys.next()).thenReturn(false);

        PreparedStatement selectTrackStmt = mock(PreparedStatement.class);
        ResultSet selectTrackRs = mock(ResultSet.class);
        when(conn.prepareStatement("SELECT id FROM track WHERE url = ?")).thenReturn(selectTrackStmt);
        when(selectTrackStmt.executeQuery()).thenReturn(selectTrackRs);
        when(selectTrackRs.next()).thenReturn(true);
        when(selectTrackRs.getInt("id")).thenReturn(42);

        PreparedStatement joinStmt = mock(PreparedStatement.class);
        when(conn.prepareStatement(contains("INSERT INTO playlist_track"))).thenReturn(joinStmt);

        boolean ok = dao.createPlaylistForUser("user-1", "My Playlist", Collections.singletonList(track));

        assertTrue(ok);
        verify(conn).prepareStatement("SELECT id FROM track WHERE url = ?");
        verify(selectTrackStmt).setString(1, maliciousUri);
        verify(joinStmt).setInt(1, 42);
        verify(joinStmt).setInt(2, 10);
        verify(joinStmt).setInt(3, 0);
        verify(conn).commit();
        verify(conn, never()).rollback();
    }

    @Test
    public void testAddPlaylistRollsBackOnMidLoopSQLException() throws SQLException {
        BaseAudioTrack t1 = makeTrack("https://example.com/1", "Track 1");
        BaseAudioTrack t2 = makeTrack("https://example.com/2", "Track 2");

        PreparedStatement playlistStmt = mock(PreparedStatement.class);
        ResultSet playlistKeys = mock(ResultSet.class);
        when(conn.prepareStatement(contains("INSERT INTO playlist ("), eq(Statement.RETURN_GENERATED_KEYS)))
                .thenReturn(playlistStmt);
        when(playlistStmt.getGeneratedKeys()).thenReturn(playlistKeys);
        when(playlistKeys.next()).thenReturn(true);
        when(playlistKeys.getInt(1)).thenReturn(77);

        PreparedStatement trackStmt1 = mock(PreparedStatement.class);
        ResultSet trackKeys1 = mock(ResultSet.class);
        when(trackStmt1.getGeneratedKeys()).thenReturn(trackKeys1);
        when(trackKeys1.next()).thenReturn(true);
        when(trackKeys1.getInt(1)).thenReturn(101);

        PreparedStatement trackStmt2 = mock(PreparedStatement.class);
        when(trackStmt2.execute()).thenThrow(new SQLException("DB failure on track 2"));

        when(conn.prepareStatement(contains("INSERT INTO track ("), eq(Statement.RETURN_GENERATED_KEYS)))
                .thenReturn(trackStmt1, trackStmt2);

        PreparedStatement joinStmt = mock(PreparedStatement.class);
        when(conn.prepareStatement(contains("INSERT INTO playlist_track"))).thenReturn(joinStmt);

        boolean ok = dao.createPlaylistForUser("user-1", "Broken Playlist", Arrays.asList(t1, t2));

        assertFalse(ok);
        verify(conn).setAutoCommit(false);
        verify(conn).rollback();
        verify(conn, never()).commit();
        verify(conn).setAutoCommit(true);
    }

    @Test
    public void testGetPlaylistForUserAndGuildByIdBindParameters() throws SQLException {
        PreparedStatement userStmt = mock(PreparedStatement.class);
        ResultSet userRs = mock(ResultSet.class);
        when(userStmt.executeQuery()).thenReturn(userRs);
        when(userRs.next()).thenReturn(true, false);
        when(userRs.getInt("id")).thenReturn(5);
        when(userRs.getString("name")).thenReturn("User PL");
        when(userRs.getInt("position")).thenReturn(1);
        when(userRs.getString("url")).thenReturn("https://example.com/u");
        when(userRs.getString("title")).thenReturn("User Track");

        PreparedStatement guildStmt = mock(PreparedStatement.class);
        ResultSet guildRs = mock(ResultSet.class);
        when(guildStmt.executeQuery()).thenReturn(guildRs);
        when(guildRs.next()).thenReturn(true, false);
        when(guildRs.getInt("id")).thenReturn(9);
        when(guildRs.getString("name")).thenReturn("Guild PL");
        when(guildRs.getInt("position")).thenReturn(1);
        when(guildRs.getString("url")).thenReturn("https://example.com/g");
        when(guildRs.getString("title")).thenReturn("Guild Track");

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        when(conn.prepareStatement(sqlCaptor.capture())).thenReturn(userStmt, guildStmt);

        Playlist userPl = dao.getPlaylistForUserById("user-1", 5);
        Playlist guildPl = dao.getPlaylistForGuildById("guild-1", 9);

        assertNotNull(userPl);
        assertEquals(5, userPl.getId());
        assertEquals("user-1", userPl.getOwnerID());
        verify(userStmt).setString(1, "user-1");
        verify(userStmt).setInt(2, 5);

        assertNotNull(guildPl);
        assertEquals(9, guildPl.getId());
        assertEquals("guild-1", guildPl.getOwnerID());
        verify(guildStmt).setString(1, "guild-1");
        verify(guildStmt).setInt(2, 9);

        List<String> capturedSql = sqlCaptor.getAllValues();
        assertTrue(capturedSql.get(0).contains("p.user_id = ? AND p.id = ?"));
        assertTrue(capturedSql.get(1).contains("p.guild = ? AND p.id = ?"));
    }

    @Test
    public void testGetPlaylistByIdForUserOrGuildBindsParamsAndReturnsNullWhenEmpty() throws SQLException {
        PreparedStatement stmt = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(conn.prepareStatement(anyString())).thenReturn(stmt);
        when(stmt.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);

        Playlist result = dao.getPlaylistByIdForUserOrGuild(123, "user-1", "guild-9");

        assertNull(result);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(conn).prepareStatement(sqlCaptor.capture());
        assertTrue(sqlCaptor.getValue().contains("WHERE p.id = ? AND (p.user_id = ? OR p.guild = ?)"));
        verify(stmt).setInt(1, 123);
        verify(stmt).setString(2, "user-1");
        verify(stmt).setString(3, "guild-9");
    }

    @Test
    public void testAddTrackToPlaylistForGuildByIdBindsCorrectOrderAndUsesGuildColumn() throws SQLException {
        BaseAudioTrack track = makeTrack("https://example.com/song", "Song");

        PreparedStatement trackStmt = mock(PreparedStatement.class);
        ResultSet trackKeys = mock(ResultSet.class);
        when(conn.prepareStatement(contains("INSERT INTO track ("), eq(Statement.RETURN_GENERATED_KEYS)))
                .thenReturn(trackStmt);
        when(trackStmt.getGeneratedKeys()).thenReturn(trackKeys);
        when(trackKeys.next()).thenReturn(true);
        when(trackKeys.getInt(1)).thenReturn(55);

        PreparedStatement countStmt = mock(PreparedStatement.class);
        ResultSet countRs = mock(ResultSet.class);
        ArgumentCaptor<String> countSqlCaptor = ArgumentCaptor.forClass(String.class);
        when(conn.prepareStatement(countSqlCaptor.capture())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (sql.startsWith("SELECT COUNT(*)")) {
                return countStmt;
            }
            return mock(PreparedStatement.class);
        });
        when(countStmt.executeQuery()).thenReturn(countRs);
        when(countRs.next()).thenReturn(true);
        when(countRs.getInt(1)).thenReturn(3);

        PreparedStatement insertJoinStmt = mock(PreparedStatement.class);
        when(conn.prepareStatement("INSERT INTO playlist_track (playlist, track, position) VALUES (?, ?, ?)"))
                .thenReturn(insertJoinStmt);

        boolean ok = dao.addTrackToPlaylistForGuildById("guild-42", 12, track);

        assertTrue(ok);
        boolean sawGuildCountQuery = countSqlCaptor.getAllValues().stream()
                .anyMatch(s -> s.contains("pt.playlist = ? AND p.guild = ?"));
        assertTrue("Expected count query joining playlist on p.guild = ?", sawGuildCountQuery);
        verify(countStmt).setInt(1, 12);
        verify(countStmt).setString(2, "guild-42");

        // Column order: (playlist, track, position)
        verify(insertJoinStmt).setInt(1, 12);
        verify(insertJoinStmt).setInt(2, 55);
        verify(insertJoinStmt).setInt(3, 4);
    }

    @Test
    public void testEmptyLeftJoinRowDoesNotCrashAudioTrackConstructor() throws SQLException {
        PreparedStatement stmt = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(conn.prepareStatement(anyString())).thenReturn(stmt);
        when(stmt.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);
        when(rs.getInt("id")).thenReturn(8);
        when(rs.getString("name")).thenReturn("Empty PL");
        when(rs.getString("owner_id")).thenReturn("user-1");
        when(rs.getInt("position")).thenReturn(0);
        when(rs.getString("url")).thenReturn(null);
        when(rs.getString("title")).thenReturn(null);

        List<Playlist> list = dao.getPlaylistsForUser("user-1");
        assertNotNull(list);
        assertEquals(1, list.size());
        assertEquals("Empty PL", list.get(0).getName());
        assertTrue(list.get(0).getTracks().isEmpty());

        when(rs.next()).thenReturn(true, false);
        Playlist byUser = dao.getPlaylistForUserById("user-1", 8);
        assertNotNull(byUser);
        assertTrue(byUser.getTracks().isEmpty());

        when(rs.next()).thenReturn(true, false);
        Playlist byUserOrGuild = dao.getPlaylistByIdForUserOrGuild(8, "user-1", "guild-1");
        assertNotNull(byUserOrGuild);
        assertTrue(byUserOrGuild.getTracks().isEmpty());

        when(rs.next()).thenReturn(true, false);
        Playlist byName = dao.getPlaylistForUserByName("user-1", "Empty PL");
        assertNotNull(byName);
        assertTrue(byName.getTracks().isEmpty());
    }
}
