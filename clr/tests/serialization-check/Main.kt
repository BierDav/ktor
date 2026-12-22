import kotlinx.serialization.*
import kotlinx.serialization.builtins.*
import kotlinx.serialization.json.*
import kotlinx.serialization.modules.*
import kotlin.reflect.typeOf
import kotlin.time.Instant

// A navigation-key hierarchy: an open interface from elsewhere, a sealed interface of routes below it.
interface NavKey

@Serializable
sealed interface Route : NavKey {
    @Serializable data object Home : Route
    @Serializable data object Search : Route
    @Serializable data class Detail(val id: String) : Route
}

@Serializable
data class Page<T>(val items: List<T>, val next: String? = null)

@Serializable
data class Title(val id: Long, val name: String, val watched: Boolean = false, val rating: Double? = null)

@Serializable
enum class Kind { @SerialName("tv") TV, @SerialName("phone") PHONE }

@Serializable
data class Device(val kind: Kind, val seen: Instant, val counts: Map<String, Int> = emptyMap())

@Serializable
data class SocketEvent(val event: String, val data: JsonElement? = null)

private var failures = 0

private fun check(name: String, block: () -> Any?) {
    val result = runCatching(block)
    val ok = result.getOrNull() == true
    println("${if (ok) "PASS" else "FAIL"} $name" + if (ok) "" else ": ${result.exceptionOrNull()?.stackTraceToString() ?: result.getOrNull()}")
    if (!ok) failures++
}

private fun same(actual: Any?, expected: Any?): Any = if (actual == expected) true else "expected <$expected> but was <$actual>"

@OptIn(InternalSerializationApi::class)
fun main() {
    val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    // Generic serializers.
    val page = Page(listOf(Title(1, "A", true, 4.0), Title(2, "B")), "p2")
    val pageText = """{"items":[{"id":1,"name":"A","watched":true,"rating":4.0},{"id":2,"name":"B"}],"next":"p2"}"""
    check("generic explicit encode") { same(json.encodeToString(Page.serializer(Title.serializer()), page), pageText) }
    check("generic explicit decode") { same(json.decodeFromString(Page.serializer(Title.serializer()), pageText), page) }
    check("generic reified encode") { same(json.encodeToString(page), pageText) }
    check("generic reified decode") { same(json.decodeFromString<Page<Title>>(pageText), page) }
    check("nested generic reified") { same(json.decodeFromString<Page<Page<Int>>>("""{"items":[{"items":[1,2]}]}"""), Page(listOf(Page(listOf(1, 2))))) }
    check("reified list and map") { same(json.decodeFromString<Map<String, List<Title?>>>("""{"a":[null,{"id":3,"name":"C"}]}"""), mapOf("a" to listOf(null, Title(3, "C")))) }
    // What ktor's converter does: a serializer from a KType known only at run time.
    check("serializer from KType") { same(json.decodeFromString(json.serializersModule.serializer(typeOf<Page<Title>>()), pageText), page) }
    check("serializer from KClass") { same(json.decodeFromString(Title::class.serializer(), """{"id":2,"name":"B"}"""), Title(2, "B")) }

    // Sealed and open polymorphism.
    val routes: List<Route> = listOf(Route.Home, Route.Detail("7"))
    check("sealed round trip") { same(json.decodeFromString<List<Route>>(json.encodeToString(routes)), routes) }
    check("sealed object identity") { json.decodeFromString<Route>(json.encodeToString<Route>(Route.Home)) === Route.Home }
    val module = SerializersModule {
        polymorphic(NavKey::class) {
            subclass(Route.Home::class, Route.Home.serializer())
            subclass(Route.Search::class, Route.Search.serializer())
            subclass(Route.Detail::class, Route.Detail.serializer())
        }
    }
    val navJson = Json { serializersModule = module }
    val stack: List<NavKey> = listOf(Route.Home, Route.Detail("7"), Route.Search)
    val stackSerializer = ListSerializer(PolymorphicSerializer(NavKey::class))
    check("open polymorphic text") {
        same(navJson.encodeToString(stackSerializer, stack), """[{"type":"Route.Home"},{"type":"Route.Detail","id":"7"},{"type":"Route.Search"}]""")
    }
    check("open polymorphic round trip") { same(navJson.decodeFromString(stackSerializer, navJson.encodeToString(stackSerializer, stack)), stack) }
    check("open polymorphic reified") { same(navJson.decodeFromString<List<NavKey>>(navJson.encodeToString(stack)), stack) }
    check("unregistered subclass is an error") {
        runCatching { Json.encodeToString(stackSerializer, stack) }.exceptionOrNull() is SerializationException
    }

    // JsonElement.
    check("JsonElement field") {
        val event = json.decodeFromString(SocketEvent.serializer(), """{"event":"devices","data":{"on":true,"n":2,"x":null,"l":[1.5]}}""")
        same(event.data?.toString(), """{"on":true,"n":2,"x":null,"l":[1.5]}""")
    }
    check("buildJsonObject") {
        same(buildJsonObject { put("b", true); put("d", 4.0); put("i", 3); putJsonObject("o") { put("s", "x\"y") }; put("z", JsonNull) }.toString(),
            """{"b":true,"d":4.0,"i":3,"o":{"s":"x\"y"},"z":null}""")
    }
    check("tree access") {
        val tree = Json.parseToJsonElement(pageText).jsonObject
        same(tree["items"]!!.jsonArray[0].jsonObject["watched"]!!.jsonPrimitive.boolean, true)
    }
    check("tree to object") { same(json.decodeFromJsonElement<Page<Title>>(json.encodeToJsonElement(page)), page) }

    // Enums, kotlin.time.Instant, errors.
    val device = Device(Kind.TV, Instant.parse("2026-12-22T10:00:00Z"), mapOf("a" to 1))
    check("enum and Instant") { same(json.encodeToString(device), """{"kind":"tv","seen":"2026-12-22T10:00:00Z","counts":{"a":1}}""") }
    check("enum and Instant round trip") { same(json.decodeFromString<Device>(json.encodeToString(device)), device) }
    check("missing field") { runCatching { json.decodeFromString<Title>("""{"id":1}""") }.exceptionOrNull() is SerializationException }
    check("malformed input") { runCatching { json.decodeFromString<Title>("""{"id":""") }.exceptionOrNull() is SerializationException }

    println(if (failures == 0) "ALL PASSED" else "$failures FAILED")
    if (failures != 0) System.Environment.Exit(1)
}
