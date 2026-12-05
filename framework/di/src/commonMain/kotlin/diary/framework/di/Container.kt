package diary.framework.di

import kotlin.reflect.KClass

/** Binding key: a type plus an optional name (PLAN.md 2.5, no reflection beyond `KClass` identity). */
data class Key(val type: KClass<*>, val name: String? = null) {
    override fun toString(): String = (type.simpleName ?: "?") + (name?.let { " (named $it)" } ?: "")
}

enum class Lifetime {
    /** One instance for the container, created at [Container.start], closed in reverse order. */
    SINGLE,
    /** A new instance on every lookup. */
    FACTORY,
    /** One instance per [Scope] (e.g. per request), closed with the scope. */
    SCOPED,
}

class DiException(message: String) : Exception(message)

/** What a binding's factory can ask for. */
interface Resolver {
    fun <T : Any> get(type: KClass<T>, name: String? = null): T
}

inline fun <reified T : Any> Resolver.get(name: String? = null): T = get(T::class, name)

class Binding(val key: Key, val lifetime: Lifetime, val create: Resolver.() -> Any)

class Module internal constructor(val bindings: List<Binding>)

class ModuleBuilder {
    @PublishedApi internal val bindings = ArrayList<Binding>()

    inline fun <reified T : Any> single(name: String? = null, noinline create: Resolver.() -> T) {
        bindings += Binding(Key(T::class, name), Lifetime.SINGLE, create)
    }

    inline fun <reified T : Any> factory(name: String? = null, noinline create: Resolver.() -> T) {
        bindings += Binding(Key(T::class, name), Lifetime.FACTORY, create)
    }

    inline fun <reified T : Any> scoped(name: String? = null, noinline create: Resolver.() -> T) {
        bindings += Binding(Key(T::class, name), Lifetime.SCOPED, create)
    }
}

fun module(block: ModuleBuilder.() -> Unit): Module = Module(ModuleBuilder().apply(block).bindings.toList())

/**
 * DI container. [start] creates every singleton in dependency order and, with `validate`, also builds
 * every factory and scoped binding once in a throw-away scope, so missing bindings and cycles are
 * reported at startup with the chain that led to them. [close] closes singletons in reverse creation order.
 *
 * Thread safety: call [start] before sharing the container; afterwards singletons are read-only.
 */
class Container(modules: List<Module>) : AutoCloseable {
    private val bindings: Map<Key, Binding>
    private val singletons = HashMap<Key, Any>()
    private val creationOrder = ArrayList<Any>()
    private var started = false

    init {
        val map = LinkedHashMap<Key, Binding>()
        for (b in modules.flatMap { it.bindings }) {
            if (b.key in map) throw DiException("duplicate binding for ${b.key}")
            map[b.key] = b
        }
        bindings = map
    }

    fun start(validate: Boolean = true): Container {
        check(!started) { "already started" }
        for (b in bindings.values) if (b.lifetime == Lifetime.SINGLE) Resolution(null, emptyList()).resolve(b.key)
        started = true
        if (validate) {
            openScope().use { scope ->
                for (b in bindings.values) {
                    if (b.lifetime != Lifetime.SINGLE) Resolution(scope, emptyList()).resolve(b.key)
                }
            }
        }
        return this
    }

    fun <T : Any> get(type: KClass<T>, name: String? = null): T {
        check(started) { "Container.start() has not been called" }
        return type.cast(Resolution(null, emptyList()).resolve(Key(type, name)))
    }

    inline fun <reified T : Any> get(name: String? = null): T = get(T::class, name)

    fun openScope(): Scope = Scope()

    override fun close() {
        var first: Throwable? = null
        for (o in creationOrder.asReversed()) {
            if (o is AutoCloseable) try { o.close() } catch (e: Throwable) { if (first == null) first = e }
        }
        creationOrder.clear()
        singletons.clear()
        first?.let { throw it }
    }

    /** A unit of work (e.g. one request) owning its scoped instances. */
    inner class Scope internal constructor() : Resolver, AutoCloseable {
        internal val instances = HashMap<Key, Any>()
        internal val order = ArrayList<Any>()

        override fun <T : Any> get(type: KClass<T>, name: String?): T =
            type.cast(Resolution(this, emptyList()).resolve(Key(type, name)))

        override fun close() {
            for (o in order.asReversed()) if (o is AutoCloseable) o.close()
            order.clear(); instances.clear()
        }
    }

    /** One lookup chain; [path] detects cycles and explains failures. */
    private inner class Resolution(private val scope: Scope?, private val path: List<Key>) : Resolver {
        override fun <T : Any> get(type: KClass<T>, name: String?): T = type.cast(resolve(Key(type, name)))

        fun resolve(key: Key): Any {
            if (key in path) throw DiException("dependency cycle: " + (path.dropWhile { it != key } + key).joinToString(" -> "))
            val b = bindings[key] ?: throw DiException(
                "no binding for $key" + path.asReversed().joinToString("") { "\n  required by $it" },
            )
            val inner = Resolution(scope, path + key)
            return when (b.lifetime) {
                Lifetime.SINGLE -> singletons[key] ?: b.create(inner).also {
                    singletons[key] = it; creationOrder += it
                }
                Lifetime.FACTORY -> b.create(inner)
                Lifetime.SCOPED -> {
                    val s = scope ?: throw DiException("$key is scoped and must be resolved inside a scope" +
                        path.asReversed().joinToString("") { "\n  required by $it" })
                    s.instances[key] ?: b.create(inner).also { s.instances[key] = it; s.order += it }
                }
            }
        }
    }
}

@Suppress("UNCHECKED_CAST")
private fun <T : Any> KClass<T>.cast(v: Any): T {
    if (!isInstance(v)) throw DiException("binding for ${simpleName} produced ${v::class.simpleName}")
    return v as T
}
