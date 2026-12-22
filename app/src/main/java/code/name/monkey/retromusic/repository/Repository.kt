/*
 * Copyright (c) 2019 Hemanth Savarla.
 *
 * Licensed under the GNU General Public License v3
 *
 * This is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by
 *  the Free Software Foundation either version 3 of the License, or (at your option) any later version.
 *
 * This software is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 */

package code.name.monkey.retromusic.repository

import android.content.Context
import androidx.lifecycle.LiveData
import androidx.lifecycle.map
import code.name.monkey.retromusic.*
import code.name.monkey.retromusic.db.*
import code.name.monkey.retromusic.fragments.search.Filter
import code.name.monkey.retromusic.model.*
import code.name.monkey.retromusic.model.smartplaylist.NotPlayedPlaylist
import code.name.monkey.retromusic.animatedcover.AnimatedCoverResolver
import code.name.monkey.retromusic.network.LastFmBiographyFetcher
import code.name.monkey.retromusic.util.PreferenceUtil
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Calendar
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.min

interface Repository {

    fun historySong(): List<HistoryEntity>
    fun favorites(): LiveData<List<SongEntity>>
    fun observableHistorySongs(): LiveData<List<Song>>
    fun albumById(albumId: Long): Album
    fun playlistSongs(playListId: Long): LiveData<List<SongEntity>>
    suspend fun fetchAlbums(): List<Album>
    suspend fun albumByIdAsync(albumId: Long): Album
    suspend fun allSongs(): List<Song>
    suspend fun fetchArtists(): List<Artist>
    suspend fun albumArtists(): List<Artist>
    suspend fun fetchMultiArtists(): List<Artist>
    suspend fun fetchLegacyPlaylist(): List<Playlist>
    suspend fun fetchGenres(): List<Genre>
    suspend fun search(query: String?, filter: Filter): MutableList<Any>
    suspend fun getPlaylistSongs(playlist: Playlist): List<Song>
    suspend fun getGenre(genreId: Long): List<Song>
    suspend fun artistById(artistId: Long): Artist
    suspend fun albumArtistByName(name: String): Artist
    suspend fun multiArtistByName(name: String): Artist
    suspend fun artistBiography(artistName: String): String?
    suspend fun recentArtists(): List<Artist>
    suspend fun topArtists(): List<Artist>
    suspend fun topAlbums(): List<Album>
    suspend fun recentAlbums(): List<Album>
    suspend fun recentArtistsHome(): Home
    suspend fun topArtistsHome(): Home
    suspend fun topAlbumsHome(): Home
    suspend fun recentAlbumsHome(): Home
    suspend fun favoritePlaylistHome(): Home
    suspend fun suggestions(): List<Song>
    suspend fun forYouNowSongs(): List<Song>
    suspend fun rediscoverSongs(): List<Song>
    suspend fun listeningStats(): ListeningStats
    suspend fun genresHome(): Home
    suspend fun playlists(): Home
    suspend fun homeSections(): List<Home>

    suspend fun playlist(playlistId: Long): Playlist
    suspend fun fetchPlaylistWithSongs(): List<PlaylistWithSongs>
    suspend fun playlistSongs(playlistWithSongs: PlaylistWithSongs): List<Song>
    suspend fun insertSongs(songs: List<SongEntity>)
    suspend fun checkPlaylistExists(playlistName: String): List<PlaylistEntity>
    suspend fun createPlaylist(playlistEntity: PlaylistEntity): Long
    suspend fun fetchPlaylists(): List<PlaylistEntity>
    suspend fun deleteRoomPlaylist(playlists: List<PlaylistEntity>)
    suspend fun renameRoomPlaylist(playlistId: Long, name: String)
    suspend fun deleteSongsInPlaylist(songs: List<SongEntity>)
    suspend fun removeSongFromPlaylist(songEntity: SongEntity)
    suspend fun deletePlaylistSongs(playlists: List<PlaylistEntity>)
    suspend fun favoritePlaylist(): PlaylistEntity
    suspend fun isFavoriteSong(songEntity: SongEntity): List<SongEntity>
    suspend fun upsertSongInHistory(currentSong: Song)
    suspend fun favoritePlaylistSongs(): List<SongEntity>
    suspend fun recentSongs(): List<Song>
    suspend fun latestAddedSongs(limit: Int): List<Song>
    suspend fun topPlayedSongs(): List<Song>
    suspend fun upsertSongInPlayCount(playCountEntity: PlayCountEntity)
    suspend fun deleteSongInPlayCount(playCountEntity: PlayCountEntity)
    suspend fun deleteSongInHistory(songId: Long)
    suspend fun clearSongHistory()
    suspend fun findSongExistInPlayCount(songId: Long): PlayCountEntity?
    suspend fun playCountSongs(): List<PlayCountEntity>
    suspend fun deleteSongs(songs: List<Song>)
    suspend fun searchArtists(query: String): List<Artist>
    suspend fun searchSongs(query: String): List<Song>
    suspend fun searchAlbums(query: String): List<Album>
    suspend fun isSongFavorite(songId: Long): Boolean
    fun getSongByGenre(genreId: Long): Song
    fun checkPlaylistExists(playListId: Long): LiveData<Boolean>
    fun getPlaylist(playlistId: Long): LiveData<PlaylistWithSongs>
}

class RealRepository(
    private val context: Context,
    private val songRepository: SongRepository,
    private val albumRepository: AlbumRepository,
    private val artistRepository: ArtistRepository,
    private val genreRepository: GenreRepository,
    private val lastAddedRepository: LastAddedRepository,
    private val playlistRepository: PlaylistRepository,
    private val searchRepository: RealSearchRepository,
    private val topPlayedRepository: TopPlayedRepository,
    private val roomRepository: RoomRepository,
) : Repository {

    override suspend fun deleteSongs(songs: List<Song>) = roomRepository.deleteSongs(songs)

    override suspend fun searchSongs(query: String): List<Song> = songRepository.songs(query)

    override suspend fun searchAlbums(query: String): List<Album> = albumRepository.albums(query)

    override suspend fun isSongFavorite(songId: Long): Boolean =
        roomRepository.isSongFavorite(context, songId)

    override fun getSongByGenre(genreId: Long): Song = genreRepository.song(genreId)

    override suspend fun searchArtists(query: String): List<Artist> =
    if (PreferenceUtil.multiArtistsEnabled) artistRepository.multiArtists(query)
    else artistRepository.artists(query)

    override suspend fun fetchAlbums(): List<Album> = albumRepository.albums()

    override suspend fun albumByIdAsync(albumId: Long): Album = albumRepository.album(albumId)

    override fun albumById(albumId: Long): Album = albumRepository.album(albumId)

    override suspend fun fetchArtists(): List<Artist> = artistRepository.artists()

    override suspend fun albumArtists(): List<Artist> = artistRepository.albumArtists()

    override suspend fun fetchMultiArtists(): List<Artist> = artistRepository.multiArtists()

    override suspend fun artistById(artistId: Long): Artist = artistRepository.artist(artistId)

    override suspend fun albumArtistByName(name: String): Artist =
        artistRepository.albumArtist(name)

    override suspend fun multiArtistByName(name: String): Artist =
        artistRepository.multiArtistByName(name)

    // Apple Music's biography first (same source as the artist pictures), Last.fm when it has none
    override suspend fun artistBiography(artistName: String): String? =
        AnimatedCoverResolver.get(context).resolveArtistBio(artistName)?.takeIf { it.isNotBlank() }
            ?: LastFmBiographyFetcher.fetchBiography(context, artistName)

    // The home sections and their detail screens used to disappear when the old stores were empty:
    // "recent" only looks inside the "last added" period setting, and "top" uses the old play-count
    // store (it starts again from zero after a reinstall). When they are empty, fall back to the
    // newest songs on the device / the Room play counts.
    override suspend fun recentArtists(): List<Artist> =
        lastAddedRepository.recentArtists().ifEmpty { lastAddedRepository.latestArtists(200) }

    override suspend fun recentAlbums(): List<Album> =
        lastAddedRepository.recentAlbums().ifEmpty { lastAddedRepository.latestAlbums(200) }

    override suspend fun topArtists(): List<Artist> =
        topPlayedRepository.topArtists()
            .ifEmpty { topPlayedRepository.artistsFromSongs(playedSongsByCount()) }

    override suspend fun topAlbums(): List<Album> =
        topPlayedRepository.topAlbums()
            .ifEmpty { topPlayedRepository.albumsFromSongs(playedSongsByCount()) }

    /** Songs you played, most played first (Room play counts), limited to what is still on the device. */
    private suspend fun playedSongsByCount(): List<Song> {
        val library = songRepository.songs().associateBy { it.id }
        return roomRepository.playCountSongs()
            .sortedByDescending { it.playCount }
            .mapNotNull { library[it.id] }
            .take(100)
    }

    override suspend fun fetchLegacyPlaylist(): List<Playlist> = playlistRepository.playlists()

    override suspend fun fetchGenres(): List<Genre> = genreRepository.genres()

    override suspend fun allSongs(): List<Song> = songRepository.songs()

    suspend fun refreshPlaylistSongs() =
        roomRepository.refreshPlaylistSongs(songRepository.songs())

    override suspend fun search(query: String?, filter: Filter): MutableList<Any> =
        searchRepository.searchAll(context, query, filter)

    override suspend fun getPlaylistSongs(playlist: Playlist): List<Song> =
        if (playlist is AbsCustomPlaylist) {
            playlist.songs()
        } else {
            PlaylistSongsLoader.getPlaylistSongList(context, playlist.id)
        }

    override suspend fun getGenre(genreId: Long): List<Song> = genreRepository.songs(genreId)

    override suspend fun homeSections(): List<Home> {
        val homeSections = mutableListOf<Home>()
        val sections: List<Home> = listOf(
            topArtistsHome(),
            topAlbumsHome(),
            recentArtistsHome(),
            recentAlbumsHome(),
            favoritePlaylistHome()
        )
        for (section in sections) {
            if (section.arrayList.isNotEmpty()) {
                homeSections.add(section)
            }
        }
        return homeSections
    }


    override suspend fun playlist(playlistId: Long) =
        playlistRepository.playlist(playlistId)

    override suspend fun fetchPlaylistWithSongs(): List<PlaylistWithSongs> =
        roomRepository.playlistWithSongs()

    override fun getPlaylist(playlistId: Long): LiveData<PlaylistWithSongs> = roomRepository.getPlaylist(playlistId)

    override suspend fun playlistSongs(playlistWithSongs: PlaylistWithSongs): List<Song> =
        playlistWithSongs.songs.map {
            it.toSong()
        }

    override fun playlistSongs(playListId: Long): LiveData<List<SongEntity>> =
        roomRepository.getSongs(playListId)

    override suspend fun insertSongs(songs: List<SongEntity>) =
        roomRepository.insertSongs(songs)

    override suspend fun checkPlaylistExists(playlistName: String): List<PlaylistEntity> =
        roomRepository.checkPlaylistExists(playlistName)

    override fun checkPlaylistExists(playListId: Long): LiveData<Boolean> =
        roomRepository.checkPlaylistExists(playListId)

    override suspend fun createPlaylist(playlistEntity: PlaylistEntity): Long =
        roomRepository.createPlaylist(playlistEntity)

    override suspend fun fetchPlaylists(): List<PlaylistEntity> = roomRepository.playlists()

    override suspend fun deleteRoomPlaylist(playlists: List<PlaylistEntity>) =
        roomRepository.deletePlaylistEntities(playlists)

    override suspend fun renameRoomPlaylist(playlistId: Long, name: String) =
        roomRepository.renamePlaylistEntity(playlistId, name)

    override suspend fun deleteSongsInPlaylist(songs: List<SongEntity>) =
        roomRepository.deleteSongsInPlaylist(songs)

    override suspend fun removeSongFromPlaylist(songEntity: SongEntity) =
        roomRepository.removeSongFromPlaylist(songEntity)

    override suspend fun deletePlaylistSongs(playlists: List<PlaylistEntity>) =
        roomRepository.deletePlaylistSongs(playlists)

    override suspend fun favoritePlaylist(): PlaylistEntity =
        roomRepository.favoritePlaylist(context.getString(R.string.favorites))

    override suspend fun isFavoriteSong(songEntity: SongEntity): List<SongEntity> =
        roomRepository.isFavoriteSong(songEntity)

    override suspend fun upsertSongInHistory(currentSong: Song) =
        roomRepository.upsertSongInHistory(currentSong)

    override suspend fun favoritePlaylistSongs(): List<SongEntity> =
        roomRepository.favoritePlaylistSongs(context.getString(R.string.favorites))

    override suspend fun recentSongs(): List<Song> = lastAddedRepository.recentSongs()

    override suspend fun latestAddedSongs(limit: Int): List<Song> =
        lastAddedRepository.latestSongs(limit)

    override suspend fun topPlayedSongs(): List<Song> = topPlayedRepository.topTracks()

    override suspend fun upsertSongInPlayCount(playCountEntity: PlayCountEntity) =
        roomRepository.upsertSongInPlayCount(playCountEntity)

    override suspend fun deleteSongInPlayCount(playCountEntity: PlayCountEntity) =
        roomRepository.deleteSongInPlayCount(playCountEntity)

    override suspend fun deleteSongInHistory(songId: Long) =
        roomRepository.deleteSongInHistory(songId)

    override suspend fun clearSongHistory() {
        roomRepository.clearSongHistory()
    }

    override suspend fun findSongExistInPlayCount(songId: Long): PlayCountEntity? =
        roomRepository.findSongExistInPlayCount(songId)

    override suspend fun playCountSongs(): List<PlayCountEntity> =
        roomRepository.playCountSongs()

    override fun observableHistorySongs(): LiveData<List<Song>> =
        roomRepository.observableHistorySongs().map {
            it.fromHistoryToSongs()
        }

    override fun historySong(): List<HistoryEntity> =
        roomRepository.historySongs()

    override fun favorites(): LiveData<List<SongEntity>> =
        roomRepository.favoritePlaylistLiveData(context.getString(R.string.favorites))

    override suspend fun suggestions(): List<Song> {
        return NotPlayedPlaylist().songs().shuffled().takeIf {
            it.size > 9
        } ?: emptyList()
    }

    // ---- home tiles: For You Now / Rediscover / Listening stats -------------------------------

    /**
     * Songs that fit "right now": how often you play them, how close their last play is to the
     * current hour of the day, and whether the artist is one you were just listening to.
     * (The play-count table only keeps the LAST play time per song, so time-of-day is an
     * approximation, not a full habit model.)
     */
    override suspend fun forYouNowSongs(): List<Song> {
        val library = songRepository.songs().associateBy { it.id }
        if (library.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        val nowHour = hourOf(now)
        val played = roomRepository.playCountSongs().filter { library.containsKey(it.id) }
        val recentArtists = roomRepository.historySongs().take(5).map { it.artistName }.toSet()
        val maxLog = ln(1.0 + (played.maxOfOrNull { it.playCount } ?: 1))

        val ranked = played
            .filter { now - it.timePlayed > TEN_MINUTES }   // don't repeat what just played
            .map { e ->
                val plays = if (maxLog > 0) ln(1.0 + e.playCount) / maxLog else 0.0
                val hourGap = circularHourGap(hourOf(e.timePlayed), nowHour)
                val timeFit = (1.0 - hourGap / 4.0).coerceAtLeast(0.0)
                val artistFit = if (e.artistName in recentArtists) 1.0 else 0.0
                e.id to (0.45 * plays + 0.35 * timeFit + 0.20 * artistFit)
            }
            .sortedByDescending { it.second }
            .mapNotNull { library[it.first] }
            .take(40)

        if (ranked.size >= 20) return ranked
        val used = ranked.map { it.id }.toHashSet()
        return ranked + library.values.filter { it.id !in used }.shuffled().take(40 - ranked.size)
    }

    /** Songs you played a lot but not for a while (14+ days), oldest love first. */
    override suspend fun rediscoverSongs(): List<Song> {
        val library = songRepository.songs().associateBy { it.id }
        if (library.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        val played = roomRepository.playCountSongs().filter { library.containsKey(it.id) }

        val ranked = played
            .map { e -> e to (now - e.timePlayed) / ONE_DAY.toDouble() }
            .filter { it.second >= 14.0 }
            .sortedByDescending { (e, days) -> ln(1.0 + e.playCount) * min(days / 30.0, 6.0) }
            .mapNotNull { library[it.first.id] }
            .take(50)

        if (ranked.size >= 20) return ranked
        val used = ranked.map { it.id }.toHashSet()
        val playedIds = played.map { it.id }.toHashSet()
        val neverPlayed = library.values
            .filter { it.id !in used && it.id !in playedIds }
            .shuffled()
            .take(50 - ranked.size)
        return ranked + neverPlayed
    }

    override suspend fun listeningStats(): ListeningStats {
        val libraryIds = songRepository.songs().map { it.id }.toHashSet()
        val played = roomRepository.playCountSongs().filter { it.id in libraryIds && it.playCount > 0 }

        val topSong = played.maxByOrNull { it.playCount }
        val topArtist = played.groupBy { it.artistName }
            .mapValues { entry -> entry.value.sumOf { it.playCount } }
            .maxByOrNull { it.value }
        val topAlbum = played.groupBy { it.albumId to it.albumName }
            .mapValues { entry -> entry.value.sumOf { it.playCount } }
            .maxByOrNull { it.value }

        return ListeningStats(
            totalPlays = played.sumOf { it.playCount },
            totalListeningMillis = played.sumOf { it.playCount.toLong() * it.duration },
            songsPlayed = played.size,
            librarySongs = libraryIds.size,
            topSongTitle = topSong?.title,
            topSongArtist = topSong?.artistName,
            topSongPlays = topSong?.playCount ?: 0,
            topArtistName = topArtist?.key,
            topArtistPlays = topArtist?.value ?: 0,
            topAlbumName = topAlbum?.key?.second,
            topAlbumPlays = topAlbum?.value ?: 0
        )
    }

    private fun hourOf(millis: Long): Int =
        Calendar.getInstance().apply { timeInMillis = millis }.get(Calendar.HOUR_OF_DAY)

    private fun circularHourGap(a: Int, b: Int): Int {
        val d = abs(a - b)
        return min(d, 24 - d)
    }

    private companion object {
        const val TEN_MINUTES = 10L * 60 * 1000
        const val ONE_DAY = 24L * 60 * 60 * 1000
    }

    override suspend fun genresHome(): Home {
        val genres = genreRepository.genres().shuffled()
        return Home(genres, GENRES, R.string.genres)
    }

    override suspend fun playlists(): Home {
        val playlist = playlistRepository.playlists()
        return Home(playlist, PLAYLISTS, R.string.playlists)
    }

    override suspend fun recentArtistsHome(): Home {
        val artists = recentArtists().take(5)
        return Home(artists, RECENT_ARTISTS, R.string.recent_artists)
    }

    override suspend fun recentAlbumsHome(): Home {
        val albums = recentAlbums().take(5)
        return Home(albums, RECENT_ALBUMS, R.string.recent_albums)
    }

    override suspend fun topAlbumsHome(): Home {
        val albums = topAlbums().take(5)
        return Home(albums, TOP_ALBUMS, R.string.top_albums)
    }

    override suspend fun topArtistsHome(): Home {
        val artists = topArtists().take(5)
        return Home(artists, TOP_ARTISTS, R.string.top_artists)
    }

    override suspend fun favoritePlaylistHome(): Home {
        val songs = favoritePlaylistSongs().map {
            it.toSong()
        }
        return Home(songs, FAVOURITES, R.string.favorites)
    }

}
