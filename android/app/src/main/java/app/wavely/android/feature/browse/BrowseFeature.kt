package app.wavely.android.feature.browse

import app.wavely.android.core.Feature
import app.wavely.android.core.Screen

/** Seiten zu Künstlern, Alben und Playlists von YouTube Music */
object BrowseFeature : Feature {
    override val screens = listOf(
        Screen("artist/{id}") { graph, nav, args -> ArtistScreen(graph, nav, args("id")) },
        Screen("album/{id}") { graph, nav, args -> CollectionScreen(graph, nav, "album", args("id")) },
        Screen("playlist/{id}") { graph, nav, args -> CollectionScreen(graph, nav, "playlist", args("id")) },
    )
}
