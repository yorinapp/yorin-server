// Adapted from https://github.com/Kotatsu-Redo/kotatsu-parsers-redo (src/contract at df78738, the parser API v2
// that parser builds link against). Copyright (C) the Kotatsu developers. GNU General Public License v3.0.
// Changed for Yorin: public and kept at run time, so a JAR of plain parser classes names its parsers.

package org.koitharu.kotatsu.parsers

import org.koitharu.kotatsu.parsers.model.ContentType

/**
 * Annotate each [MangaParser] implementation with this annotation, used by codegen
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
public annotation class MangaSourceParser(
	/**
	 * Name of manga source. Used as an Enum value, must be UPPER_CASE and unique.
	 */
	val name: String,
	/**
	 * User-friendly title of manga source. In most case equals the website name.
	 * Avoid extra whitespaces between the words if it is not required.
	 */
	val title: String,
	/**
	 * Language code (for example "en" or "ru") or blank if parser provide manga on different languages.
	 */
	val locale: String = "",
	/**
	 * Type of content provided by parser. See [ContentType] for more info
	 */
	val type: ContentType = ContentType.MANGA,
)
