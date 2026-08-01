package paige.navic.shared

import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import java.util.Collections
import java.util.LinkedHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import paige.navic.data.database.dao.AlbumDao
import paige.navic.data.database.dao.ArtistDao
import paige.navic.data.database.dao.GenreDao
import paige.navic.data.database.dao.PlaylistDao
import paige.navic.data.database.dao.RadioDao
import paige.navic.data.database.dao.SongDao
import paige.navic.data.database.entities.AlbumEntity
import paige.navic.data.database.entities.ArtistEntity
import paige.navic.data.database.entities.GenreEntity
import paige.navic.data.database.entities.PlaylistEntity
import paige.navic.data.database.entities.RadioEntity
import paige.navic.data.database.entities.SongEntity
import paige.navic.data.database.relations.AlbumWithSongs
import paige.navic.data.database.relations.PlaylistWithSongs
import paige.navic.domain.manager.ConnectivityManager
import paige.navic.domain.manager.DownloadManager
import paige.navic.domain.manager.PreferenceManager
import paige.navic.domain.manager.SessionManager
import paige.navic.util.core.Logger
import java.io.File

/**
 * Media ID scheme used by the [MediaLibraryService.MediaLibrarySession] browse tree.
 */
object MediaIds {
	const val ROOT = "navic_root"
	const val CATEGORY_ALBUMS = "navic_albums"
	const val CATEGORY_ARTISTS = "navic_artists"
	const val CATEGORY_SONGS = "navic_songs"
	const val CATEGORY_PLAYLISTS = "navic_playlists"
	const val CATEGORY_GENRES = "navic_genres"
	const val CATEGORY_RADIO = "navic_radio"

	const val PREFIX_ALBUM = "album:"
	const val PREFIX_ARTIST = "artist:"
	const val PREFIX_PLAYLIST = "playlist:"
	const val PREFIX_GENRE = "genre:"
	const val PREFIX_SONG = "song:"
	const val PREFIX_RADIO = "radio:"
}

/**
 * A [MediaLibraryService.MediaLibrarySession.Callback] that exposes the local library to media
 * browsers such as Android Auto.
 *
 * Android Auto connects through the legacy [android.media.browse.MediaBrowserService] which the
 * [MediaLibraryService] maps to [onGetLibraryRoot], [onGetChildren], [onGetItem], [onSearch] and
 * [onAddMediaItems]. The old plain [androidx.media3.session.MediaSession] never implemented these,
 * so Android Auto had nothing to browse.
 */
@OptIn(UnstableApi::class)
class MediaBrowserCallback(
	private val albumDao: AlbumDao,
	private val artistDao: ArtistDao,
	private val playlistDao: PlaylistDao,
	private val genreDao: GenreDao,
	private val songDao: SongDao,
	private val radioDao: RadioDao,
	private val downloadManager: DownloadManager,
	private val sessionManager: SessionManager,
	private val preferenceManager: PreferenceManager,
	private val connectivityManager: ConnectivityManager,
	private val player: Player
) : MediaLibraryService.MediaLibrarySession.Callback {

	private val scope = MainScope()

	/**
	 * Remembers, per song id, the browsable container (playlist, album, artist or genre media id)
	 * that most recently served that song as a leaf. Android Auto only forwards the bare `mediaId`
	 * of the selected song on playback, so this cache is how the containing collection is recovered.
	 * `null` records the default (the song's own album). Bounded LRU to avoid unbounded growth.
	 */
	private val sourceCache = Collections.synchronizedMap(
		object : LinkedHashMap<String, String?>(64, 0.75f, true) {
			override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String?>): Boolean =
				size > 512
		}
	)

	/**
	 * If true, the selected item is moved to the front of the queued collection and playback starts
	 * at index 0. This is the ordering that is reliably honoured by every Android Auto version, at
	 * the cost of the queue not matching the album/playlist order. Keep false to use the natural
	 * order with an explicit start index.
	 */
	private val reorderSelectedFirst: Boolean = false

	fun release() {
		scope.cancel()
	}

	override fun onConnect(
		session: MediaSession,
		controller: MediaSession.ControllerInfo
	): MediaSession.ConnectionResult {
		val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
			.buildUpon()
			.add(SessionCommand(PlaybackService.COMMAND_SHUFFLE, Bundle.EMPTY))
			.add(SessionCommand(PlaybackService.COMMAND_REPEAT, Bundle.EMPTY))
			.build()

		return MediaSession.ConnectionResult.accept(
			sessionCommands,
			MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS
		)
	}

	override fun onCustomCommand(
		session: MediaSession,
		controller: MediaSession.ControllerInfo,
		customCommand: SessionCommand,
		args: Bundle
	): ListenableFuture<SessionResult> {
		when (customCommand.customAction) {
			PlaybackService.COMMAND_SHUFFLE -> {
				player.shuffleModeEnabled = !player.shuffleModeEnabled
			}

			PlaybackService.COMMAND_REPEAT -> {
				player.repeatMode = when (player.repeatMode) {
					Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
					Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
					else -> Player.REPEAT_MODE_OFF
				}
			}
		}

		return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
	}

	override fun onGetLibraryRoot(
		session: MediaLibraryService.MediaLibrarySession,
		browser: MediaSession.ControllerInfo,
		params: MediaLibraryService.LibraryParams?
	): ListenableFuture<LibraryResult<MediaItem>> {
		val root = MediaItem.Builder()
			.setMediaId(MediaIds.ROOT)
			.setMediaMetadata(
				MediaMetadata.Builder()
					.setTitle("Navic")
					.setIsBrowsable(true)
					.setIsPlayable(false)
					.setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
					.build()
			)
			.build()
		return Futures.immediateFuture(LibraryResult.ofItem(root, params))
	}

	override fun onGetItem(
		session: MediaLibraryService.MediaLibrarySession,
		browser: MediaSession.ControllerInfo,
		mediaId: String
	): ListenableFuture<LibraryResult<MediaItem>> = load {
		val item = when {
			mediaId == MediaIds.ROOT -> rootItem()
			mediaId == MediaIds.CATEGORY_PLAYLISTS ->
				categoryItem(MediaIds.CATEGORY_PLAYLISTS, "Playlists", MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS)

			mediaId == MediaIds.CATEGORY_ALBUMS ->
				categoryItem(MediaIds.CATEGORY_ALBUMS, "Albums", MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS)

			mediaId == MediaIds.CATEGORY_ARTISTS ->
				categoryItem(MediaIds.CATEGORY_ARTISTS, "Artists", MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS)

			mediaId == MediaIds.CATEGORY_SONGS ->
				categoryItem(MediaIds.CATEGORY_SONGS, "Songs", MediaMetadata.MEDIA_TYPE_MIXED)

			mediaId == MediaIds.CATEGORY_GENRES ->
				categoryItem(MediaIds.CATEGORY_GENRES, "Genres", MediaMetadata.MEDIA_TYPE_FOLDER_GENRES)

			mediaId == MediaIds.CATEGORY_RADIO ->
				categoryItem(MediaIds.CATEGORY_RADIO, "Radio", MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS)

			mediaId.startsWith(MediaIds.PREFIX_PLAYLIST) ->
				playlistDao.getPlaylistById(mediaId.removePrefix(MediaIds.PREFIX_PLAYLIST))?.let { playlistItem(it) }

			mediaId.startsWith(MediaIds.PREFIX_ALBUM) ->
				albumDao.getAlbumById(mediaId.removePrefix(MediaIds.PREFIX_ALBUM))?.let { albumItem(it) }

			mediaId.startsWith(MediaIds.PREFIX_ARTIST) ->
				artistDao.getArtistById(mediaId.removePrefix(MediaIds.PREFIX_ARTIST))?.let { artistItem(it) }


			mediaId.startsWith(MediaIds.PREFIX_GENRE) ->
				genreDao.getGenres().firstOrNull {
					it.genreName == mediaId.removePrefix(MediaIds.PREFIX_GENRE)
				}?.let { genreItem(it) }

			mediaId.startsWith(MediaIds.PREFIX_SONG) ->
				songDao.getSongById(mediaId.removePrefix(MediaIds.PREFIX_SONG))?.let { buildSongItem(it) }

			mediaId.startsWith(MediaIds.PREFIX_RADIO) ->
				radioDao.getRadioById(mediaId.removePrefix(MediaIds.PREFIX_RADIO))?.let { buildRadioItem(it) }

			else -> null
		}

		if (item != null) {
			LibraryResult.ofItem(item, null)
		} else {
			LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE)
		}
	}

	override fun onGetChildren(
		session: MediaLibraryService.MediaLibrarySession,
		browser: MediaSession.ControllerInfo,
		parentId: String,
		page: Int,
		pageSize: Int,
		params: MediaLibraryService.LibraryParams?
	): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = load {
		val children = when (parentId) {
			MediaIds.ROOT -> rootChildren()

			MediaIds.CATEGORY_ALBUMS ->
				albumDao.getAllAlbumsList().map { albumItem(it) }

			MediaIds.CATEGORY_ARTISTS ->
				artistDao.getArtistsAlphabeticalByName().map { artistItem(it) }

			MediaIds.CATEGORY_SONGS ->
				songDao.getAllSongs().map {
					sourceCache[it.songId] = null
					buildSongItem(it)
				}

			MediaIds.CATEGORY_PLAYLISTS ->
				playlistDao.getAllPlaylistsByName().map { playlistItem(it) }

			MediaIds.CATEGORY_GENRES ->
				genreDao.getGenres().map { genreItem(it) }

			MediaIds.CATEGORY_RADIO ->
				radioDao.getRadios().map { buildRadioItem(it) }

			else -> when {
				parentId.startsWith(MediaIds.PREFIX_ALBUM) -> {
					val id = parentId.removePrefix(MediaIds.PREFIX_ALBUM)
					albumDao.getAlbumById(id)
						?.songs
						?.sortedWith(compareBy({ it.discNumber ?: 1 }, { it.trackNumber ?: 0 }))
						?.map {
							sourceCache[it.songId] = MediaIds.PREFIX_ALBUM + id
							buildSongItem(it)
						}
						.orEmpty()
				}

				parentId.startsWith(MediaIds.PREFIX_ARTIST) -> {
					val id = parentId.removePrefix(MediaIds.PREFIX_ARTIST)
					albumDao.getAlbumsByArtistList(id).map { albumItem(it) }
				}

				parentId.startsWith(MediaIds.PREFIX_PLAYLIST) -> {
					val id = parentId.removePrefix(MediaIds.PREFIX_PLAYLIST)
					playlistDao.getPlaylistById(id)
						?.songs
						?.sortedBy { it.crossRef.position }
						?.map {
							sourceCache[it.song.songId] = MediaIds.PREFIX_PLAYLIST + id
							buildSongItem(it.song)
						}
						.orEmpty()
				}

				parentId.startsWith(MediaIds.PREFIX_GENRE) ->
					albumDao.getAlbumsByGenreList(parentId.removePrefix(MediaIds.PREFIX_GENRE))
						.map { albumItem(it) }

				else -> emptyList()
			}
		}

		val fromIndex = page * pageSize
		LibraryResult.ofItemList(children.drop(fromIndex).take(pageSize), params)
	}

	override fun onSearch(
		session: MediaLibraryService.MediaLibrarySession,
		browser: MediaSession.ControllerInfo,
		query: String,
		params: MediaLibraryService.LibraryParams?
	): ListenableFuture<LibraryResult<Void>> {
		return Futures.immediateFuture(LibraryResult.ofVoid(params))
	}

	override fun onGetSearchResult(
		session: MediaLibraryService.MediaLibrarySession,
		browser: MediaSession.ControllerInfo,
		query: String,
		page: Int,
		pageSize: Int,
		params: MediaLibraryService.LibraryParams?
	): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = load {
		val results = search(query)
		val fromIndex = page * pageSize
		LibraryResult.ofItemList(results.drop(fromIndex).take(pageSize), params)
	}

	/**
	 * Resolves requested media items into playable items. Android Auto (via the legacy
	 * `MediaBrowserCompat` bridge) requests playback through [MediaItem]s that only carry a
	 * `mediaId` and rely on the session to turn them into something the player can handle.
	 *
	 * Standard Auto behaviour is to queue the whole collection the selected item belongs to (for a
	 * song, its album) rather than only the single item, which is why each request is expanded via
	 * [expandItem].
	 */
	override fun onAddMediaItems(
		mediaSession: MediaSession,
		controller: MediaSession.ControllerInfo,
		mediaItems: List<MediaItem>
	): ListenableFuture<List<MediaItem>> = load {
		mediaItems.flatMap { expandItem(it) }
	}

	/**
	 * Same as [onAddMediaItems], but also adjusts the start index so playback begins at the
	 * selected item within the expanded collection instead of the first item of the collection.
	 */
	override fun onSetMediaItems(
		mediaSession: MediaSession,
		controller: MediaSession.ControllerInfo,
		mediaItems: List<MediaItem>,
		startIndex: Int,
		startPositionMs: Long
	): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = load {
		val requestedIndex = startIndex.takeIf { it != C.INDEX_UNSET } ?: 0
		val selectedSongId = mediaItems.getOrNull(requestedIndex)?.mediaId
			?.takeIf { it.startsWith(MediaIds.PREFIX_SONG) }
			?.removePrefix(MediaIds.PREFIX_SONG)
		val expanded = mediaItems.flatMap { expandItem(it) }

		if (reorderSelectedFirst && selectedSongId != null) {
			val selectedIndex = expanded.indexOfFirst { it.mediaId == MediaIds.PREFIX_SONG + selectedSongId }
			if (selectedIndex > 0) {
				val queue = expanded.subList(selectedIndex, expanded.size) + expanded.subList(0, selectedIndex)
				return@load MediaSession.MediaItemsWithStartPosition(queue, 0, startPositionMs)
			}
		}

		val resolvedIndex = when {
			expanded.isEmpty() -> 0
			selectedSongId == null -> requestedIndex.coerceIn(0, expanded.lastIndex)
			else -> expanded.indexOfFirst { it.mediaId == MediaIds.PREFIX_SONG + selectedSongId }
				.takeIf { it >= 0 }
				?: requestedIndex.coerceIn(0, expanded.lastIndex)
		}
		MediaSession.MediaItemsWithStartPosition(expanded, resolvedIndex, startPositionMs)
	}

	// region browse tree

	private fun rootItem(): MediaItem = MediaItem.Builder()
		.setMediaId(MediaIds.ROOT)
		.setMediaMetadata(
			MediaMetadata.Builder()
				.setTitle("Navic")
				.setIsBrowsable(true)
				.setIsPlayable(false)
				.setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
				.build()
		)
		.build()

	private fun rootChildren(): List<MediaItem> = listOf(
		categoryItem(MediaIds.CATEGORY_PLAYLISTS, "Playlists", MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS),
		categoryItem(MediaIds.CATEGORY_ALBUMS, "Albums", MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS),
		categoryItem(MediaIds.CATEGORY_ARTISTS, "Artists", MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS),
		categoryItem(MediaIds.CATEGORY_GENRES, "Genres", MediaMetadata.MEDIA_TYPE_FOLDER_GENRES),
		categoryItem(MediaIds.CATEGORY_SONGS, "Songs", MediaMetadata.MEDIA_TYPE_MIXED),
		categoryItem(MediaIds.CATEGORY_RADIO, "Radio", MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS)
	)

	private fun categoryItem(mediaId: String, title: String, mediaType: Int): MediaItem =
		MediaItem.Builder()
			.setMediaId(mediaId)
			.setMediaMetadata(
				MediaMetadata.Builder()
					.setTitle(title)
					.setIsBrowsable(true)
					.setIsPlayable(false)
					.setMediaType(mediaType)
					.build()
			)
			.build()

	private fun albumItem(album: AlbumEntity): MediaItem {
		val metadata = MediaMetadata.Builder()
			.setTitle(album.name)
			.setArtist(album.artistName)
			.setSubtitle(album.artistName)
			.setAlbumTitle(album.name)
			.setTotalTrackCount(album.songCount)
			.setIsBrowsable(true)
			.setIsPlayable(false)
			.setMediaType(MediaMetadata.MEDIA_TYPE_ALBUM)

		album.coverArtId.takeIf { it.isNotBlank() }?.let { coverArtId ->
			metadata.setArtworkUri(sessionManager.getCoverArtUrl(coverArtId).toUri())
		}

		return MediaItem.Builder()
			.setMediaId(MediaIds.PREFIX_ALBUM + album.albumId)
			.setMediaMetadata(metadata.build())
			.build()
	}

	private fun albumItem(album: AlbumWithSongs): MediaItem = albumItem(album.album)

	private fun artistItem(artist: ArtistEntity): MediaItem {
		val metadata = MediaMetadata.Builder()
			.setTitle(artist.name)
			.setArtist(artist.name)
			.setSubtitle("${artist.albumCount} albums")
			.setIsBrowsable(true)
			.setIsPlayable(false)
			.setMediaType(MediaMetadata.MEDIA_TYPE_ARTIST)

		artist.coverArtId?.takeIf { it.isNotBlank() }?.let { coverArtId ->
			metadata.setArtworkUri(sessionManager.getCoverArtUrl(coverArtId).toUri())
		}

		return MediaItem.Builder()
			.setMediaId(MediaIds.PREFIX_ARTIST + artist.artistId)
			.setMediaMetadata(metadata.build())
			.build()
	}

	private fun playlistItem(playlist: PlaylistEntity): MediaItem {
		val metadata = MediaMetadata.Builder()
			.setTitle(playlist.name)
			.setSubtitle("${playlist.songCount} songs")
			.setIsBrowsable(true)
			.setIsPlayable(false)
			.setMediaType(MediaMetadata.MEDIA_TYPE_PLAYLIST)

		playlist.coverArtId?.takeIf { it.isNotBlank() }?.let { coverArtId ->
			metadata.setArtworkUri(sessionManager.getCoverArtUrl(coverArtId).toUri())
		}

		return MediaItem.Builder()
			.setMediaId(MediaIds.PREFIX_PLAYLIST + playlist.playlistId)
			.setMediaMetadata(metadata.build())
			.build()
	}

	private fun playlistItem(playlist: PlaylistWithSongs): MediaItem = playlistItem(playlist.playlist)

	private fun genreItem(genre: GenreEntity): MediaItem =
		MediaItem.Builder()
			.setMediaId(MediaIds.PREFIX_GENRE + genre.genreName)
			.setMediaMetadata(
				MediaMetadata.Builder()
					.setTitle(genre.genreName)
					.setSubtitle("${genre.albumCount} albums")
					.setIsBrowsable(true)
					.setIsPlayable(false)
					.setMediaType(MediaMetadata.MEDIA_TYPE_GENRE)
					.build()
			)
			.build()

	private fun buildSongItem(song: SongEntity): MediaItem {
		val metadata = MediaMetadata.Builder()
			.setTitle(song.title)
			.setArtist(song.artistName)
			.setSubtitle(song.artistName)
			.setAlbumTitle(song.albumTitle)
			.setDurationMs(song.duration.inWholeMilliseconds)
			.setTrackNumber(song.trackNumber)
			.setIsBrowsable(false)
			.setIsPlayable(true)
			.setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)

		song.coverArtId?.takeIf { it.isNotBlank() }?.let { coverArtId ->
			metadata.setArtworkUri(sessionManager.getCoverArtUrl(coverArtId).toUri())
		}

		return MediaItem.Builder()
			.setMediaId(MediaIds.PREFIX_SONG + song.songId)
			.setUri(songUri(song))
			.setMediaMetadata(metadata.build())
			.build()
	}

	private fun buildRadioItem(radio: RadioEntity): MediaItem =
		MediaItem.Builder()
			.setMediaId(MediaIds.PREFIX_RADIO + radio.radioId)
			.setUri(radio.streamUrl.toUri())
			.setLiveConfiguration(MediaItem.LiveConfiguration.Builder().build())
			.setMediaMetadata(
				MediaMetadata.Builder()
					.setTitle(radio.name)
					.setArtist("Live Radio")
					.setSubtitle("Live Radio")
					.setIsBrowsable(false)
					.setIsPlayable(true)
					.setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
					.build()
			)
			.build()

	// endregion

	// region playback resolution

	/**
	 * Expands a requested [MediaItem] into a playable queue. Leaf items that only carry a
	 * `mediaId` are resolved to their full collection (album, playlist, artist or genre), which is
	 * the queue Android Auto builds when a single song is selected.
	 */
	private suspend fun expandItem(item: MediaItem): List<MediaItem> {
		if (item.localConfiguration != null) return listOf(item)

		item.requestMetadata.searchQuery?.takeIf { it.isNotBlank() }?.let { query ->
			songDao.searchSongsList(query).firstOrNull()?.let { return albumTracks(it) }
		}

		val id = item.mediaId
		return when {
			id.startsWith(MediaIds.PREFIX_SONG) -> {
				val song = songDao.getSongById(id.removePrefix(MediaIds.PREFIX_SONG))
					?: return listOf(item)
				val source = sourceCache[song.songId]
				val tracks = when {
					source != null && source.startsWith(MediaIds.PREFIX_PLAYLIST) ->
						playlistTracks(source.removePrefix(MediaIds.PREFIX_PLAYLIST))

					source != null && source.startsWith(MediaIds.PREFIX_ALBUM) ->
						albumDao.getAlbumById(source.removePrefix(MediaIds.PREFIX_ALBUM))
							?.let { albumTracks(it) }

					source != null && source.startsWith(MediaIds.PREFIX_ARTIST) ->
						albumDao.getAlbumsByArtistList(source.removePrefix(MediaIds.PREFIX_ARTIST))
							.flatMap { albumTracks(it) }

					source != null && source.startsWith(MediaIds.PREFIX_GENRE) ->
						albumDao.getAlbumsByGenreList(source.removePrefix(MediaIds.PREFIX_GENRE))
							.flatMap { albumTracks(it) }

					else -> null
				}
				tracks?.ifEmpty { null } ?: albumTracks(song)
			}

			id.startsWith(MediaIds.PREFIX_ALBUM) ->
				albumDao.getAlbumById(id.removePrefix(MediaIds.PREFIX_ALBUM))
					?.let { albumTracks(it) }
					?: listOf(item)

			id.startsWith(MediaIds.PREFIX_PLAYLIST) ->
				playlistTracks(id.removePrefix(MediaIds.PREFIX_PLAYLIST))
					?: listOf(item)

			id.startsWith(MediaIds.PREFIX_ARTIST) ->
				albumDao.getAlbumsByArtistList(id.removePrefix(MediaIds.PREFIX_ARTIST))
					.flatMap { albumTracks(it) }
					.ifEmpty { listOf(item) }

			id.startsWith(MediaIds.PREFIX_GENRE) ->
				albumDao.getAlbumsByGenreList(id.removePrefix(MediaIds.PREFIX_GENRE))
					.flatMap { albumTracks(it) }
					.ifEmpty { listOf(item) }

			id.startsWith(MediaIds.PREFIX_RADIO) -> {
				val radio = radioDao.getRadioById(id.removePrefix(MediaIds.PREFIX_RADIO))
				if (radio != null) listOf(buildRadioItem(radio)) else listOf(item)
			}

			else -> listOf(item)
		}
	}

	private suspend fun playlistTracks(playlistId: String): List<MediaItem>? =
		playlistDao.getPlaylistById(playlistId)
			?.songs
			?.sortedBy { it.crossRef.position }
			?.map { buildSongItem(it.song) }

	private suspend fun albumTracks(song: SongEntity): List<MediaItem> {
		val album = song.belongsToAlbumId?.let { albumDao.getAlbumById(it) }
		return if (album != null) albumTracks(album) else listOf(buildSongItem(song))
	}

	private fun albumTracks(album: AlbumWithSongs): List<MediaItem> = album.songs
		.sortedWith(compareBy({ it.discNumber ?: 1 }, { it.trackNumber ?: 0 }))
		.map { buildSongItem(it) }

	// endregion

	// region helpers

	private suspend fun search(query: String): List<MediaItem> {
		val trimmed = query.trim()
		if (trimmed.isEmpty()) return emptyList()

		val albums = albumDao.searchAlbumsList(trimmed).map { albumItem(it) }
		val artists = artistDao.searchArtistsList(trimmed).map { artistItem(it) }
		val songs = songDao.searchSongsList(trimmed).map {
			sourceCache[it.songId] = null
			buildSongItem(it)
		}
		val playlists = playlistDao.searchPlaylistsList(trimmed).map { playlistItem(it) }

		return albums + artists + songs + playlists
	}

	private fun songUri(song: SongEntity): Uri {
		val localPath = downloadManager.getDownloadedFilePath(song.songId)
		return if (localPath != null) {
			File(localPath).toUri()
		} else {
			streamUri(song.songId)
		}
	}

	private fun streamUri(songId: String): Uri {
		val isCellular = connectivityManager.isCellular.value
		val bitrate = if (preferenceManager.isAdvancedTranscodingActive) {
			if (isCellular) preferenceManager.customMaxBitrateCellular else preferenceManager.customMaxBitrateWifi
		} else {
			if (isCellular) preferenceManager.streamingQualityCellular.bitrateAndroid else preferenceManager.streamingQualityWifi.bitrateAndroid
		}
		val container = if (preferenceManager.isAdvancedTranscodingActive) {
			if (isCellular) preferenceManager.customFormatCellular else preferenceManager.customFormatWifi
		} else {
			if (isCellular) preferenceManager.streamingQualityCellular.containerAndroid else preferenceManager.streamingQualityWifi.containerAndroid
		}
		return sessionManager.api.getStreamUrl(songId, bitrate, container?.takeIf { it.isNotBlank() })
			.toUri()
			.buildUpon()
			.appendQueryParameter("estimateContentLength", "true")
			.build()
	}

	private fun <T> load(block: suspend () -> T): ListenableFuture<T> {
		val future = SettableFuture.create<T>()
		scope.launch {
			try {
				future.set(withContext(Dispatchers.IO) { block() })
			} catch (e: Exception) {
				Logger.w("MediaBrowser", "browse request failed", e)
				future.setException(e)
			}
		}
		return future
	}

	// endregion
}
