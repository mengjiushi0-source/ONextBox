package com.mi.onextbox.lsp

import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * Weak cache keyed by object identity.
 *
 * The blur/colour config objects are pooled and reused by SystemUI, and some of them override
 * `equals`; a plain [WeakHashMap] would therefore mix up entries. Keys are held weakly so a
 * released view can still be collected.
 */
internal class FluidCloudWeakIdentityCache<V : Any> {

    private class IdKey(key: Any) {
        private val ref = WeakReference(key)
        private val hash = System.identityHashCode(key)

        val value: Any? get() = ref.get()

        override fun hashCode(): Int = hash

        override fun equals(other: Any?): Boolean {
            if (other !is IdKey) return false
            val mine = ref.get() ?: return false
            return mine === other.value
        }
    }

    private val map = WeakHashMap<IdKey, V>()

    operator fun get(key: Any?): V? {
        if (key == null) return null
        return synchronized(map) { map[IdKey(key)] }
    }

    fun put(key: Any?, value: V) {
        if (key == null) return
        synchronized(map) { map[IdKey(key)] = value }
    }

    fun remove(key: Any?) {
        if (key == null) return
        synchronized(map) { map.remove(IdKey(key)) }
    }

    fun clear() {
        synchronized(map) { map.clear() }
    }

    val size: Int get() = synchronized(map) { map.size }
}
