// Adapted from https://github.com/Kotatsu-Redo/kotatsu-parsers-redo (src/contract at df78738, the parser API v2
// that parser builds link against). Copyright (C) the Kotatsu developers. GNU General Public License v3.0.

package org.koitharu.kotatsu.parsers.model

import org.koitharu.kotatsu.parsers.MangaParser

public data class MangaPage(
	/**
	 * Unique identifier for page
	 */
	@JvmField public val id: Long,
	/**
	 * Relative url to page (**without** a domain) or any other uri.
	 * Used principally in parsers.
	 * May contain link to image or html page.
	 * @see MangaParser.getPageUrl
	 */
	@JvmField public val url: String,
	/**
	 * Absolute url of the small page image if exists, null otherwise
	 */
	@JvmField public val preview: String?,
	@JvmField public val source: MangaSource,
)
