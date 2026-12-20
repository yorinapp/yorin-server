// Derived from recloudstream/cloudstream (GPL-3.0), commit 2c2029a1a7, app/src/main/java/com/lagradost/cloudstream3/MainActivity.kt
// Only the events extensions subscribe to; Yorin has no main activity. The loaders fire afterPluginsLoadedEvent
// after a plugin loads.
package com.lagradost.cloudstream3

import com.lagradost.cloudstream3.utils.Event

class MainActivity {
    companion object {
        /**
         * Fires after plugins have loaded; the Boolean is "force reloading", used for plugin development.
         */
        val afterPluginsLoadedEvent = Event<Boolean>()
        val mainPluginsLoadedEvent = Event<Boolean>()
        val afterRepositoryLoadedEvent = Event<Boolean>()
    }
}
