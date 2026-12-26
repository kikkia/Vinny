package com.bot.db;

import com.bot.models.AudioTrack;
import com.bot.models.Playlist;
import com.bot.utils.DbHelpers;
import com.bot.utils.Logger;
import com.bot.voice.BaseAudioTrack;
import com.zaxxer.hikari.HikariDataSource;

import java.sql.*;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;

public class PlaylistDAO {
    private static final Logger LOGGER = new Logger(PlaylistDAO.class.getName());

	private HikariDataSource write;
	private static PlaylistDAO instance;


	private PlaylistDAO() {
		try {
			initialize();
		} catch (SQLException e) {
			e.printStackTrace();
		}
	}

	// This constructor is only to be used by integration tests so we can pass in a connection to the integration-db
	public PlaylistDAO(HikariDataSource dataSource) {
		write = dataSource;
	}


	public static PlaylistDAO getInstance() {
		if (instance == null)
			instance = new PlaylistDAO();
		return instance;
	}

	private void initialize() throws SQLException {
		this.write = ConnectionPool.getDataSource();
	}

	public List<Playlist> getPlaylistsForUser(String userId) {
		String query = "Select p.id, p.name, pt.position, t.url, t.title FROM playlist p LEFT JOIN playlist_track pt ON p.id = pt.playlist LEFT JOIN track t ON t.id = pt.track WHERE p.user_id = ?";
		// User helper method to get playlists
		return getPlaylistsFromQuery(userId, query);
	}
	public List<Playlist> getPlaylistsForGuild(String guildId) {
		String query = "Select p.id, p.name, pt.position, t.url, t.title FROM playlist p LEFT JOIN playlist_track pt ON p.id = pt.playlist LEFT JOIN track t ON t.id = pt.track WHERE p.guild = ?";
		// User helper method to get playlists
		return getPlaylistsFromQuery(guildId, query);
	}

	public Playlist getPlaylistForUserByName(String userId, String playlistName) {
		String query = "Select p.id, p.name, pt.position, t.url, t.title FROM playlist p LEFT JOIN playlist_track pt ON p.id = pt.playlist LEFT JOIN track t ON t.id = pt.track WHERE p.user_id = ? AND p.name = ?";
		// Kind of a hack, since only one playlist should be returned by the search we just take the first.
		try {
			return getPlaylistFromQueryWithName(userId, query, playlistName);
		}
		// Catches if no results returned then the list will be null, nullpointer will be caught and passed up.
		catch (SQLException e) {
			return null;
		}
	}

	public Playlist getPlaylistForUserById(String userId, int playlistId) {
		String query = "SELECT p.id, p.name, pt.position, t.url, t.title FROM playlist p LEFT JOIN playlist_track pt ON p.id = pt.playlist LEFT JOIN track t ON t.id = pt.track WHERE p.user_id = ? AND p.id = ?";
		return getPlaylistByOwnerAndId(userId, playlistId, query);
	}

	public Playlist getPlaylistForGuildByName(String guildId, String playlistName) {
		String query = "Select p.id, p.name, pt.position, t.url, t.title FROM playlist p LEFT JOIN playlist_track pt ON p.id = pt.playlist LEFT JOIN track t ON t.id = pt.track WHERE p.guild = ? AND p.name = ?";
		// Kind of a hack, since only one playlist should be returned by the search we just take the first.
		try {
			return getPlaylistFromQueryWithName(guildId, query, playlistName);
		}
		// Catches if no results returned then the list will be null, nullpointer will be caught and passed up.
		catch (SQLException e) {
			return null;
		}
	}

	public Playlist getPlaylistForGuildById(String guildId, int playlistId) {
		String query = "SELECT p.id, p.name, pt.position, t.url, t.title FROM playlist p LEFT JOIN playlist_track pt ON p.id = pt.playlist LEFT JOIN track t ON t.id = pt.track WHERE p.guild = ? AND p.id = ?";
		return getPlaylistByOwnerAndId(guildId, playlistId, query);
	}

	public Playlist getPlaylistByIdForUserOrGuild(int playlistId, String userId, String guildId) {
		String query = "SELECT p.id, p.name, COALESCE(p.user_id, p.guild) AS owner_id, pt.position, t.url, t.title FROM playlist p LEFT JOIN playlist_track pt ON p.id = pt.playlist LEFT JOIN track t ON t.id = pt.track WHERE p.id = ? AND (p.user_id = ? OR p.guild = ?)";
		try (Connection conn = write.getConnection();
			 PreparedStatement statement = conn.prepareStatement(query)) {
			statement.setInt(1, playlistId);
			statement.setString(2, userId);
			statement.setString(3, guildId);
			try (ResultSet set = statement.executeQuery()) {
				Playlist playlist = null;
				while (set.next()) {
					int id = set.getInt("id");
					String playlistName = set.getString("name");
					String ownerId = set.getString("owner_id");
					int trackPosition = set.getInt("position");
					String trackUrl = set.getString("url");
					String trackTitle = set.getString("title");

					if (playlist == null) {
						playlist = new Playlist(id, ownerId, playlistName, new ArrayList<>());
					}
					if (trackUrl != null) {
						playlist.addTrack(new AudioTrack(trackUrl, trackTitle != null ? trackTitle : "", trackPosition));
					}
				}
				return playlist;
			}
		} catch (SQLException e) {
			LOGGER.log(Level.WARNING, "Failed to get playlist by id for user or guild", e);
			return null;
		}
	}

	private Playlist getPlaylistByOwnerAndId(String ownerId, int playlistId, String query) {
		try (Connection conn = write.getConnection();
			 PreparedStatement statement = conn.prepareStatement(query)) {
			statement.setString(1, ownerId);
			statement.setInt(2, playlistId);
			try (ResultSet set = statement.executeQuery()) {
				Playlist playlist = null;
				while (set.next()) {
					int id = set.getInt("id");
					String playlistName = set.getString("name");
					int trackPosition = set.getInt("position");
					String trackUrl = set.getString("url");
					String trackTitle = set.getString("title");

					if (playlist == null) {
						playlist = new Playlist(id, ownerId, playlistName, new ArrayList<>());
					}
					if (trackUrl != null) {
						playlist.addTrack(new AudioTrack(trackUrl, trackTitle != null ? trackTitle : "", trackPosition));
					}
				}
				return playlist;
			}
		} catch (SQLException e) {
			LOGGER.log(Level.WARNING, "Failed to get playlist by owner and id", e);
			return null;
		}
	}

	public Playlist getPlaylistById(String id) {
		String query = "Select p.id, p.name, pt.position, t.url, t.title FROM playlist p LEFT JOIN playlist_track pt ON p.id = pt.playlist LEFT JOIN track t ON t.id = pt.track WHERE p.id = ?";
		// Kind of a hack, since only one playlist should be returned by the search we just take the first.
		try {
			return getPlaylistsFromQuery(id, query).get(0);
		} catch (NullPointerException | IndexOutOfBoundsException e) {
			return null;
		}
	}

	public boolean createPlaylistForUser(String userId, String name, List<BaseAudioTrack> tracks) {
		String playlistInsertQuery = "INSERT INTO playlist (user_id, name) VALUES(?,?) ON DUPLICATE KEY UPDATE name = name";
		String trackInsertQuery = "INSERT INTO track (url, title) VALUES (?, ?) ON DUPLICATE KEY UPDATE title = title";
		String playlistTrackQuery = "INSERT INTO playlist_track (track, playlist, position) VALUES (?, ?, ?)";
		return addPlaylist(userId, name, tracks, playlistInsertQuery, trackInsertQuery, playlistTrackQuery);
	}

	public boolean createPlaylistForGuild(String guildId, String name, List<BaseAudioTrack> tracks) {
		String playlistInsertQuery = "INSERT INTO playlist (guild, name) VALUES(?,?) ON DUPLICATE KEY UPDATE name = name";
		String trackInsertQuery = "INSERT INTO track (url, title) VALUES (?, ?) ON DUPLICATE KEY UPDATE title = title";
		String playlistTrackQuery = "INSERT INTO playlist_track (track, playlist, position) VALUES (?, ?, ?)";
		return addPlaylist(guildId, name, tracks, playlistInsertQuery, trackInsertQuery, playlistTrackQuery);
	}

	public boolean addTrackToPlaylistForUserById(String userId, int playlistId, BaseAudioTrack track) {
		String addTrackQuery = "INSERT INTO track (url, title) VALUES (?, ?) ON DUPLICATE KEY UPDATE title = title";
		String insertPlaylistTrackQuery = "INSERT INTO playlist_track (playlist, track, position) VALUES (?, ?, ?)";
		String getNumTracksQuery = "SELECT COUNT(*) FROM playlist_track pt JOIN playlist p ON p.id = pt.playlist WHERE pt.playlist = ? AND p.user_id = ?";
		return addTrackToPlayList(userId, playlistId, track, addTrackQuery, insertPlaylistTrackQuery, getNumTracksQuery);
	}

	public boolean addTrackToPlaylistForUserByName(String userId, String name, BaseAudioTrack track) {
		String addTrackQuery = "INSERT INTO track (url, title) VALUES (?, ?) ON DUPLICATE KEY UPDATE title = title";
		String insertPlaylistTrackQuery = "INSERT INTO playlist_track (playlist, track, position) VALUES (?, ?, ?)";
		String getNumTracksQuery = "SELECT COUNT(*) FROM playlist_track pt LEFT JOIN playlist p ON p.id = pt.playlist WHERE p.name = ? AND p.user_id = ?";
		// TODO: Implement later
		return false;
	}

	public boolean addTrackToPlaylistForGuildById(String guildId, int playlistId, BaseAudioTrack track) {
		String addTrackQuery = "INSERT INTO track (url, title) VALUES (?, ?) ON DUPLICATE KEY UPDATE title = title";
		String insertPlaylistTrackQuery = "INSERT INTO playlist_track (playlist, track, position) VALUES (?, ?, ?)";
		String getNumTracksQuery = "SELECT COUNT(*) FROM playlist_track pt JOIN playlist p ON p.id = pt.playlist WHERE pt.playlist = ? AND p.guild = ?";
		return addTrackToPlayList(guildId, playlistId, track, addTrackQuery, insertPlaylistTrackQuery, getNumTracksQuery);
	}

	public boolean addTrackToPlaylistForGuildByName(String guildId, String name, BaseAudioTrack track) {
		String addTrackQuery = "INSERT INTO track (url, title) VALUES (?, ?) ON DUPLICATE KEY UPDATE title = title";
		String insertPlaylistTrackQuery = "INSERT INTO playlist_track (playlist, track, position) VALUES (?, ?, ?)";
		String getNumTracksQuery = "SELECT COUNT(*) FROM playlist_track pt LEFT JOIN playlist p ON p.id = pt.playlist WHERE p.name = ? AND p.guild = ?";
		// TODO: Implement later
		return false;
	}

	public boolean removeTrackFromUserPlaylistById(String userId, int playlistId, int trackIndexToRemove) {
		// TODO
		return false;
	}

	public boolean removeTrackFromUserPlaylistByName(String userId, String playlistName, int trackIndexToRemove) {
		// TODO: Implement later
		return false;
	}

	public boolean removeTrackFromGuildPlaylistById(String guildId, int playlistId, int trackIndexToRemove) {
		// TODO
		return false;
	}

	public boolean removeTrackFromGuildPlaylistByName(String guildId, String playlistName, int trackIndexToRemove) {
		// TODO: Implement later
		return false;
	}

	public void removePlaylist(Playlist playlist) throws SQLException {
		String REMOVE_PLAYLIST_QUERY = "DELETE FROM `playlist` WHERE `id` = ?";
		String REMOVE_TRACKS_QUERY = "DELETE FROM `playlist_track` WHERE `playlist` = ?";
		try (Connection connection = write.getConnection()) {
			try (PreparedStatement statement = connection.prepareStatement(REMOVE_TRACKS_QUERY)) {
				statement.setInt(1, playlist.getId());
				statement.execute();
			}
			try (PreparedStatement statement = connection.prepareStatement(REMOVE_PLAYLIST_QUERY)){
				statement.setInt(1, playlist.getId());
				statement.execute();
			}
		}
	}

	private List<Playlist> getPlaylistsFromQuery(String ownerId, String query) {
		Map<Integer, Playlist> playlists = new HashMap<>();

		try (Connection conn = write.getConnection();
			 PreparedStatement statement = conn.prepareStatement(query)) {
			statement.setString(1, ownerId);
			try (ResultSet set = statement.executeQuery()) {
				while (set.next()) {
					int playlistId = set.getInt("id");
					int trackPosition = set.getInt("position");
					String playlistName = set.getString("name");
					String trackUrl = set.getString("url");
					String trackTitle = set.getString("title");

					Playlist playlist = playlists.get(playlistId);
					if (playlist == null) {
						List<AudioTrack> tracks = new ArrayList<>();
						if (trackUrl != null) {
							tracks.add(new AudioTrack(trackUrl, trackTitle != null ? trackTitle : "", trackPosition));
						}
						Playlist newPlaylist = new Playlist(playlistId, ownerId, playlistName, tracks);
						playlists.put(playlistId, newPlaylist);
					} else if (trackUrl != null) {
						playlist.addTrack(new AudioTrack(trackUrl, trackTitle != null ? trackTitle : "", trackPosition));
					}
				}
			}
		} catch (SQLException e) {
			LOGGER.log(Level.WARNING, "Failed to get playlists", e);
			return new ArrayList<>();
		}

		return new ArrayList<>(playlists.values());
	}

	private Playlist getPlaylistFromQueryWithName(String ownerId, String query, String name) throws SQLException {
		boolean found = false;
		int playlistId = 0;
		String playlistName = null;
		List<AudioTrack> tracks = new ArrayList<>();

		try (Connection conn = write.getConnection();
			 PreparedStatement statement = conn.prepareStatement(query)) {
			statement.setString(1, ownerId);
			statement.setString(2, name);
			try (ResultSet set = statement.executeQuery()) {
				while (set.next()) {
					found = true;
					playlistId = set.getInt("id");
					int trackPosition = set.getInt("position");
					playlistName = set.getString("name");
					String trackUrl = set.getString("url");
					String trackTitle = set.getString("title");

					if (trackUrl != null) {
						tracks.add(new AudioTrack(trackUrl, trackTitle != null ? trackTitle : "", trackPosition));
					}
				}
			}
		}

		if (!found) {
			return null;
		}

		return new Playlist(playlistId, ownerId, playlistName, tracks);
	}

	private int upsertTrackAndGetId(Connection conn, String trackQuery, BaseAudioTrack track) throws SQLException {
		String uri = track.getTrack().getInfo().getUri();
		if (uri == null || uri.isBlank()) {
			throw new SQLException("Track URI must not be null or blank");
		}
		String title = track.getTrack().getInfo().getTitle();
		title = title != null ? title : "";

		try (PreparedStatement stmt = conn.prepareStatement(trackQuery, Statement.RETURN_GENERATED_KEYS)) {
			stmt.setString(1, uri);
			stmt.setString(2, title);
			stmt.execute();
			try (ResultSet keys = stmt.getGeneratedKeys()) {
				if (keys != null && keys.next()) {
					int id = keys.getInt(1);
					if (id > 0) {
						return id;
					}
				}
			}
		}

		try (PreparedStatement selectStmt = conn.prepareStatement("SELECT id FROM track WHERE url = ?")) {
			selectStmt.setString(1, uri);
			try (ResultSet rs = selectStmt.executeQuery()) {
				if (rs.next()) {
					return rs.getInt("id");
				}
			}
		}

		throw new SQLException("Failed to retrieve track id after upsert");
	}

	private void rollbackQuietly(Connection conn) {
		if (conn != null) {
			try {
				conn.rollback();
			} catch (SQLException ex) {
				LOGGER.log(Level.WARNING, "Failed to rollback transaction", ex);
			}
		}
	}

	private boolean addPlaylist(String ownerId, String name, List<BaseAudioTrack> tracks, String playlistQuery, String trackQuery, String playlistTrackQuery) {
		Connection conn = null;
		boolean prevAutoCommit = true;

		try {
			conn = write.getConnection();
			prevAutoCommit = conn.getAutoCommit();
			conn.setAutoCommit(false);

			int playlistId;
			try (PreparedStatement statement = conn.prepareStatement(playlistQuery, Statement.RETURN_GENERATED_KEYS)) {
				statement.setString(1, ownerId);
				statement.setString(2, name);
				statement.execute();
				try (ResultSet set = statement.getGeneratedKeys()) {
					if (!set.next()) {
						LOGGER.log(Level.WARNING, "Failed to add playlist, result set had no next");
						rollbackQuietly(conn);
						return false;
					}
					playlistId = set.getInt(1);
				}
			}

			for (int i = 0; i < tracks.size(); i++) {
				BaseAudioTrack t = tracks.get(i);
				int trackId = upsertTrackAndGetId(conn, trackQuery, t);

				try (PreparedStatement statement = conn.prepareStatement(playlistTrackQuery)) {
					statement.setInt(1, trackId);
					statement.setInt(2, playlistId);
					statement.setInt(3, i);
					statement.execute();
				}
			}

			conn.commit();
			return true;
		} catch (SQLException | RuntimeException e) {
			rollbackQuietly(conn);
			LOGGER.log(Level.WARNING, "Failed to add playlist", e);
			return false;
		} finally {
			if (conn != null) {
				try {
					conn.setAutoCommit(prevAutoCommit);
				} catch (SQLException e) {
					LOGGER.log(Level.WARNING, "Failed to restore autoCommit", e);
				}
				try {
					conn.close();
				} catch (SQLException e) {
					LOGGER.log(Level.WARNING, "Failed to close connection", e);
				}
			}
		}
	}

	private boolean addTrackToPlayList(String ownerId, int playlistId, BaseAudioTrack track,
									   String addTrackQuery, String insertPlaylistQuery, String numTracksQuery) {
		try (Connection conn = write.getConnection()) {
			int trackId = upsertTrackAndGetId(conn, addTrackQuery, track);

			int trackPosition = 0;
			try (PreparedStatement statement = conn.prepareStatement(numTracksQuery)) {
				statement.setInt(1, playlistId);
				statement.setString(2, ownerId);
				try (ResultSet set = statement.executeQuery()) {
					if (set.next()) {
						trackPosition = set.getInt(1);
					}
				}
			}

			try (PreparedStatement statement = conn.prepareStatement(insertPlaylistQuery)) {
				statement.setInt(1, playlistId);
				statement.setInt(2, trackId);
				statement.setInt(3, trackPosition + 1);
				statement.execute();
			}

			return true;
		} catch (SQLException e) {
			LOGGER.log(Level.WARNING, "Failed to add track to playlist", e);
			return false;
		}
	}

	// A basic method that verifies whether the repo can currently query the db. Used for monitoring.
	public boolean healthCheck() {
		PreparedStatement statement = null;
		ResultSet set = null;
		Connection conn = null;

		try {
			conn = write.getConnection();
			statement = conn.prepareStatement("SELECT * FROM playlist");
			set = statement.executeQuery();
			set.first();
			return true;
		} catch (Exception e) {
			System.out.println(e.getMessage());
			return false;
		} finally {
			DbHelpers.INSTANCE.close(statement, set, conn);
		}
	}
}
