// Derived from recloudstream/cloudstream (GPL-3.0), commit 2c2029a1a7, app/src/main/java/com/lagradost/cloudstream3/ui/library/ListSorting.kt
// Declared in ui/library/LibraryViewModel.kt upstream; the string resources do not exist here, so they are 0.
package com.lagradost.cloudstream3.ui.library

import androidx.annotation.StringRes

enum class ListSorting(@StringRes val stringRes: Int) {
    Query(0),
    RatingHigh(0),
    RatingLow(0),
    UpdatedNew(0),
    UpdatedOld(0),
    AlphabeticalA(0),
    AlphabeticalZ(0),
    ReleaseDateNew(0),
    ReleaseDateOld(0),
}
