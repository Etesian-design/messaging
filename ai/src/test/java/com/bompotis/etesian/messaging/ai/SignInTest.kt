package com.bompotis.etesian.messaging.ai

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.util.Base64

/** The sign-ins against a fake OpenAI and OpenRouter: never the real ones. */
class SignInTest {
    private lateinit var server: HttpServer
    private val bodies = java.util.Collections.synchronizedList(ArrayList<String>())
    private val base get() = "http://127.0.0.1:${server.address.port}"
    private val oldAuth = ChatGpt.auth; private val oldSite = OpenRouter.site

    @Before fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0); server.executor = java.util.concurrent.Executors.newCachedThreadPool(); server.start()
        ChatGpt.auth = base; OpenRouter.site = base; ChatGpt.keep = null
    }
    @After fun stop() { server.stop(0); ChatGpt.auth = oldAuth; OpenRouter.site = oldSite; ChatGpt.keep = null }

    private fun route(path: String, answer: (HttpExchange, String) -> Pair<Int, String>) = server.createContext(path) { x ->
        val b = x.requestBody.readBytes().toString(Charsets.UTF_8); bodies += b
        val (code, out) = answer(x, b); val bytes = out.toByteArray()
        x.sendResponseHeaders(code, bytes.size.toLong()); x.responseBody.write(bytes); x.close()
    }
    private fun query(url: String) = Loopback.query(url.substringAfter('?'))
    private fun jwt(o: JSONObject) = "h." + Base64.getUrlEncoder().withoutPadding().encodeToString(o.toString().toByteArray()) + ".s"
    private fun claims(nonce: String, client: String = "app_1") = JSONObject().put("iss", ChatGpt.ISSUER).put("aud", JSONArray().put(client)).put("nonce", nonce)
        .put("exp", System.currentTimeMillis() / 1000 + 600).put("sub", "u1").put("email", "a@example.org")
    private fun fails(f: () -> Unit): AiException { try { f() } catch (e: AiException) { return e }; throw AssertionError("nothing failed") }

    @Test fun challengeIsThatOfTheStandard() =
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", SignIn.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))

    @Test fun theBrowserComesBackOnceAndStrangersAreIgnored() {
        val door = Loopback(listOf(0), "/cb"); var got: Map<String, String>? = null
        val t = Thread { got = door.take(10_000, { it["state"] == "s" }, "Done <b>", "Back", "intent://x") }.apply { start() }
        fun ask(p: String) = (URL("http://127.0.0.1:${door.port}$p").openConnection() as HttpURLConnection).let { c -> c.responseCode to (if (c.responseCode == 200) c.inputStream.reader().readText() else "") }
        assertEquals(404, ask("/favicon.ico").first)
        assertEquals(404, ask("/cb?state=other&code=evil").first)
        val (code, page) = ask("/cb?state=s&code=a%2Fb")
        assertEquals(200, code); assertTrue(page.contains("Done &lt;b>")); assertFalse(page.contains("a/b"))
        t.join(5_000)
        assertEquals("a/b", got!!["code"])
        assertThrows(java.io.IOException::class.java) { ask("/cb?state=s&code=again") }
    }

    @Test fun closingEndsTheWait() {
        val door = Loopback(listOf(0), "/cb"); var got: Map<String, String>? = mapOf("x" to "y")
        val t = Thread { got = door.take(60_000, { true }, "", "", "") }.apply { start() }
        Thread.sleep(50); door.close(); t.join(5_000)
        assertFalse(t.isAlive); assertNull(got)
    }

    @Test fun openRouterGivesAKey() {
        val f = OpenRouter.Flow(); val q = query(f.url(4711))
        assertEquals("http://127.0.0.1:4711${f.path}", q["callback_url"]); assertEquals("S256", q["code_challenge_method"])
        route("/api/v1/auth/keys") { _, b -> JSONObject(b).let { o -> if (o.getString("code") == "c" && SignIn.challenge(o.getString("code_verifier")) == q["code_challenge"]) 200 to "{\"key\":\"sk-or-1\"}" else 403 to "{}" } }
        assertEquals("sk-or-1", f.finish(mapOf("code" to "c")))
        fails { f.finish(mapOf("code" to "wrong")) }
        assertFalse(f.mine(emptyMap()))
    }

    @Test fun chatGptFirstSignInRegistersThisCopy() {
        val f = ChatGpt.Flow("urn:uuid:1", "", "Messaging"); val q = query(f.url(1455))
        assertEquals("dynamic_agent_client", q["client_id"]); assertEquals("Messaging", q["agent_name_hint"]); assertEquals("urn:uuid:1", q["ext_agent_host_id"])
        assertEquals("http://127.0.0.1:1455/auth/callback", q["redirect_uri"]); assertEquals(listOf(1455), f.ports)
        route("/oauth/token") { _, b ->
            val p = Loopback.query(b)
            assertEquals("app_1", p["client_id"]); assertEquals(q["code_challenge"], SignIn.challenge(p["code_verifier"]!!)); assertEquals(q["redirect_uri"], p["redirect_uri"])
            200 to JSONObject().put("access_token", "at").put("refresh_token", "rt").put("expires_in", 3600).put("scope", q["scope"]).put("id_token", jwt(claims(q["nonce"]!!))).toString()
        }
        assertFalse(f.mine(mapOf("state" to "x", "code" to "c"))); assertTrue(f.mine(mapOf("state" to q["state"]!!)))
        val s = ChatGpt.Session.of(f.finish(mapOf("state" to q["state"]!!, "code" to "c", "client_id" to "app_1")))!!
        assertEquals("at", s.access); assertEquals("rt", s.refresh); assertEquals("app_1", s.client); assertEquals("a@example.org", s.email)
        assertFalse(s.toString().contains("rt"))
    }

    @Test fun chatGptRefusesAnAnswerForAnotherSignInOrWithoutThePlan() {
        val f = ChatGpt.Flow("urn:uuid:1", "app_1", "Messaging"); val q = query(f.url(5000))
        assertEquals("app_1", q["client_id"]); assertNull(q["agent_name_hint"])
        var who = claims("other"); var scope = q["scope"]!!
        route("/oauth/token") { _, _ -> 200 to JSONObject().put("access_token", "at").put("refresh_token", "rt").put("scope", scope).put("id_token", jwt(who)).toString() }
        fun go() = f.finish(mapOf("state" to q["state"]!!, "code" to "c"))
        fails { go() }
        who = claims(q["nonce"]!!, "somebody"); fails { go() }
        who = claims(q["nonce"]!!); go()
        scope = "openid"; assertTrue(fails { go() }.message!!.contains("Plus or Pro"))
        assertTrue(fails { f.finish(mapOf("error" to "access_denied")) }.message!!.contains("did not allow"))
    }

    private fun kept(s: ChatGpt.Session) = object : ChatGpt.Keep { @Volatile var now = s.json()
        override fun get(service: String) = now
        override fun put(service: String, session: String) { now = session } }.also { ChatGpt.keep = it }
    private fun service() = Backend("b", Providers.CHATGPT, "ChatGPT", "$base/v1", "m", key = "stale")

    @Test fun anOldTokenIsChangedOnceHoweverManyAskAtOnce() {
        val n = java.util.concurrent.atomic.AtomicInteger()
        val k = kept(ChatGpt.Session("app_1", "old", "rt1", 0, email = "e"))
        route("/oauth/token") { _, b -> n.incrementAndGet(); assertEquals("rt1", Loopback.query(b)["refresh_token"]); 200 to "{\"access_token\":\"new\",\"refresh_token\":\"rt2\",\"expires_in\":3600}" }
        val got = java.util.Collections.synchronizedList(ArrayList<String>())
        (1..6).map { Thread { got += ChatGpt.ready(service()).key }.apply { start() } }.forEach { it.join() }
        assertEquals(List(6) { "new" }, got); assertEquals(1, n.get())
        ChatGpt.Session.of(k.now)!!.let { assertEquals("rt2", it.refresh); assertEquals("e", it.email) }
    }

    @Test fun aSessionThatEndedSaysSoAndATroubledServerDoesNotEndIt() {
        val k = kept(ChatGpt.Session("app_1", "old", "rt1", 0)); var code = 503
        route("/oauth/token") { _, _ -> code to "{\"error\":\"x\"}" }
        assertFalse(fails { ChatGpt.ready(service()) } is ChatGpt.Ended)
        code = 400; assertTrue(fails { ChatGpt.ready(service()) } is ChatGpt.Ended)
        assertEquals("rt1", ChatGpt.Session.of(k.now)!!.refresh)
    }

    @Test fun theSessionItselfIsNeverSent() {
        val b = service().copy(key = ChatGpt.Session("a", "at", "rt", 0).json())
        assertNull(Requests.headers(b)["Authorization"]); assertNull(Requests.room(b)); assertNull(Requests.sight(b))
    }

    private val tool = ToolSpec("look", "Looks", JSONObject().put("type", "object"))
    private fun good() = kept(ChatGpt.Session("app_1", "at", "rt", System.currentTimeMillis() + 3_600_000))

    @Test fun anAnswerWithAToolCall() {
        good(); var auth: String? = null
        route("/v1/responses") { x, _ -> auth = x.requestHeaders.getFirst("Authorization"); 200 to listOf(
            "response.output_text.delta" to "{\"delta\":\"Wait\"}",
            "response.output_item.added" to "{\"output_index\":1,\"item\":{\"type\":\"function_call\",\"call_id\":\"c1\",\"name\":\"look\",\"namespace\":\"messaging\"}}",
            "response.function_call_arguments.delta" to "{\"output_index\":1,\"delta\":\"{\\\"a\\\":\"}", "response.function_call_arguments.delta" to "{\"output_index\":1,\"delta\":\"1}\"}",
            "response.completed" to "{}").joinToString("") { (e, d) -> "event: $e\ndata: $d\n\n" } }
        val call = ToolCall("c0", "look", "{}")
        val r = Client.turn(service(), listOf(Message(Message.SYSTEM, "Be kind"), Message(Message.USER, "Hi"), Message(Message.ASSISTANT, "", ToolJson.calls(listOf(call))),
            ToolJson.result(call, ToolResult("seen"))), tools = listOf(tool))
        assertEquals("Wait", r.text); assertEquals(listOf(ToolCall("c1", "look", "{\"a\":1}")), r.calls); assertEquals("Bearer at", auth)
        val o = JSONObject(bodies.single())
        assertFalse(o.getBoolean("store")); assertTrue(o.getBoolean("stream")); assertEquals("Be kind", o.getString("instructions"))
        assertEquals(setOf("model", "stream", "store", "instructions", "input", "tools"), o.keys().asSequence().toSet())
        val input = o.getJSONArray("input")
        assertEquals(listOf("message", "function_call", "function_call_output"), (0 until input.length()).map { input.getJSONObject(it).getString("type") })
        assertEquals("c0", input.getJSONObject(2).getString("call_id"))
        val group = o.getJSONArray("tools").getJSONObject(0)
        assertEquals("namespace", group.getString("type")); assertEquals("look", group.getJSONArray("tools").getJSONObject(0).getString("name"))
    }

    @Test fun anAnswerThatBreaksOffOrIsRefusedIsAFailure() {
        good(); var out = 200 to "event: response.output_text.delta\ndata: {\"delta\":\"Ha\"}\n\n"
        route("/v1/responses") { _, _ -> out }
        fun ask() = fails { Client.chat(service(), listOf(Message(Message.USER, "Hi"))) }.message!!
        assertTrue(ask().contains("broke off"))
        out = 429 to "{\"error\":{\"code\":\"subscription_sharing_usage_limit_exceeded\",\"message\":\"x\"}}"; assertTrue(ask().contains("limit of your ChatGPT plan"))
        out = 200 to "event: response.failed\ndata: {\"response\":{\"error\":{\"code\":\"subscription_sharing_user_not_eligible\"}}}\n\n"; assertTrue(ask().contains("Plus or Pro"))
        out = 401 to "{\"detail\":\"no\"}"; assertTrue(ask().contains("sign in again"))
    }

    @Test fun thePlansModelsKeepTheirOrder() {
        good()
        route("/v1/models") { _, _ -> 200 to "{\"models\":[{\"slug\":\"z\",\"display_name\":\"Zed\",\"visibility\":\"list\"},{\"slug\":\"h\",\"visibility\":\"hide\"},{\"slug\":\"a\",\"visibility\":\"list\"}]}" }
        assertEquals(listOf(Requests.Model("z", "Zed"), Requests.Model("a")), Client.models(service()))
    }
}
