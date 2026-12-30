// Adapted from https://github.com/Kotatsu-Redo/kotatsu-parsers-redo (src/contract at df78738, the parser API v2
// that parser builds link against). Copyright (C) the Kotatsu developers. GNU General Public License v3.0.

package org.koitharu.kotatsu.parsers

/**
 * This marker distinguishes the internal API and is used to opt-in for that feature when parsers developing.
 *
 * Any usage of a declaration annotated with `@InternalParsersApi` must be accepted either by
 * annotating that usage with the [OptIn] annotation, e.g. `@OptIn(InternalParsersApi::class)`,
 * or by using the compiler argument `-opt-in=org.koitharu.kotatsu.parsers.InternalParsersApi`.
 */
@Retention(AnnotationRetention.BINARY)
@SinceKotlin("1.3")
@RequiresOptIn
@MustBeDocumented
public annotation class InternalParsersApi
