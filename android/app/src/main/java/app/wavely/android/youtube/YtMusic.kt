package app.wavely.android.youtube

import app.wavely.android.core.Cause
import app.wavely.android.core.WavelyException
import app.wavely.android.core.at
import app.wavely.android.core.find
import app.wavely.android.core.list
import app.wavely.android.core.model.ArtistRef
import app.wavely.android.core.model.Track
import app.wavely.android.core.str
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** YouTube Music: Suche, Seiten, Bibliothek und Bearbeiten (wie `native/src/services/ytm.rs`) */
class YtMusic(
    private val tube: InnerTube,
    private val login: YtLogin,
    /** Einstellung „KI-Songs ausblenden“: wirkt auf Suche, Radio, Startseite und Stimmungen */
    private val hideAi: () -> Boolean = { false },
) {
    val loggedIn get() = login.state.value == YtLoginState.LOGGED_IN

    // --- Suche -----------------------------------------------------------

    suspend fun search(query: String): YtSearch = coroutineScope {
        val tracks = async { withoutAi(searchTracks(query)) }
        val albums = async { optional { collections(searchItems(query, ALBUMS)) } }
        val artists = async { optional { searchItems(query, ARTISTS).filterIsInstance<YtItem.Artist>().map { it.card } } }
        val playlists = async { optional { collections(searchItems(query, PLAYLISTS)) } }
        YtSearch(tracks.await(), albums.await().orEmpty(), artists.await().orEmpty(), playlists.await().orEmpty())
    }

    suspend fun searchTracks(query: String): List<Track> = songs(searchItems(query, TRACKS))

    private suspend fun searchItems(query: String, filter: String): List<YtItem> {
        val page = tube.request("search") {
            put("query", query)
            put("params", filter)
        }
        return YtParser.sections(page).filter { it.at("musicShelfRenderer") != null }.flatMap { YtParser.items(YtParser.sectionItems(it)) }
    }

    suspend fun suggestions(input: String): List<String> {
        val page = tube.request("music/get_search_suggestions") { put("input", input) }
        return page.list("contents").flatMap { it.list("searchSuggestionsSectionRenderer", "contents") }
            .mapNotNull { YtParser.text(it.at("searchSuggestionRenderer", "suggestion")) }
    }

    // --- Seiten ------------------------------------------------------------

    suspend fun collection(kind: String, id: String): YtCollectionDetail = if (kind == "album") album(id) else ownPlaylist(id) ?: playlist(id)

    /** Ob eine Playlist einem gehört (und sich ändern lässt), steht nur in der angemeldeten Antwort */
    private suspend fun ownPlaylist(id: String): YtCollectionDetail? {
        if (!loggedIn || !id.startsWith("PL")) return null
        return optional { login.withLogin { playlistPage(id, true, MAX_TRACKS) } }
    }

    suspend fun album(id: String): YtCollectionDetail {
        val page = browse(id)
        val header = header(page)
        val title = YtParser.text(header.at("title")) ?: throw notFound("Das Album")
        val artists = header.list("straplineTextOne", "runs").ifEmpty { header.list("subtitle", "runs") }.mapNotNull { r ->
            r.str("navigationEndpoint", "browseEndpoint", "browseId")?.takeIf { it.startsWith("UC") }?.let { ArtistRef(it, r.str("text").orEmpty()) }
        }.ifEmpty { listOfNotNull(YtParser.text(header.at("straplineTextOne"))?.let { ArtistRef(null, it) }) }
        val info = YtCollection(
            id = id,
            kind = "album",
            title = title,
            subtitle = artists.joinToString(", ") { it.name }.takeIf { it.isNotEmpty() },
            artworkUrl = YtParser.thumbnail(header.at("thumbnail")),
        )
        val shelf = shelf(page) ?: throw notFound("Das Album")
        val items = YtParser.items(YtParser.sectionItems(shelf), YtParser.Context(album = info, albumArtists = artists)).filterIsInstance<YtItem.Song>()
        return YtCollectionDetail(info, withoutVideos(page, items))
    }

    /** YouTube tauscht in Alben Songs gegen Musikvideos; die Tonspuren stehen in der Album-Playlist */
    private suspend fun withoutVideos(page: JsonObject, items: List<YtItem.Song>): List<Track> {
        if (items.none { it.video }) return items.map { it.track }
        val listId = page.str("microformat", "microformatDataRenderer", "urlCanonical")?.substringAfter("list=", "").orEmpty()
        if (listId.isEmpty()) return items.map { it.track }
        val originals = optional {
            shelf(browse("VL$listId"))?.let { YtParser.items(YtParser.sectionItems(it)).filterIsInstance<YtItem.Song>() }
        }.orEmpty().filter { !it.video }.associateBy { it.track.title }
        return items.map { item ->
            val original = originals[item.track.title].takeIf { item.video }?.track ?: return@map item.track
            item.track.copy(id = original.id, url = original.url, duration = original.duration.takeIf { it > 0 } ?: item.track.duration)
        }
    }

    suspend fun playlist(id: String, limit: Int = MAX_TRACKS): YtCollectionDetail {
        if (id == LIKED_ID) return login.withLogin { playlistPage(id, true, limit) }
        // Öffentliche Playlists gehen ohne Anmeldung; private findet YouTube nur mit Anmeldung
        return try {
            playlistPage(id, false, limit)
        } catch (e: WavelyException) {
            if (!loggedIn || e.reason == Cause.OFFLINE) throw e
            login.withLogin { playlistPage(id, true, limit) }
        }
    }

    private suspend fun playlistPage(id: String, auth: Boolean, limit: Int): YtCollectionDetail {
        val page = browse("VL$id", auth)
        val shelf = shelf(page)
        val header = header(page)
        val first = shelf?.let(YtParser::sectionItems).orEmpty()
        val tracks = songs(YtParser.items(first)).toMutableList()
        val title = YtParser.text(header.at("title"))
        if (title == null && tracks.isEmpty()) throw notFound("Die Playlist")
        forEachMore(shelf, auth) { items ->
            tracks += songs(YtParser.items(items))
            tracks.size < limit
        }
        return YtCollectionDetail(
            YtCollection(
                id = id,
                kind = "playlist",
                // Album-Playlists („OLAK…“) kommen ohne Kopf
                title = title ?: tracks.first().album ?: "Playlist",
                subtitle = header.str("facepile", "avatarStackViewModel", "text", "content") ?: YtParser.text(header.at("straplineTextOne")),
                artworkUrl = YtParser.thumbnail(header.at("thumbnail")) ?: tracks.firstOrNull()?.artworkUrl,
                editable = page.find("musicEditablePlaylistDetailHeaderRenderer") != null,
            ),
            tracks,
        )
    }

    suspend fun artist(id: String): YtArtist {
        val page = browse(id)
        val header = page.at("header", "musicImmersiveHeaderRenderer") ?: page.at("header", "musicVisualHeaderRenderer")
        val name = YtParser.text(header.at("title")) ?: throw notFound("Den Künstler")
        val self = ArtistRef(id, name)
        val tracks = mutableListOf<Track>()
        val all = mutableListOf<YtItem>()
        var allSongs: String? = null
        for (section in YtParser.sections(page)) {
            val shelf = section.at("musicShelfRenderer")
            if (shelf != null) {
                tracks += songs(YtParser.items(shelf.list("contents"), YtParser.Context(artist = self)))
                allSongs = allSongs ?: shelf.str("bottomEndpoint", "browseEndpoint", "browseId")?.takeIf { it.startsWith("VL") }?.removePrefix("VL")
                continue
            }
            val carousel = section.at("musicCarouselShelfRenderer") ?: continue
            val title = YtParser.text(carousel.at("header", "musicCarouselShelfBasicHeaderRenderer", "title")).orEmpty()
            all += YtParser.items(carousel.list("contents"), YtParser.Context(artist = self, single = title.contains("Single")))
        }
        val collections = collections(all)
        return YtArtist(
            id = id,
            name = name,
            imageUrl = YtParser.thumbnail(header.at("thumbnail")),
            description = YtParser.text(header.at("description")),
            tracks = tracks,
            albums = collections.filter { it.kind == "album" && !it.single },
            singles = collections.filter { it.kind == "album" && it.single },
            playlists = collections.filter { it.kind == "playlist" },
            similar = all.filterIsInstance<YtItem.Artist>().map { it.card },
            allSongsPlaylistId = allSongs,
        )
    }

    /** „Radio“ zu einem Song: ähnliche Titel, die YouTube Music danach spielen würde */
    suspend fun radio(videoId: String): List<Track> {
        val page = tube.request("next") {
            put("playlistId", "RDAMVM$videoId")
            put("params", "wAEB8gECeAE%3D")
            put("enablePersistentPlaylistPanel", true)
            put("isAudioOnly", true)
            put("tunerSettingValue", "AUTOMIX_SETTING_NORMAL")
        }
        return withoutAi(songs(YtParser.items(page.find("playlistPanelRenderer").list("contents"))).filter { it.id != videoId })
    }

    /** Songtext ohne Zeitstempel (`null`, wenn YouTube Music keinen hat) */
    suspend fun lyrics(videoId: String): YtLyrics? {
        val next = tube.request("next") {
            put("videoId", videoId)
            put("isAudioOnly", true)
        }
        val id = next.find("watchNextTabbedResultsRenderer").list("tabs")
            .firstNotNullOfOrNull { t -> t.str("tabRenderer", "endpoint", "browseEndpoint", "browseId")?.takeIf { it.startsWith("MPLY") } } ?: return null
        val shelf = browse(id).find("musicDescriptionShelfRenderer")
        val text = YtParser.text(shelf.at("description")) ?: return null
        val source = YtParser.text(shelf.at("footer"))?.substringAfter(':')?.trim()
        return YtLyrics(text, source?.takeIf { it.isNotEmpty() } ?: "YouTube Music")
    }

    /** Charts und Neuerscheinungen für die Startseite (ohne Anmeldung) */
    suspend fun home(): YtHome = coroutineScope {
        val albums = async { optional { newAlbums() }.orEmpty() }
        val charts = tube.request("browse") {
            put("browseId", "FEmusic_charts")
            put("params", "sgYPRkVtdXNpY19leHBsb3Jl")
            putJsonObject("formData") { putJsonArray("selectedValues") { add("DE") } }
        }
        val items = YtParser.sections(charts).flatMap { YtParser.items(YtParser.sectionItems(it)) }
        val lists = collections(items).filter { it.kind == "playlist" }
        // YouTube liefert die Chart-Songs inzwischen meist nur als Playlist-Verweis
        val topId = lists.firstOrNull { "100" in it.title }?.id
        val trendId = lists.firstOrNull { it.id.startsWith("OLAK") || it.title.contains("trend", true) }?.id
        suspend fun tracks(id: String?) = id?.let { optional { withoutAi(playlist(it, 20).tracks.take(20)) } }.orEmpty()
        val trending = async { tracks(trendId) }
        YtHome(
            top = tracks(topId).ifEmpty { withoutAi(songs(items).take(20)) },
            trending = trending.await(),
            artists = items.filterIsInstance<YtItem.Artist>().map { it.card }.distinctBy { it.id }.take(12),
            newAlbums = albums.await(),
        )
    }

    private suspend fun newAlbums(): List<YtCollection> =
        collections(YtParser.sections(browse("FEmusic_new_releases_albums")).flatMap { YtParser.items(YtParser.sectionItems(it)) }).take(20)

    /** Alben und Singles von der Künstlerseite; Untertitel ist nur der Künstler */
    suspend fun artistReleases(id: String): List<YtCollection> {
        val artist = artist(id)
        return (artist.albums + artist.singles).map { a -> a.copy(subtitle = a.subtitle?.substringBefore(" · ")?.takeIf { it != a.year?.toString() } ?: artist.name) }
    }

    /** Erscheinungstag (Unix-ms): Beim Album steht nur das Jahr, das Video des ersten Songs kennt den Tag */
    suspend fun releaseDate(albumId: String): Long? {
        val first = album(albumId).tracks.firstOrNull() ?: return null
        val text = player(first.id).find("microformatDataRenderer").let { it.str("publishDate") ?: it.str("uploadDate") }
        return text?.take(10)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }?.let { it.toEpochDay() * 86_400_000 }
    }

    private suspend fun player(videoId: String) = tube.request("player") { put("videoId", videoId) }

    /** Stimmungen und Genres */
    suspend fun moods(): List<YtMood> = moods.ifEmpty {
        YtParser.sections(browse("FEmusic_moods_and_genres")).flatMapIndexed { i, section ->
            section.list("gridRenderer", "items").map { it.at("musicNavigationButtonRenderer") }.mapNotNull { b ->
                val name = YtParser.text(b.at("buttonText")) ?: return@mapNotNull null
                // Zuerst kommen die Stimmungen, danach die Genres
                b.str("clickCommand", "browseEndpoint", "params")?.let { YtMood(name, it, mood = i == 0) }
            }
        }.also { moods = it }
    }

    private var moods = emptyList<YtMood>()

    /** Songs aus ein paar zufälligen Playlists einer Stimmung, gemischt */
    suspend fun moodTracks(params: String, playlists: Int = 3): List<Track> {
        val page = tube.request("browse") {
            put("browseId", "FEmusic_moods_and_genres_category")
            put("params", params)
        }
        val lists = YtParser.sections(page).flatMap { s -> collections(YtParser.items(YtParser.sectionItems(s))).filter { it.kind == "playlist" }.take(6) }
        var problem: Exception? = null
        val found = lists.distinctBy { it.id }.shuffled().take(playlists).flatMap { p ->
            try {
                playlist(p.id, 100).tracks
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = e
                emptyList()
            }
        }
        if (found.isEmpty()) throw problem ?: notFound("Musik zu dieser Stimmung")
        return withoutAi(found.distinctBy { it.id }.shuffled().take(60))
    }

    /**
     * Mutmaßliche KI-Songs weglassen: am Namen erkannt oder unter 10.000 Aufrufen (wie `hide_ai` am PC).
     * Ist die Zahl nicht zu bekommen, bleibt der Song.
     */
    private suspend fun withoutAi(tracks: List<Track>): List<Track> {
        if (!hideAi()) return tracks
        val turns = Semaphore(8)
        return coroutineScope {
            tracks.filterNot(::looksLikeAi).map { t -> async { t to turns.withPermit { optional { views(t.id) } } } }.awaitAll()
        }.filter { (_, views) -> views == null || views >= AI_MIN_VIEWS }.map { it.first }
    }

    private val views = ConcurrentHashMap<String, Long>()

    private suspend fun views(id: String): Long? = views[id] ?: player(id).str("videoDetails", "viewCount")?.toLongOrNull()?.also { views[id] = it }

    // --- Konto -------------------------------------------------------------

    suspend fun account(): YtAccount = login.withLogin {
        val header = tube.request("account/account_menu", auth = true) {}.find("activeAccountHeaderRenderer")
        YtAccount(YtParser.text(header.at("accountName")), YtParser.text(header.at("channelHandle")), YtParser.thumbnail(header.at("accountPhoto")))
    }

    suspend fun library(): YtLibrary = login.withLogin {
        coroutineScope {
            val playlists = async { collections(libraryItems(SAVED_PLAYLISTS)) }
            val albums = async { collections(libraryItems(SAVED_ALBUMS)) }
            YtLibrary(playlists.await().filter { it.kind == "playlist" }, albums.await().filter { it.kind == "album" })
        }
    }

    private suspend fun libraryItems(token: String): List<YtItem> {
        val out = mutableListOf<YtItem>()
        var next: String? = token
        while (next != null && out.size < 500) {
            val current = next
            val page = tube.request("browse", auth = true) { put("continuation", current) }
            val items = YtParser.items(YtParser.continuationItems(page))
            if (items.isEmpty()) break
            out += items
            next = YtParser.continuation(page.at("continuationContents") ?: page.at("onResponseReceivedActions"))
        }
        return out
    }

    /** Alle gelikten Songs (für das Herz-Symbol und Smart Shuffle) */
    suspend fun likedTracks(): List<Track> = login.withLogin { playlistPage(LIKED_ID, true, 10_000) }.tracks

    suspend fun setLike(videoId: String, liked: Boolean) {
        login.withLogin {
            tube.request(if (liked) "like/like" else "like/removelike", auth = true) { putJsonObject("target") { put("videoId", videoId) } }
        }
    }

    /** Legt eine neue private Playlist an (optional gleich mit Songs) und gibt ihre ID zurück */
    suspend fun createPlaylist(title: String, videoIds: List<String> = emptyList()): String = login.withLogin {
        tube.request("playlist/create", auth = true) {
            put("title", title)
            put("description", "")
            put("privacyStatus", "PRIVATE")
            if (videoIds.isNotEmpty()) putJsonArray("videoIds") { videoIds.forEach { add(it) } }
        }.str("playlistId") ?: throw WavelyException(Cause.OTHER, "YouTube hat keine Playlist angelegt")
    }

    suspend fun addToPlaylist(playlistId: String, videoIds: List<String>) = editPlaylist(playlistId, "das Hinzufügen") {
        videoIds.map { id ->
            action {
                put("action", "ACTION_ADD_VIDEO")
                put("addedVideoId", id)
                put("dedupeOption", "DEDUPE_OPTION_SKIP")
            }
        }
    }

    /** YouTube verlangt zum Entfernen die Kennung des Eintrags; sie steht nur in der Playlist selbst */
    suspend fun removeFromPlaylist(playlistId: String, videoId: String) = editPlaylist(playlistId, "das Entfernen") {
        val entry = playlistEntries(playlistId) { list -> list.any { it.video == videoId } }.firstOrNull { it.video == videoId } ?: throw songMissing()
        listOf(
            action {
                put("action", "ACTION_REMOVE_VIDEO")
                put("setVideoId", entry.id)
                put("removedVideoId", videoId)
            },
        )
    }

    /** Song verschieben; [videos]: angezeigte Songs vor der Änderung, [from] → [to]: alte und neue Stelle darin */
    suspend fun moveInPlaylist(playlistId: String, videos: List<String>, from: Int, to: Int) = editPlaylist(playlistId, "das Verschieben") {
        // Ganz ans Ende: dafür muss auch das Ende der Playlist geladen sein
        val entries = playlistEntries(playlistId) { to < videos.lastIndex && YtParser.moveTarget(it, videos, from, to) != null }
        val (entry, before) = YtParser.moveTarget(entries, videos, from, to) ?: throw songMissing()
        listOf(
            action {
                put("action", "ACTION_MOVE_VIDEO_BEFORE")
                put("setVideoId", entry)
                // Ohne Nachfolger kommt der Song ans Ende
                before?.let { put("movedSetVideoIdSuccessor", it) }
            },
        )
    }

    private fun songMissing() = WavelyException(Cause.OTHER, "Der Song wurde in der YouTube-Playlist nicht gefunden")

    /** Eine Änderung nach der anderen, damit die nächste schon die neue Reihenfolge vorfindet */
    private val editLock = Mutex()

    private suspend fun editPlaylist(playlistId: String, what: String, actions: suspend () -> List<JsonAction.() -> Unit>) = editLock.withLock {
        login.withLogin {
            val list = actions()
            val response = tube.request("browse/edit_playlist", auth = true) {
                put("playlistId", playlistId.removePrefix("VL"))
                putJsonArray("actions") { list.forEach { addJsonObject(it) } }
            }
            if (response.str("status") != "STATUS_SUCCEEDED") throw WavelyException(Cause.OTHER, "YouTube hat $what abgelehnt")
        }
    }

    /** Einträge in ihrer Reihenfolge; blättert weiter, bis [enough] zufrieden ist */
    private suspend fun playlistEntries(playlistId: String, enough: (List<YtParser.Entry>) -> Boolean): List<YtParser.Entry> {
        val shelf = shelf(browse("VL" + playlistId.removePrefix("VL"), auth = true))
        val entries = YtParser.entries(shelf).toMutableList()
        if (enough(entries)) return entries
        forEachMore(shelf, auth = true) { items ->
            items.forEach { entries += YtParser.entries(it) }
            !enough(entries)
        }
        return entries
    }

    // --- Hilfen --------------------------------------------------------------

    private suspend fun browse(id: String, auth: Boolean = false) = tube.request("browse", auth) { put("browseId", id) }

    /** Songliste einer Playlist- oder Albumseite (ohne die Vorschläge darunter) */
    private fun shelf(page: JsonObject): JsonElement? =
        YtParser.sections(page).firstOrNull { it.at("musicPlaylistShelfRenderer") != null || it.at("musicShelfRenderer") != null }

    private fun header(page: JsonObject): JsonElement? =
        page.at("contents", "twoColumnBrowseResultsRenderer", "tabs").find("musicResponsiveHeaderRenderer")
            ?: page.at("header").find("musicResponsiveHeaderRenderer")
            ?: page.at("header").find("musicDetailHeaderRenderer")

    /** Weitere Seiten einer Liste laden, solange [use] `true` liefert */
    private suspend fun forEachMore(shelf: JsonElement?, auth: Boolean, use: (List<JsonElement>) -> Boolean) {
        var token = shelf?.let { s -> YtParser.continuation(s.find("continuationItemRenderer") ?: s.find("continuations")) }
        var pages = 0
        while (token != null && pages++ < MAX_PAGES) {
            val current = token
            val page = tube.request("browse", auth) { put("continuation", current) }
            val items = YtParser.continuationItems(page)
            if (items.isEmpty() || !use(items)) return
            token = YtParser.continuation(items.lastOrNull().at("continuationItemRenderer") ?: page.find("continuations"))
        }
    }

    private fun songs(items: List<YtItem>) = items.filterIsInstance<YtItem.Song>().map { it.track }
    private fun collections(items: List<YtItem>) = items.filterIsInstance<YtItem.Collection>().map { it.info }
    private fun notFound(what: String) = WavelyException(Cause.UNAVAILABLE, "$what gibt es nicht (mehr)")

    /** Nebensache: Klappt sie nicht, bleibt der Bereich leer */
    private suspend fun <T> optional(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val AI_MIN_VIEWS = 10_000
        const val MAX_TRACKS = 2000
        const val MAX_PAGES = 120
        const val TRACKS = "EgWKAQIIAWoQEAMQBBAJEAoQBRAREBAQFQ%3D%3D"
        const val ALBUMS = "EgWKAQIYAWoQEAMQBBAJEAoQBRAREBAQFQ%3D%3D"
        const val ARTISTS = "EgWKAQIgAWoQEAMQBBAJEAoQBRAREBAQFQ%3D%3D"
        const val PLAYLISTS = "EgeKAQQoADgBahIQAxAEEAkQDhAKEAUQERAQEBU%3D"
        const val SAVED_ALBUMS = "4qmFsgIoEhRGRW11c2ljX2xpa2VkX2FsYnVtcxoQZ2dNR0tnUUlBQkFCb0FZQg%3D%3D"
        const val SAVED_PLAYLISTS = "4qmFsgIrEhdGRW11c2ljX2xpa2VkX3BsYXlsaXN0cxoQZ2dNR0tnUUlBQkFCb0FZQg%3D%3D"
    }
}

private typealias JsonAction = kotlinx.serialization.json.JsonObjectBuilder

private fun action(build: JsonAction.() -> Unit) = build
