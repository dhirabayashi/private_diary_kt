package diary.framework.di

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ContainerTest {
    class Repo(val log: MutableList<String>) : AutoCloseable { override fun close() { log += "repo" } }
    class Service(val repo: Repo, val log: MutableList<String>) : AutoCloseable { override fun close() { log += "service" } }
    class Handler(val service: Service)
    class RequestCtx(val id: Int)
    class A(val b: B)
    class B(val a: A)
    interface Port
    class PortImpl : Port

    @Test
    fun resolvesInDependencyOrderAndClosesInReverse() {
        val log = mutableListOf<String>()
        val c = Container(listOf(module {
            single { Handler(get()) }
            single { Service(get(), get("log")) }
            single { Repo(get("log")) }
            single<MutableList<String>>("log") { log }
            single<Port> { PortImpl() }
        })).start()
        assertSame(c.get<Service>(), c.get<Handler>().service)
        assertTrue(c.get<Port>() is PortImpl)
        c.close()
        assertEquals(listOf("service", "repo"), log)
    }

    @Test
    fun factoryAndScoped() {
        var n = 0
        val c = Container(listOf(module {
            factory { RequestCtx(++n) }
        })).start(validate = false)
        assertNotSame(c.get<RequestCtx>(), c.get<RequestCtx>())

        var m = 0
        val d = Container(listOf(module { scoped { RequestCtx(++m) } })).start()
        val s1 = d.openScope()
        assertSame(s1.get(RequestCtx::class), s1.get(RequestCtx::class))
        assertNotSame(s1.get(RequestCtx::class), d.openScope().get(RequestCtx::class))
        assertFailsWith<DiException> { d.get<RequestCtx>() }
    }

    @Test
    fun missingBindingShowsChain() {
        val e = assertFailsWith<DiException> {
            Container(listOf(module { single { Handler(get()) }; single { Service(get(), mutableListOf()) } })).start()
        }
        assertEquals("no binding for Repo\n  required by Service\n  required by Handler", e.message)
    }

    @Test
    fun cycleIsReported() {
        val e = assertFailsWith<DiException> {
            Container(listOf(module { single { A(get()) }; single { B(get()) } })).start()
        }
        assertEquals("dependency cycle: A -> B -> A", e.message)
    }

    @Test
    fun validationCoversFactories() {
        assertFailsWith<DiException> { Container(listOf(module { factory { Handler(get()) } })).start() }
    }

    @Test
    fun duplicateBinding() {
        assertFailsWith<DiException> { Container(listOf(module { single { PortImpl() } }, module { single { PortImpl() } })) }
    }
}
