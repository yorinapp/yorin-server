// Adapted from https://github.com/Kotatsu-Redo/kotatsu-parsers-redo (src/contract at df78738, the parser API v2
// that parser builds link against). Copyright (C) the Kotatsu developers. GNU General Public License v3.0.

package org.koitharu.kotatsu.parsers.model

import org.koitharu.kotatsu.parsers.MangaParser

public data class MangaTag(
	/**
	 * User-readable tag title, should be in Title case
	 */
	@JvmField public val title: String,
	/**
	 * Identifier of a tag, must be unique among the source.
	 * @see MangaParser.getList
	 */
	@JvmField public val key: String,
	@JvmField public val source: MangaSource,
)
