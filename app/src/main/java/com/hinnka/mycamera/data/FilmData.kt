package com.hinnka.mycamera.data

import com.hinnka.mycamera.model.Film

/**
 * Film library data source.
 *
 * The bundled film library (assets/films.json) was removed; the library is now
 * empty. Kept as an object so UI consumers (FilmLibraryScreen) keep compiling
 * until the film library UI is reworked.
 */
object FilmData {
    private var _films: List<Film> = emptyList()
    val films: List<Film> get() = _films

    suspend fun init(@Suppress("UNUSED_PARAMETER") context: android.content.Context) {
        // No bundled film library anymore.
    }

    fun getFilmById(id: String): Film? = _films.find { it.id == id }
}
