// Derived from recloudstream/cloudstream (GPL-3.0), commit 2c2029a1a7, app/src/main/java/com/lagradost/cloudstream3/utils/Event.kt
// Yorin adds removeObserversOf, so an unloaded extension's observers do not keep its classes.
package com.lagradost.cloudstream3.utils

class Event<T> {
    private val observers = mutableSetOf<(T) -> Unit>()

    val size: Int get() = observers.size

    operator fun plusAssign(observer: (T) -> Unit) {
        synchronized(observers) {
            observers.add(observer)
        }
    }

    operator fun minusAssign(observer: (T) -> Unit) {
        synchronized(observers) {
            observers.remove(observer)
        }
    }

    operator fun invoke(value: T) {
        synchronized(observers) {
            for (observer in observers)
                observer(value)
        }
    }

    /** Removes the observers whose class [loader] defined (an extension being unloaded). */
    fun removeObserversOf(loader: ClassLoader) {
        synchronized(observers) { observers.removeAll { it.javaClass.classLoader === loader } }
    }
}

class EmptyEvent {
    private val observers = mutableSetOf<Runnable>()

    val size: Int get() = observers.size

    operator fun plusAssign(observer: Runnable) {
        synchronized(observers) {
            observers.add(observer)
        }
    }

    operator fun minusAssign(observer: Runnable) {
        synchronized(observers) {
            observers.remove(observer)
        }
    }

    operator fun invoke() {
        synchronized(observers) {
            for (observer in observers)
                observer.run()
        }
    }

    /** Removes the observers whose class [loader] defined (an extension being unloaded). */
    fun removeObserversOf(loader: ClassLoader) {
        synchronized(observers) { observers.removeAll { it.javaClass.classLoader === loader } }
    }
}
