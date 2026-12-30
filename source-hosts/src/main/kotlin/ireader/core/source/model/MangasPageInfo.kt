// Adapted from https://github.com/IReaderorg/IReader (source-api 1.4.0, the API IReader extensions are built
// against). Copyright IReader contributors, Apache License 2.0; files that carry the Tachiyomi notice below are
// MPL-2.0. Changed for Yorin: no Android annotations, the platform parts are the host's.



package ireader.core.source.model

data class MangasPageInfo(
    val mangas: List<MangaInfo>,
    val hasNextPage: Boolean
) {
    companion object {
        /**
         * Create empty page info
         */
        fun empty(): MangasPageInfo {
            return MangasPageInfo(emptyList(), false)
        }
        
        /**
         * Create page info with no next page
         */
        fun lastPage(mangas: List<MangaInfo>): MangasPageInfo {
            return MangasPageInfo(mangas, false)
        }
    }
    
    /**
     * Check if page is empty
     */
    fun isEmpty(): Boolean = mangas.isEmpty()
    
    /**
     * Check if page has content
     */
    fun isNotEmpty(): Boolean = mangas.isNotEmpty()
    
    /**
     * Get manga count
     */
    fun size(): Int = mangas.size
    
    /**
     * Filter mangas by predicate
     */
    fun filter(predicate: (MangaInfo) -> Boolean): MangasPageInfo {
        return copy(mangas = mangas.filter(predicate))
    }
    
    /**
     * Map mangas with transform
     */
    fun map(transform: (MangaInfo) -> MangaInfo): MangasPageInfo {
        return copy(mangas = mangas.map(transform))
    }
}
