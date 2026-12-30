// Adapted from https://github.com/Kotatsu-Redo/kotatsu-parsers-redo (src/contract at df78738, the parser API v2
// that parser builds link against). Copyright (C) the Kotatsu developers. GNU General Public License v3.0.

package org.koitharu.kotatsu.parsers.model

public enum class SortOrder {
	UPDATED,
	UPDATED_ASC,
	POPULARITY,
	POPULARITY_ASC,
	RATING,
	RATING_ASC,
	NEWEST,
	NEWEST_ASC,
	ALPHABETICAL,
	ALPHABETICAL_DESC,
	ADDED,
	ADDED_ASC,
	RELEVANCE,
	POPULARITY_HOUR,
	POPULARITY_TODAY,
	POPULARITY_WEEK,
	POPULARITY_MONTH,
	POPULARITY_YEAR,
}
