package dev.shibasis.reaktor.core.framework

import dev.shibasis.reaktor.core.structs.ConcurrentHashMap
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

interface DependencyModule : AutoCloseable {
    fun createId(): Int
    fun <T> storeDependency(id: Int, dependency: T)
    fun <T> storeLazyDependency(id: Int, factory: () -> T?) = storeDependency(id, factory())
    fun <T> fetchDependency(id: Int): T?
}

private class LazySlot<T>(private val factory: () -> T?) {
    private val lock = SynchronizedObject()
    private var resolved = false
    private var value: T? = null

    fun resolve(): T? = synchronized(lock) {
        if (!resolved) {
            value = factory()
            resolved = true
        }
        value
    }
}

/** One host's slots. Closing the host drops registered values and factories without running them. */
open class DependencyScope : DependencyModule {
    private val moduleIdx = AtomicInt(0)
    private var moduleMap = ConcurrentHashMap<Int, Any>()
    private val slotLock = SynchronizedObject()
    private var capturingSlot = false
    private var capturedSlotId = -1

    override fun createId() = moduleIdx.getAndIncrement()

    override fun <T> storeDependency(id: Int, dependency: T) {
        synchronized(slotLock) {
            when {
                capturingSlot -> {
                    check(capturedSlotId < 0) { "Slot setter touched more than one Feature slot." }
                    capturedSlotId = id
                }

                dependency == null -> moduleMap.remove(id)
                else -> moduleMap[id] = dependency as Any
            }
        }
    }

    override fun <T> storeLazyDependency(id: Int, factory: () -> T?) {
        synchronized(slotLock) {
            moduleMap[id] = LazySlot(factory)
        }
    }

    protected fun <T> registerSlot(setter: () -> Unit, factory: () -> T?) {
        synchronized(slotLock) {
            capturedSlotId = -1
            capturingSlot = true
            try {
                setter()
            } finally {
                capturingSlot = false
            }
            val id = capturedSlotId
            check(id >= 0) { "Slot setter is not backed by a Feature slot." }
            moduleMap[id] = LazySlot(factory)
        }
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T> fetchDependency(id: Int): T? {
        val entry = synchronized(slotLock) { moduleMap[id] } ?: return null
        if (entry is LazySlot<*>) {
            val materialized = entry.resolve()
            synchronized(slotLock) {
                if (moduleMap[id] === entry) {
                    if (materialized == null) {
                        moduleMap.remove(id)
                    } else {
                        moduleMap[id] = materialized
                    }
                }
            }
            return materialized?.let {
                it as? T ?: throw ClassCastException("The module is not of the expected type.")
            }
        }
        return entry as? T ?: throw ClassCastException("The module is not of the expected type.")
    }

    override fun close() {
        synchronized(slotLock) {
            moduleMap = ConcurrentHashMap()
        }
    }
}

/** Compatibility receiver for existing platform slots. New hosts can supply their own [DependencyScope]. */
object Feature : DependencyScope() {
    fun <T> registerLazy(slot: Feature.(T?) -> Unit, factory: () -> T?) =
        registerSlot({ slot(null) }, factory)
}

class CreateSlot<T>(
    private val dependencyModule: DependencyModule = Feature,
) : ReadWriteProperty<Any, T?> {
    val id = dependencyModule.createId()
    override fun getValue(thisRef: Any, property: KProperty<*>) =
        dependencyModule.fetchDependency<T>(id)
    override fun setValue(thisRef: Any, property: KProperty<*>, value: T?) =
        dependencyModule.storeDependency(id, value)
}
