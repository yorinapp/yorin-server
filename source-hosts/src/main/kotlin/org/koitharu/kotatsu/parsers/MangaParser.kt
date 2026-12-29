package org.koitharu.kotatsu.parsers

// Fresh declaration of the Kotatsu parser API surface (see MangaLoaderContext.kt).

import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.Response
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaListFilterCapabilities
import org.koitharu.kotatsu.parsers.model.MangaListFilterOptions
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.model.SortOrder

/** Marks a parser class; the host finds parsers in a JAR by it. */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class MangaSourceParser(
    val name: String,
    val title: String,
    val locale: String = "",
    val type: ContentType = ContentType.MANGA,
)

interface MangaParser : Interceptor {
    val source: MangaSource
    val availableSortOrders: Set<SortOrder>
    val filterCapabilities: MangaListFilterCapabilities
    val config: MangaSourceConfig
    val domain: String

    /** One page of a list: [offset] is the number of entries already shown; an empty list is the end. */
    suspend fun getList(offset: Int, order: SortOrder, filter: MangaListFilter): List<Manga>

    /** The manga with its details and chapters (oldest first). */
    suspend fun getDetails(manga: Manga): Manga
    suspend fun getPages(chapter: MangaChapter): List<MangaPage>
    suspend fun getPageUrl(page: MangaPage): String
    suspend fun getFilterOptions(): MangaListFilterOptions

    fun getRequestHeaders(): Headers

    override fun intercept(chain: Interceptor.Chain): Response = chain.proceed(chain.request())
}
