package dk.rpix.noter.core

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Skift af samling fra listen (SPEC afsnit 5). Lageret rummer én samling ad gangen, så den
 * nuværende samling synkroniseres først, og lageret tømmes kun, hvis intet venter på at blive
 * sendt. Lokale ændringer følger derfor aldrig med over i en anden samling.
 * Blokerende; kalderen sørger for, at der ikke kører en anden sync samtidig.
 */
object CollectionSwitch {
    /**
     * Synkronisér den nuværende samling ([current]) og tøm lageret til en ny.
     * Kaster de samme fejl som [Syncer.sync] (fx [NetworkError], [AuthError]), og så er intet tømt.
     * Returnerer false uden at tømme, hvis der alligevel er ventende ændringer bagefter
     * (gemt, mens synkroniseringen kørte). [afterSync] er kun til tests.
     */
    fun leave(
        store: NoteStore,
        current: DavApi,
        conflictLabel: String = "(konflikt)",
        afterSync: () -> Unit = {},
    ): Boolean {
        Syncer(store, current, conflictLabel).sync()
        afterSync()
        if (store.pending().isNotEmpty()) return false
        store.resetForNewCollection()
        return true
    }

    /** Vælgeren på listen: [items] i rækkefølge, [current] er den, adressen peger på. */
    data class Menu(val items: List<CollectionInfo>, val current: CollectionInfo?) {
        /** Titlen i topbjælken; null = ingen adresse (appen er ikke sat op). */
        val title get() = current?.name
    }

    /** Afkodet sti med / til sidst, som [DavClient.collectionPath]; null = ikke en http(s)-adresse. */
    fun pathOf(url: String): String? =
        url.trim().toHttpUrlOrNull()?.let { Hrefs.withSlash(Hrefs.normalize(it.encodedPath)) }

    /**
     * [found] er samlingerne fra seneste [DavClient.discover]. Findes den nuværende samling ikke
     * blandt dem (endnu ikke søgt, eller en adresse discover ikke finder), vises den først med det
     * sidste stisegment som navn.
     */
    fun menu(found: List<CollectionInfo>, url: String): Menu {
        val path = pathOf(url) ?: return Menu(found, null)
        val current = found.firstOrNull { it.path == path }
        if (current != null) return Menu(found, current)
        val name = path.split("/").lastOrNull { it.isNotEmpty() } ?: path
        val extra = CollectionInfo(path, name, listOf("VJOURNAL"))
        return Menu(listOf(extra) + found, extra)
    }
}
