// Adapted from https://github.com/IReaderorg/IReader (source-api 1.4.0, the API IReader extensions are built
// against). Copyright IReader contributors, Apache License 2.0; files that carry the Tachiyomi notice below are
// MPL-2.0. Changed for Yorin: no Android annotations, the platform parts are the host's.



package ireader.core.source

import ireader.core.source.model.DeepLink

interface DeepLinkSource : ireader.core.source.Source {

    fun handleLink(url: String): DeepLink?

    fun findMangaKey(chapterKey: String): String?
}
