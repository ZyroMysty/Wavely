package app.wavely.android.youtube

import app.wavely.android.core.at
import app.wavely.android.core.find
import app.wavely.android.core.list
import app.wavely.android.core.model.ArtistRef
import app.wavely.android.core.model.Track
import app.wavely.android.core.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

private val WORD = Regex("[^\\p{L}\\p{N}]+")

/**
 * YouTube kennzeichnet KI-Songs nicht. Deshalb zählen „KI“, „AI“, „A.I.“, „Suno“ und „Udio“ als eigenes
 * Wort in Titel, Künstler oder Album; „KI“ und „AI“ nur großgeschrieben, damit z. B. die Sängerin „Ai“ bleibt.
 */
fun looksLikeAi(track: Track): Boolean = (listOfNotNull(track.title, track.artist, track.album) + track.artists.map { it.name }).any { text ->
    "A.I." in text || text.split(WORD).any { it == "KI" || it == "AI" || it.equals("suno", true) || it.equals("udio", true) }
}

/** Eintrag einer Liste oder Kachel */
sealed interface YtItem {
    /** [video]: Musikvideo statt der reinen Tonspur */
    data class Song(val track: Track, val video: Boolean) : YtItem
    data class Collection(val info: YtCollection) : YtItem
    data class Artist(val card: YtArtistCard) : YtItem
}

/**
 * Wandelt die Antworten von YouTube Music um. Vorbild ist der `MusicListMapper` aus
 * `native/vendor/rustypipe/src/client/response/music_item.rs`, aber nachsichtiger: Was nicht
 * erkannt wird, fehlt in der Liste, statt die ganze Seite scheitern zu lassen.
 */
object YtParser {
    /** Vorgaben der Seite, auf der die Einträge stehen */
    data class Context(
        /** Künstlerseite: Songs und Alben ohne Künstlerangabe gehören ihm */
        val artist: ArtistRef? = null,
        val album: YtCollection? = null,
        val albumArtists: List<ArtistRef> = emptyList(),
        val single: Boolean = false,
    )

    private class Run(val text: String, val browseId: String?, val pageType: String?)

    private fun runs(text: JsonElement?): List<Run> = text.list("runs").map { r ->
        val browse = r.at("navigationEndpoint", "browseEndpoint")
        Run(r.str("text").orEmpty(), browse.str("browseId"), pageType(browse))
    }

    private fun pageType(browse: JsonElement?) =
        browse.str("browseEndpointContextSupportedConfigs", "browseEndpointContextMusicConfig", "pageType")?.removePrefix("MUSIC_PAGE_TYPE_")

    fun text(value: JsonElement?): String? =
        (value.str("simpleText") ?: value.list("runs").joinToString("") { it.str("text").orEmpty() }).takeIf { it.isNotBlank() }

    /** Teile zwischen „ • “ */
    private fun split(runs: List<Run>): List<List<Run>> {
        val parts = mutableListOf(mutableListOf<Run>())
        for (r in runs) if (r.text == SEPARATOR) parts.add(mutableListOf()) else parts.last().add(r)
        return parts.filter { it.isNotEmpty() }
    }

    private fun List<Run>.joined() = joinToString("") { it.text }.trim()

    fun thumbnail(value: JsonElement?): String? {
        val thumbs = (value.find("thumbnails")).list()
        return thumbs.maxByOrNull { it.str("width")?.toIntOrNull() ?: 0 }.str("url")
    }

    /** „3:32“ oder „1:02:03“ in Sekunden */
    fun seconds(text: String?): Double? {
        val parts = text?.trim()?.split(":") ?: return null
        if (parts.size !in 2..3 || parts.any { it.isEmpty() || !it.all(Char::isDigit) }) return null
        return parts.fold(0L) { sum, p -> sum * 60 + p.toLong() }.toDouble()
    }

    private val YEAR = Regex("(19|20)\\d\\d")

    private fun isArtist(r: Run) = r.pageType == "ARTIST" || r.pageType == "USER_CHANNEL"

    /** „<A>, <B> & <C>“ → einzelne Künstler; ohne Links bleibt der Text als ein Name */
    private fun artists(part: List<Run>?): List<ArtistRef> {
        if (part.isNullOrEmpty()) return emptyList()
        if (part.none { it.browseId != null }) {
            val name = part.joined()
            return if (name.isEmpty()) emptyList() else listOf(ArtistRef(null, name))
        }
        // Verbindungswörter („, “ und „ & “) stehen als eigene Stücke dazwischen
        return part.filter { it.browseId != null || it.text.trim().let { t -> t.length > 1 && t !in JOINERS } }
            .map { ArtistRef(it.browseId?.takeIf { _ -> isArtist(it) }, it.text.trim()) }
    }

    private val JOINERS = setOf("&", ",", "und", "and", "feat.", "x")

    /** Künstler-ID aus dem Menü („Zum Künstler“), falls der Name nicht verlinkt ist */
    private fun menuArtist(item: JsonElement?): String? =
        item.list("menu", "menuRenderer", "items").firstNotNullOfOrNull { entry ->
            val browse = entry.at("menuNavigationItemRenderer", "navigationEndpoint", "browseEndpoint")
            browse.str("browseId")?.takeIf { pageType(browse) == "ARTIST" }
        }

    private fun withMenuArtist(list: List<ArtistRef>, item: JsonElement?): List<ArtistRef> {
        val first = list.firstOrNull() ?: return list
        if (first.id != null) return list
        val id = menuArtist(item) ?: return list
        return listOf(first.copy(id = id)) + list.drop(1)
    }

    private fun track(
        id: String,
        title: String,
        artists: List<ArtistRef>,
        album: String?,
        albumId: String?,
        duration: Double?,
        artwork: String?,
        video: Boolean,
    ) = YtItem.Song(
        Track(
            source = Track.YOUTUBE,
            id = id,
            title = title,
            artist = artists.joinToString(", ") { it.name }.takeIf { it.isNotEmpty() },
            artists = artists,
            album = album,
            albumId = albumId,
            duration = duration ?: 0.0,
            artworkUrl = artwork,
            url = "https://music.youtube.com/watch?v=$id",
        ),
        video,
    )

    /** Ein Element aus `contents`/`items`; `null` = kein Song, Album, Künstler oder Playlist */
    fun item(element: JsonElement, ctx: Context = Context()): YtItem? {
        element.at("musicResponsiveListItemRenderer")?.let { return listItem(it, ctx) }
        element.at("musicTwoRowItemRenderer")?.let { return tile(it, ctx) }
        element.at("playlistPanelVideoRenderer")?.let { return queueItem(it) }
        element.at("playlistPanelVideoWrapperRenderer", "primaryRenderer")?.let { return item(it, ctx) }
        return null
    }

    fun items(elements: List<JsonElement>, ctx: Context = Context()): List<YtItem> = elements.mapNotNull { item(it, ctx) }

    private fun listItem(item: JsonElement, ctx: Context): YtItem? {
        fun column(kind: String, i: Int) = item.at(kind, i).let {
            it.at("musicResponsiveListItemFlexColumnRenderer", "text") ?: it.at("musicResponsiveListItemFixedColumnRenderer", "text")
        }
        val titleText = column("flexColumns", 0)
        val title = text(titleText) ?: return null
        val columns = (1..3).map { runs(column("flexColumns", it)) }
        val browse = item.at("navigationEndpoint", "browseEndpoint")
        val artwork = thumbnail(item.at("thumbnail"))

        if (browse != null && item.str("playlistItemData", "videoId") == null) {
            return browseItem(browse, title, split(columns[0]), artwork, item, ctx)
        }

        val watch = titleText.at("runs", 0, "navigationEndpoint", "watchEndpoint")
            ?: item.at("overlay").find("playNavigationEndpoint").at("watchEndpoint")
        val id = watch.str("videoId") ?: item.str("playlistItemData", "videoId") ?: return null
        // Ausgegraute Einträge gibt es (hier) nicht mehr
        if (item.str("musicItemRendererDisplayPolicy") == "MUSIC_ITEM_RENDERER_DISPLAY_POLICY_GREY_OUT") return null
        if (item.list("badges").any { it.at("liveBadgeRenderer") != null }) return null
        val type = watch.str("watchEndpointMusicSupportedConfigs", "watchEndpointMusicConfig", "musicVideoType")
        if (type == "MUSIC_VIDEO_TYPE_PODCAST_EPISODE") return null
        val video = type != null && type != "MUSIC_VIDEO_TYPE_ATV"

        // Album immer über den Link erkennen, die Reihenfolge der Spalten wechselt je nach Seite
        val all = columns.flatMap { split(it) }
        val albumRun = columns.flatten().firstOrNull { it.pageType == "ALBUM" || it.pageType == "AUDIOBOOK" }
        val duration = seconds(text(column("fixedColumns", 0))) ?: all.firstNotNullOfOrNull { seconds(it.joined()) }
        // Künstler: der Teil mit Künstler-Links, sonst der erste Teil, der weder Typ noch Album, Länge oder Zahl ist
        val named = all.firstOrNull { part -> part.any(::isArtist) }
            ?: split(columns[0]).firstOrNull { part ->
                val text = part.joined()
                part.none { it === albumRun } && text !in TYPE_LABELS && seconds(text) == null && !COUNT.containsMatchIn(text)
            }
        var artists = withMenuArtist(artists(named), item)
        if (artists.isEmpty()) artists = ctx.albumArtists.ifEmpty { listOfNotNull(ctx.artist) }
        return track(
            id, title, artists,
            albumRun?.text ?: ctx.album?.title,
            albumRun?.browseId ?: ctx.album?.id,
            duration,
            artwork ?: ctx.album?.artworkUrl,
            video,
        )
    }

    private fun browseItem(browse: JsonElement, title: String, parts: List<List<Run>>, artwork: String?, item: JsonElement, ctx: Context): YtItem? {
        val id = browse.str("browseId") ?: return null
        return when (pageType(browse)) {
            "ARTIST", "AUDIOBOOK_ARTIST" -> YtItem.Artist(YtArtistCard(id, title, artwork))
            "ALBUM", "AUDIOBOOK" -> album(id, title, parts, artwork, ctx)
            "PLAYLIST" -> playlist(id.removePrefix("VL"), title, parts, artwork, item)
            else -> null
        }
    }

    private fun album(id: String, title: String, parts: List<List<Run>>, artwork: String?, ctx: Context): YtItem {
        val year = parts.lastOrNull()?.joined()?.takeIf { YEAR.matches(it) }
        val type = parts.firstOrNull()?.joined()?.takeIf { it in ALBUM_TYPES }
        val artist = parts.firstOrNull { p -> p.any(::isArtist) }?.joined()
            ?: parts.map { it.joined() }.firstOrNull { it != year && it != type }
            ?: ctx.artist?.name
        return YtItem.Collection(
            YtCollection(
                id = id,
                kind = "album",
                title = title,
                subtitle = listOfNotNull(artist, year).joinToString(SEPARATOR_OUT).takeIf { it.isNotEmpty() },
                artworkUrl = artwork,
                single = if (type != null) type != "Album" else ctx.single,
                year = year?.toInt(),
            ),
        )
    }

    private fun playlist(id: String, title: String, parts: List<List<Run>>, artwork: String?, item: JsonElement?): YtItem? {
        // „Zufallsmix“-Knopf, „Musik, die ich mag“ und „Folgen für später“ zeigt die Bibliothek selbst
        if (id in setOf("MLCT", LIKED_ID, "SE")) return null
        val owner = parts.firstOrNull { p -> p.any { it.browseId != null } }?.joined()
        val fromYtm = parts.any { it.joined().startsWith("YouTube") }
        // Eigene Playlists haben im Menü „Playlist löschen“ bzw. keinen fremden Kanal
        val editable = id.startsWith("PL") && owner == null && !fromYtm && item != null
        return YtItem.Collection(YtCollection(id, "playlist", title, owner ?: parts.map { it.joined() }.firstOrNull { it != "Playlist" }, artwork, editable))
    }

    private fun tile(item: JsonElement, ctx: Context): YtItem? {
        val title = text(item.at("title")) ?: return null
        val artwork = thumbnail(item.at("thumbnailRenderer"))
        val parts = split(runs(item.at("subtitle")))
        item.at("navigationEndpoint", "browseEndpoint")?.let { return browseItem(it, title, parts, artwork, item, ctx) }
        val watch = item.at("navigationEndpoint", "watchEndpoint") ?: return null
        val id = watch.str("videoId") ?: return null
        val named = parts.firstOrNull { p -> p.any(::isArtist) } ?: parts.firstOrNull { it.joined() !in TYPE_LABELS }
        return track(id, title, artists(named).ifEmpty { listOfNotNull(ctx.artist) }, null, null, null, artwork, video = true)
    }

    /** Eintrag aus der Warteschlange von „next“ (Radio) */
    private fun queueItem(item: JsonElement): YtItem? {
        val id = item.str("videoId") ?: return null
        val title = text(item.at("title")) ?: return null
        val runs = runs(item.at("longBylineText"))
        val parts = split(runs)
        val album = runs.firstOrNull { it.pageType == "ALBUM" }
        val type = item.str("navigationEndpoint", "watchEndpoint", "watchEndpointMusicSupportedConfigs", "watchEndpointMusicConfig", "musicVideoType")
        return track(
            id, title,
            withMenuArtist(artists(parts.firstOrNull { p -> p.any(::isArtist) } ?: parts.firstOrNull()), item),
            album?.text, album?.browseId,
            seconds(text(item.at("lengthText"))),
            thumbnail(item.at("thumbnail")),
            video = type != null && type != "MUSIC_VIDEO_TYPE_ATV",
        )
    }

    /** Alle Abschnitte einer Seite (`sectionListRenderer`), egal ob ein- oder zweispaltig */
    fun sections(page: JsonElement?): List<JsonElement> {
        val contents = page.at("contents")
        return contents.at("twoColumnBrowseResultsRenderer", "secondaryContents", "sectionListRenderer").list("contents").ifEmpty {
            (contents.at("singleColumnBrowseResultsRenderer") ?: contents.at("tabbedSearchResultsRenderer") ?: contents)
                .at("tabs", 0, "tabRenderer", "content", "sectionListRenderer").list("contents")
        }
    }

    /** Einträge eines Abschnitts (Liste, Karussell oder Raster) */
    fun sectionItems(section: JsonElement): List<JsonElement> = (section as? JsonObject)?.values.orEmpty().firstNotNullOfOrNull { s ->
        s.list("contents").ifEmpty { s.list("items") }.ifEmpty { null }
    }.orEmpty()

    fun continuation(value: JsonElement?): String? =
        value.find("continuationCommand").str("token") ?: value.find("nextContinuationData").str("continuation")

    /** Einträge einer Folgeseite */
    fun continuationItems(page: JsonElement?): List<JsonElement> {
        val added = page.list("onResponseReceivedActions").flatMap { it.list("appendContinuationItemsAction", "continuationItems") }
        if (added.isNotEmpty()) return added
        val contents = (page.at("continuationContents") as? JsonObject)?.values?.firstOrNull() ?: return emptyList()
        val direct = contents.list("contents").ifEmpty { contents.list("items") }
        // „sectionListContinuation“ enthält wieder ganze Abschnitte
        return if (direct.any { it.at("gridRenderer") != null || it.at("musicShelfRenderer") != null }) direct.flatMap(::sectionItems) else direct
    }

    /** YouTube nennt in jeder Antwort, ob die Anfrage angemeldet war („logged_in“: 0 oder 1) */
    fun signedOut(response: JsonElement?): Boolean =
        response.list("responseContext", "serviceTrackingParams").flatMap { it.list("params") }
            .any { it.str("key") == "logged_in" && it.str("value") == "0" }

    /** Eintrag einer Playlist; [id] ist die Kennung des Eintrags (zum Entfernen und Verschieben nötig) */
    data class Entry(val video: String, val id: String)

    fun entries(value: JsonElement?): List<Entry> = when (value) {
        is JsonObject -> {
            val data = value.at("playlistItemData")
            val video = data.str("videoId")
            val id = data.str("playlistSetVideoId")
            listOfNotNull(if (video != null && id != null) Entry(video, id) else null) + value.values.flatMap(::entries)
        }
        is JsonArray -> value.flatMap(::entries)
        else -> emptyList()
    }

    /**
     * Kennung des Songs [from] und die des Eintrags, vor den er soll (`null`: ans Ende). [videos] sind die
     * angezeigten Songs vor der Änderung. Gesucht wird über die Videos statt über die Stelle: Nicht
     * verfügbare Einträge zeigt Wavely nicht an.
     */
    fun moveTarget(entries: List<Entry>, videos: List<String>, from: Int, to: Int): Pair<String, String?>? {
        // Steht ein Video mehrmals drin, zählt das wievielte es ist
        fun position(at: Int): Int? {
            val nth = videos.take(at).count { it == videos[at] }
            return entries.indices.filter { entries[it].video == videos[at] }.getOrNull(nth)
        }
        val moved = entries[position(from) ?: return null].id
        val next = if (to < videos.lastIndex) {
            entries[position(if (to < from) to else to + 1) ?: return null]
        } else {
            // Hinter den letzten angezeigten Song, vor nicht angezeigte Einträge
            entries.drop((position(videos.lastIndex) ?: return null) + 1).firstOrNull { it.id != moved }
        }
        return moved to next?.id
    }

    private const val SEPARATOR = " • "
    private const val SEPARATOR_OUT = " · "
    private val TYPE_LABELS = setOf("Song", "Titel", "Video", "Musikvideo", "Folge", "Episode")
    private val ALBUM_TYPES = setOf("Album", "Single", "EP", "Hörbuch", "Audiobook")
    /** „12 Mio. Aufrufe“, „235M views“ */
    private val COUNT = Regex("\\d.*(Aufruf|Wiedergabe|view|play)", RegexOption.IGNORE_CASE)
}
