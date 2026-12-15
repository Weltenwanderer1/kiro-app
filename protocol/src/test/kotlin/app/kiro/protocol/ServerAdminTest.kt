package app.kiro.protocol

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 0.12 models and API keys. Route shapes come from the Hermes code (`web_routers/models.py`, `config_env.py`); the real server is
 * never written to, so every answer here is a MockWebServer that records what it was asked. "Never `/api/env/reveal`" and "no key
 * value anywhere but the one request body" are asserted over everything that was recorded, not assumed.
 */
class ServerAdminTest {
    private val claude = "claude-subscription-directsdk-experimental"
    private val secret = "sk-test-DO-NOT-LEAK-12345"

    private class Seen(val method: String, val path: String, val query: String?, val body: String)

    private lateinit var server: MockWebServer
    private val seen = CopyOnWriteArrayList<Seen>()
    private val routes = HashMap<String, (Seen) -> MockResponse>()
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath.trimStart('/')
                val s = Seen(request.method!!, path, request.requestUrl!!.query, request.body.readUtf8())
                seen += s
                return routes["${s.method} ${s.path}"]?.invoke(s) ?: MockResponse().setResponseCode(404).setBody("""{"detail":"Not Found"}""")
            }
        }
        server.start()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.shutdown()
    }

    private fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)
    private fun on(route: String, answer: (Seen) -> MockResponse) { routes[route] = answer }
    private fun backend() = HttpServerAdmin(GatewayHttp(server.url("/"), OkHttpClient()))
    private fun obj(s: String) = GatewayJson.parseToJsonElement(s) as JsonObject
    private fun bodyOf(s: Seen) = obj(s.body)

    private val optionsBody = """{"model":"claude-sonnet-5-5[1m]","provider":"$claude","providers":[
        {"slug":"openrouter","name":"OpenRouter","authenticated":true,"models":["x/y","a/b"]},
        {"slug":"$claude","name":"Claude subscription","authenticated":true,"models":["claude-opus-5-5[1m]","claude-sonnet-5-5[1m]"]},
        {"slug":"nous","name":"Nous","authenticated":false,"models":["m"]},
        {"slug":"mistral","name":"Mistral","authenticated":true,"models":["mistral-large-4"]}]}"""

    // ---- models: reading ----------------------------------------------------------------------------------------------------

    @Test
    fun infoSendsTheProfileAndReadsModelProviderAndContext() = runBlocking {
        on("GET api/model/info") { json("""{"model":"claude-sonnet-5-5[1m]","provider":"$claude","effective_context_length":200000,"capabilities":{}}""") }
        val info = backend().modelInfo("willie")
        assertEquals("claude-sonnet-5-5[1m]", info.model)
        assertEquals(claude, info.provider)
        assertEquals(200000L, info.contextLength)
        assertEquals("profile=willie", seen.single().query)
    }

    @Test
    fun anAgentWithoutAModelReadsAsNotSet() = runBlocking {
        on("GET api/model/info") { json("""{"model":"","provider":"","effective_context_length":0,"capabilities":{}}""") }
        val info = backend().modelInfo("default")
        assertFalse(info.isSet)
        assertNull(info.contextLength)
    }

    @Test
    fun optionsListEveryAuthenticatedProviderClaudeAndMistralFirstAndRefreshIsSentOnlyWhenAsked() = runBlocking {
        on("GET api/model/options") { json(optionsBody) }
        val plain = backend().modelOptions("default", refresh = false)
        assertEquals("profile=default", seen.last().query)
        // The chat sheet keeps its allow-list; this page lists what the server says is signed in (not "nous": authenticated false).
        assertEquals(listOf(claude, "mistral", "openrouter"), plain.groups.map { it.slug })
        assertEquals("OpenRouter", plain.groups.last().title.debug())
        assertEquals("claude-sonnet-5-5[1m]", plain.defaultModel)
        backend().modelOptions("default", refresh = true)
        assertEquals("profile=default&refresh=true", seen.last().query)
    }

    // ---- models: writing ---------------------------------------------------------------------------------------------------

    @Test
    fun setSendsMainScopeProviderAndModelOnlyAndTheProfileInTheQuery() = runBlocking {
        on("POST api/model/set") { json("""{"ok":true,"scope":"main"}""") }
        val r = backend().setModel("willie", claude, "claude-opus-5-5[1m]", confirmExpensive = false)
        assertEquals(ModelSetResult.Saved, r)
        val s = seen.single()
        assertEquals("profile=willie", s.query)
        assertEquals(setOf("scope", "provider", "model"), bodyOf(s).keys)
        assertEquals("main", (bodyOf(s)["scope"] as JsonPrimitive).content)
    }

    @Test
    fun confirmRequiredCarriesTheServersWarningAndTheYesIsASecondRequest() = runBlocking {
        on("POST api/model/set") { s ->
            if (bodyOf(s).containsKey("confirm_expensive_model")) json("""{"ok":true}""")
            else json("""{"ok":false,"scope":"main","provider":"x","model":"m","confirm_required":true,"confirm_message":"This model costs a lot."}""")
        }
        val first = backend().setModel("default", "openrouter", "x/y", confirmExpensive = false)
        assertEquals(ModelSetResult.ConfirmRequired("This model costs a lot."), first)
        assertEquals(1, seen.size)
        assertEquals(ModelSetResult.Saved, backend().setModel("default", "openrouter", "x/y", confirmExpensive = true))
        assertEquals(true, (bodyOf(seen.last())["confirm_expensive_model"] as JsonPrimitive).content.toBoolean())
    }

    @Test
    fun a503RestartRequiredKeepsTheServersText() {
        on("POST api/model/set") { json("""{"detail":"Restart required: This process is running code from abc but the checkout is now def."}""", 503) }
        val e = runCatching { runBlocking { backend().setModel("default", claude, "m", false) } }.exceptionOrNull() as AdminException
        assertEquals(AdminFailure.RESTART_REQUIRED, e.failure)
        assertTrue(e.serverText!!.startsWith("Restart required: This process"))
        assertEquals(AdminProblem.Kind.RESTART_REQUIRED, AdminProblem.of(e).kind)
    }

    @Test
    fun anUnknownProfileOrNoLoginIsNotOfferedAndAServerErrorIsPlain() {
        on("GET api/model/info") { json("""{"detail":"Unauthorized"}""", 401) }
        on("GET api/env") { json("""{"detail":"boom"}""", 500) }
        assertEquals(AdminFailure.NOT_OFFERED, (runCatching { runBlocking { backend().modelInfo("x") } }.exceptionOrNull() as AdminException).failure)
        assertEquals(AdminFailure.SERVER_ERROR, (runCatching { runBlocking { backend().envRows("x") } }.exceptionOrNull() as AdminException).failure)
    }

    // ---- keys: reading and grouping -----------------------------------------------------------------------------------------

    private val envBody = """{
      "ANTHROPIC_API_KEY":{"is_set":true,"redacted_value":"sk-…a1b2","description":"Anthropic key","url":"https://console.anthropic.com/","category":"provider","is_password":true,"provider":"anthropic","provider_label":"Anthropic","provider_primary":true,"advanced":false,"channel_managed":false,"custom":false},
      "ANTHROPIC_TOKEN":{"is_set":false,"redacted_value":null,"description":"Anthropic token","url":null,"category":"provider","is_password":true,"provider":"anthropic","provider_label":"Anthropic","provider_primary":false,"advanced":false,"channel_managed":false,"custom":false},
      "OPENROUTER_API_KEY":{"is_set":false,"redacted_value":null,"description":"OpenRouter key","url":"https://openrouter.ai/keys","category":"provider","is_password":true,"provider":"openrouter","provider_label":"OpenRouter","provider_primary":true,"advanced":false,"channel_managed":false,"custom":false},
      "OPENROUTER_BASE_URL":{"is_set":false,"redacted_value":null,"description":"base url","url":null,"category":"provider","is_password":false,"provider":"openrouter","provider_label":"OpenRouter","provider_primary":false,"advanced":true,"channel_managed":false,"custom":false},
      "ZAI_API_KEY":{"is_set":false,"redacted_value":null,"description":"Z.AI","url":null,"category":"provider","is_password":true,"provider":"zai","provider_label":"Z.AI","provider_primary":true,"advanced":true,"channel_managed":false,"custom":false},
      "TELEGRAM_BOT_TOKEN":{"is_set":true,"redacted_value":"123…xyz","description":"Telegram","url":null,"category":"messaging","is_password":true,"provider":"","provider_label":"","provider_primary":false,"advanced":false,"channel_managed":true,"custom":false},
      "TAVILY_API_KEY":{"is_set":true,"redacted_value":"tvly-…9f","description":"Tavily search","url":"https://tavily.com","category":"tool","is_password":true,"provider":"","provider_label":"","provider_primary":false,"advanced":false,"channel_managed":false,"custom":false},
      "SOME_CUSTOM":{"is_set":true,"redacted_value":"abc…","description":"","url":null,"category":"custom","is_password":true,"provider":"","provider_label":"","provider_primary":false,"advanced":false,"channel_managed":false,"custom":true}
    }"""

    @Test
    fun envRowsKeepOnlyThePreviewAndTheListGroupsByProviderWithTheRulesOfTheSpec() = runBlocking {
        on("GET api/env") { json(envBody) }
        val rows = backend().envRows("willie")
        assertEquals("profile=willie", seen.single().query)
        val list = KeyCatalog.providers(rows)
        val shown = list.filterNot { it.hidden }
        // Set or primary, not advanced, not channel-managed: Anthropic (set), OpenRouter (primary), Tavily (set). Not Z.AI (advanced),
        // Telegram (channel), the custom one is set and so shown; the non-password base URL row is not a key at all.
        assertEquals(listOf("Anthropic", "Tavily search", "SOME_CUSTOM", "OpenRouter").sorted(), shown.map { it.label }.sorted())
        assertEquals(listOf("Anthropic", "SOME_CUSTOM", "Tavily search"), shown.filter { it.isSet }.map { it.label })
        val anthropic = list.first { it.id == "anthropic" }
        assertEquals("ANTHROPIC_API_KEY", anthropic.envVar)
        assertEquals("sk-…a1b2", anthropic.redacted)
        assertEquals(listOf("ANTHROPIC_API_KEY"), anthropic.setVars)
        assertEquals("https://console.anthropic.com/", anthropic.url)
        val openrouter = list.first { it.id == "openrouter" }
        assertFalse(openrouter.isSet)
        assertNull(openrouter.redacted)
        assertEquals(setOf("zai", "env:TELEGRAM_BOT_TOKEN"), list.filter { it.hidden }.map { it.id }.toSet())
        assertTrue("no non-secret var is listed", list.none { it.envVar == "OPENROUTER_BASE_URL" })
    }

    // ---- keys: check, save, remove -------------------------------------------------------------------------------------------

    @Test
    fun validateMapsTheThreeAnswersAndTreatsNoLoginAsNotChecked() = runBlocking {
        var answer = """{"ok":true,"reachable":true,"message":""}"""
        var code = 200
        on("POST api/providers/validate") { json(answer, code) }
        assertEquals(KeyCheck.Accepted, backend().validateKey("OPENAI_API_KEY", Secret(secret)))
        answer = """{"ok":false,"reachable":true,"message":"That API key was rejected. Double-check it and try again."}"""
        assertEquals(KeyCheck.Rejected("That API key was rejected. Double-check it and try again."), backend().validateKey("OPENAI_API_KEY", Secret(secret)))
        answer = """{"ok":false,"reachable":false,"message":"Could not reach the provider to verify the key."}"""
        assertEquals(KeyCheck.Unchecked, backend().validateKey("OPENAI_API_KEY", Secret(secret)))
        answer = """{"ok":true,"reachable":false,"message":""}""" // a provider without a probe
        assertEquals(KeyCheck.Unchecked, backend().validateKey("ANTHROPIC_API_KEY", Secret(secret)))
        code = 401
        answer = """{"detail":"Unauthorized"}"""
        assertEquals(KeyCheck.Unchecked, backend().validateKey("OPENAI_API_KEY", Secret(secret)))
        assertTrue(seen.all { it.query == null })
    }

    @Test
    fun saveSendsKeyValueAndProviderSetupInABodyWithTheProfileInTheQueryAndRemoveOnlyTheKey() = runBlocking {
        on("PUT api/env") { json("""{"ok":true,"key":"OPENAI_API_KEY","config_updates":[]}""") }
        on("DELETE api/env") { json("""{"ok":true,"found":true}""") }
        backend().saveKey("willie", "OPENAI_API_KEY", Secret(secret))
        backend().removeKey("willie", "OPENAI_API_KEY")
        val put = seen[0]
        assertEquals("PUT", put.method)
        assertEquals("profile=willie", put.query)
        assertEquals(setOf("key", "value", "provider_setup"), bodyOf(put).keys)
        assertEquals(secret, (bodyOf(put)["value"] as JsonPrimitive).content)
        val del = seen[1]
        assertEquals("DELETE", del.method)
        assertEquals("""{"key":"OPENAI_API_KEY"}""", del.body)
        assertFalse(del.body.contains(secret))
    }

    @Test
    fun theSecretNeverPrintsAndIsNotComparedByContent() {
        val a = Secret(secret)
        assertFalse(a.toString().contains("sk-"))
        assertFalse(a.toString().contains(secret))
        assertFalse(a == Secret(secret))
        val failure = AdminException(AdminFailure.REJECTED, 400, "bad name")
        assertFalse((failure.message ?: "").contains(secret))
    }

    // ---- controllers --------------------------------------------------------------------------------------------------------

    /** A backend that records and answers from lists; the controllers are tested against it, the HTTP shapes above. */
    private class Fake : ServerAdminBackend {
        val calls = CopyOnWriteArrayList<String>()
        var info = mutableMapOf("default" to AgentModelInfo("claude-sonnet-5-5[1m]", "p", 200000), "willie" to AgentModelInfo("mistral-large-4", "mistral", null))
        var options: ModelCatalog = ModelCatalog("claude-sonnet-5-5[1m]", "p", emptyList())
        var setAnswers = ArrayDeque<Any>() // ModelSetResult or Exception
        var envRows: List<EnvRow> = emptyList()
        var check: Any = KeyCheck.Accepted
        var saveFails: Exception? = null
        var removeFails = mutableMapOf<String, Exception>()
        override suspend fun modelInfo(profile: String): AgentModelInfo { calls += "info:$profile"; return info[profile] ?: throw AdminException(AdminFailure.NOT_OFFERED, 404) }
        override suspend fun modelOptions(profile: String, refresh: Boolean): ModelCatalog { calls += "options:$profile:$refresh"; return options }
        override suspend fun setModel(profile: String, provider: String, model: String, confirmExpensive: Boolean): ModelSetResult {
            calls += "set:$profile:$provider:$model:$confirmExpensive"
            val a = setAnswers.removeFirstOrNull() ?: ModelSetResult.Saved
            if (a is Exception) throw a
            if (a == ModelSetResult.Saved) info[profile] = AgentModelInfo(model, provider, null)
            return a as ModelSetResult
        }
        override suspend fun envRows(profile: String): List<EnvRow> { calls += "env:$profile"; return envRows }
        override suspend fun validateKey(key: String, value: Secret): KeyCheck { calls += "validate:$key"; val c = check; if (c is Exception) throw c; return c as KeyCheck }
        override suspend fun saveKey(profile: String, key: String, value: Secret) { calls += "save:$profile:$key"; saveFails?.let { throw it } }
        override suspend fun removeKey(profile: String, key: String) { calls += "remove:$profile:$key"; removeFails[key]?.let { throw it } }
    }

    private fun <T> await(flow: kotlinx.coroutines.flow.StateFlow<T>, what: String, ok: (T) -> Boolean): T = runBlocking {
        try { withTimeout(10_000) { flow.first(ok) } } catch (e: Exception) { throw AssertionError("timeout waiting for $what: ${flow.value}") }
    }

    private val opus = ModelOption(claude, "claude-opus-5-5[1m]")

    @Test
    fun modelsListEveryAgentAndAnAgentWithoutAnAnswerShowsItsProblemNotAnEmptyModel() {
        val f = Fake()
        val c = ModelsController(scope, f)
        c.load(listOf("default", "willie", "ghost"))
        val s = await(c.state, "rows") { !it.loading }
        assertEquals(listOf("default", "willie", "ghost"), s.rows.map { it.profile })
        assertEquals("claude-sonnet-5-5[1m]", s.rows[0].info!!.model)
        assertEquals("mistral-large-4", s.rows[1].info!!.model)
        assertNull(s.rows[2].info)
        assertEquals(AdminProblem.Kind.NOT_OFFERED, s.rows[2].problem!!.kind)
    }

    @Test
    fun pickingOnlyAsksAndNothingIsSentBeforeTheYes() {
        val f = Fake()
        val c = ModelsController(scope, f)
        c.load(listOf("default"))
        await(c.state, "rows") { !it.loading }
        c.openPicker("default")
        await(c.state, "options") { it.picker?.loading == false }
        c.pick(opus)
        assertEquals(ModelsController.Confirm.Apply("default", opus), c.state.value.confirm)
        assertTrue(f.calls.none { it.startsWith("set:") })
        c.cancelConfirm()
        assertNull(c.state.value.confirm)
        assertTrue(f.calls.none { it.startsWith("set:") })
    }

    @Test
    fun theYesSavesRereadsTheServerAndClosesThePicker() {
        val f = Fake()
        val c = ModelsController(scope, f)
        c.load(listOf("default", "willie"))
        await(c.state, "rows") { !it.loading }
        c.openPicker("willie")
        await(c.state, "options") { it.picker?.loading == false }
        c.pick(opus)
        c.confirm()
        val s = await(c.state, "outcome") { it.outcome != null }
        val saved = s.outcome as ModelsController.Outcome.Saved
        assertEquals("claude-opus-5-5[1m]", saved.info!!.model)
        assertEquals("claude-opus-5-5[1m]", s.rows.first { it.profile == "willie" }.info!!.model)
        assertEquals("default is untouched", "claude-sonnet-5-5[1m]", s.rows.first { it.profile == "default" }.info!!.model)
        assertNull(s.picker)
        val order = f.calls.filter { it.startsWith("set:") || it.startsWith("info:willie") }
        assertEquals("set:willie:$claude:claude-opus-5-5[1m]:false", order[order.indexOfFirst { it.startsWith("set:") }])
        assertTrue("re-read after the save", order.last().startsWith("info:willie"))
    }

    @Test
    fun confirmRequiredOpensASecondQuestionAndOnlyItsYesSendsTheFlag() {
        val f = Fake().apply { setAnswers += ModelSetResult.ConfirmRequired("Costs 10x."); setAnswers += ModelSetResult.ConfirmRequired("Costs 10x.") }
        val c = ModelsController(scope, f)
        c.load(listOf("default"))
        await(c.state, "rows") { !it.loading }
        c.openPicker("default")
        await(c.state, "options") { it.picker?.loading == false }
        c.pick(opus)
        c.confirm()
        val ask = await(c.state, "second question") { it.confirm is ModelsController.Confirm.Expensive && !it.working }
        assertEquals("Costs 10x.", (ask.confirm as ModelsController.Confirm.Expensive).message)
        assertEquals(listOf("set:default:$claude:claude-opus-5-5[1m]:false"), f.calls.filter { it.startsWith("set:") })
        c.cancelConfirm()
        assertEquals("a no sends nothing more", 1, f.calls.count { it.startsWith("set:") })
        c.pick(opus)
        c.confirm()
        await(c.state, "second question again") { it.confirm is ModelsController.Confirm.Expensive && !it.working }
        c.confirm()
        await(c.state, "saved") { it.outcome is ModelsController.Outcome.Saved }
        assertEquals("set:default:$claude:claude-opus-5-5[1m]:true", f.calls.last { it.startsWith("set:") })
    }

    @Test
    fun aRestartRequiredAnswerIsShownWithTheServersTextAndThePickerStaysOpen() {
        val f = Fake().apply { setAnswers += AdminException(AdminFailure.RESTART_REQUIRED, 503, "Restart required: do it") }
        val c = ModelsController(scope, f)
        c.load(listOf("default"))
        await(c.state, "rows") { !it.loading }
        c.openPicker("default")
        await(c.state, "options") { it.picker?.loading == false }
        c.pick(opus)
        c.confirm()
        val s = await(c.state, "failed") { it.outcome != null }
        val failed = s.outcome as ModelsController.Outcome.Failed
        assertEquals(AdminProblem.Kind.RESTART_REQUIRED, failed.problem.kind)
        assertEquals("Restart required: do it", failed.problem.serverText)
        assertNotNull(s.picker)
        assertEquals("the old model is still shown", "claude-sonnet-5-5[1m]", s.rows[0].info!!.model)
    }

    @Test
    fun aLockedGateSendsNothing() {
        val f = Fake()
        val c = ModelsController(scope, f, gate = { false })
        c.load(listOf("default"))
        await(c.state, "rows") { !it.loading }
        c.openPicker("default")
        await(c.state, "options") { it.picker?.loading == false }
        c.pick(opus)
        c.confirm()
        val s = await(c.state, "locked") { it.outcome != null }
        assertEquals(ModelsController.Outcome.Locked("default"), s.outcome)
        assertTrue(f.calls.none { it.startsWith("set:") })
    }

    private fun anthropic() = KeyProvider("anthropic", "Anthropic", "ANTHROPIC_API_KEY", false, null, null, "", emptyList(), hidden = false, other = false)

    @Test
    fun aBadKeyIsShownAndNotSaved() = runBlocking {
        val f = Fake().apply { check = KeyCheck.Rejected("rejected") }
        val c = KeysController(scope, f)
        val r = c.submit(anthropic(), Secret(secret))
        assertEquals(KeyResult.Rejected("rejected"), r)
        assertTrue(f.calls.none { it.startsWith("save:") })
        assertFalse(c.state.value.toString().contains(secret))
    }

    @Test
    fun aKeyThatCouldNotBeCheckedAsksAndOnlySaveAnywaySaves() = runBlocking {
        val f = Fake().apply { check = KeyCheck.Unchecked }
        val c = KeysController(scope, f)
        assertEquals(KeyResult.CouldNotCheck, c.submit(anthropic(), Secret(secret)))
        assertTrue(f.calls.none { it.startsWith("save:") })
        assertTrue(c.hasPending)
        val r = c.saveAnyway()
        assertEquals(KeyResult.Saved("Anthropic"), r)
        assertFalse("the value is let go after the save", c.hasPending)
        assertEquals(1, f.calls.count { it.startsWith("save:") })
        assertEquals("no second validation for the confirmed save", 1, f.calls.count { it.startsWith("validate:") })
    }

    @Test
    fun discardingTheUncheckedKeyLetsItGoAndSaveAnywayThenHasNothingToSend() = runBlocking {
        val f = Fake().apply { check = KeyCheck.Unchecked }
        val c = KeysController(scope, f)
        c.submit(anthropic(), Secret(secret))
        c.discardPending()
        assertFalse(c.hasPending)
        assertTrue(c.saveAnyway() is KeyResult.Failed)
        assertTrue(f.calls.none { it.startsWith("save:") })
    }

    @Test
    fun aCheckThatFailsOnTheNetworkCountsAsNotCheckedNotAsABadKey() = runBlocking {
        val f = Fake().apply { check = ServerUnreachableException("down") }
        val c = KeysController(scope, f)
        assertEquals(KeyResult.CouldNotCheck, c.submit(anthropic(), Secret(secret)))
        assertTrue(f.calls.none { it.startsWith("save:") })
    }

    @Test
    fun anAcceptedKeyIsSavedForTheSelectedProfileAndTheListIsReread() = runBlocking {
        val f = Fake()
        val c = KeysController(scope, f)
        c.selectProfile("willie")
        await(c.state, "first read") { !it.loading }
        assertEquals(KeyResult.Saved("Anthropic"), c.submit(anthropic(), Secret(secret)))
        assertTrue(f.calls.contains("save:willie:ANTHROPIC_API_KEY"))
        await(c.state, "reread") { !it.loading && f.calls.count { x -> x == "env:willie" } >= 2 }
        assertEquals(listOf("env:willie", "validate:ANTHROPIC_API_KEY", "save:willie:ANTHROPIC_API_KEY", "env:willie"), f.calls.toList())
    }

    @Test
    fun aLockedGateSendsNeitherTheCheckNorTheSaveNorTheRemoval() = runBlocking {
        val f = Fake()
        val c = KeysController(scope, f, gate = { false })
        assertEquals(KeyResult.Locked, c.submit(anthropic(), Secret(secret)))
        val set = anthropic().copy(isSet = true, setVars = listOf("ANTHROPIC_API_KEY"))
        assertEquals(KeyResult.Locked, c.remove(set))
        assertTrue(f.calls.isEmpty())
    }

    private val oauthBody = """{
      "ANTHROPIC_API_KEY":{"is_set":false,"redacted_value":null,"description":"Anthropic key","url":"https://console.anthropic.com/","category":"provider","is_password":true,"provider":"anthropic","provider_label":"Anthropic","provider_primary":true,"advanced":false,"channel_managed":false,"custom":false},
      "ANTHROPIC_TOKEN":{"is_set":false,"redacted_value":null,"description":"Anthropic token","url":null,"category":"provider","is_password":true,"provider":"anthropic","provider_label":"Anthropic","provider_primary":false,"advanced":false,"channel_managed":false,"custom":false},
      "CLAUDE_CODE_OAUTH_TOKEN":{"is_set":true,"redacted_value":"sk-ant-oat…9z","description":"Claude Code token","url":null,"category":"provider","is_password":true,"provider":"anthropic","provider_label":"Anthropic","provider_primary":false,"advanced":false,"channel_managed":false,"custom":false}
    }"""

    @Test
    fun aProviderSetOnlyThroughAnAliasIsShownAsSuchWithoutAPreviewOfTheWrongVar() {
        val a = KeyCatalog.providers(EnvRow.parseAll(obj(oauthBody))).single()
        assertTrue(a.isSet)
        assertFalse("the primary var holds nothing", a.primarySet)
        assertTrue(a.aliasOnly)
        assertEquals(listOf("CLAUDE_CODE_OAUTH_TOKEN"), a.aliasVars)
        assertNull("no preview of a var that Replace does not write", a.redacted)
        assertEquals("ANTHROPIC_API_KEY", a.envVar)
    }

    @Test
    fun theOauthTokenIsNeverDeletedNotEvenWhenItIsTheOnlyThingSet() = runBlocking {
        val f = Fake().apply { envRows = EnvRow.parseAll(obj(oauthBody)) }
        val c = KeysController(scope, f)
        c.load()
        val p = await(c.state, "list") { !it.loading && it.providers.isNotEmpty() }.providers.single()
        assertTrue("nothing to remove here", c.remove(p) is KeyResult.Failed)
        assertTrue(f.calls.none { it.startsWith("remove:") })
    }

    @Test
    fun removeDeletesOnlyThePrimaryVarAndLeavesTheOauthTokenAlone() = runBlocking {
        val both = oauthBody.replace(
            """"ANTHROPIC_API_KEY":{"is_set":false,"redacted_value":null""", """"ANTHROPIC_API_KEY":{"is_set":true,"redacted_value":"sk-…a1b2"""",
        )
        val f = Fake().apply { envRows = EnvRow.parseAll(obj(both)) }
        val c = KeysController(scope, f)
        c.load()
        val p = await(c.state, "list") { !it.loading && it.providers.isNotEmpty() }.providers.single()
        assertEquals("sk-…a1b2", p.redacted)
        assertEquals(listOf("CLAUDE_CODE_OAUTH_TOKEN"), p.aliasVars)
        assertEquals(KeyResult.Removed("Anthropic"), c.remove(p))
        assertEquals(listOf("remove:default:ANTHROPIC_API_KEY"), f.calls.filter { it.startsWith("remove:") })
        assertTrue(f.calls.none { it.contains("CLAUDE_CODE_OAUTH_TOKEN") && it.startsWith("remove:") })
    }

    /** An older server: no row carries `provider_primary`, and the OAuth token comes first in the group. */
    private val noPrimaryFlagBody = """{
      "CLAUDE_CODE_OAUTH_TOKEN":{"is_set":true,"redacted_value":"sk-ant-oat…9z","description":"Claude Code token","url":null,"category":"provider","is_password":true,"provider":"anthropic","provider_label":"Anthropic","advanced":false,"channel_managed":false,"custom":false},
      "ANTHROPIC_API_KEY":{"is_set":true,"redacted_value":"sk-…a1b2","description":"Anthropic key","url":null,"category":"provider","is_password":true,"provider":"anthropic","provider_label":"Anthropic","advanced":false,"channel_managed":false,"custom":false}
    }"""

    @Test
    fun withoutAProviderPrimaryFlagNothingCountsAsThePrimaryVarAndRemoveDeletesNothing() = runBlocking {
        val f = Fake().apply { envRows = EnvRow.parseAll(obj(noPrimaryFlagBody)) }
        val a = KeyCatalog.providers(f.envRows).single()
        assertFalse(a.primaryKnown)
        assertEquals("the first var names the row, as before", "CLAUDE_CODE_OAUTH_TOKEN", a.envVar)
        assertTrue(a.isSet)
        assertFalse("the primary var is unknown, so it is never 'set'", a.primarySet)
        assertTrue(a.aliasOnly)
        assertNull("no preview of a var that may be an alias", a.redacted)
        val c = KeysController(scope, f)
        c.load()
        val p = await(c.state, "list") { !it.loading && it.providers.isNotEmpty() }.providers.single()
        assertTrue("Remove is refused", c.remove(p) is KeyResult.Failed)
        assertTrue("no DELETE was sent", f.calls.none { it.startsWith("remove:") })
    }

    @Test
    fun aServerThatFlagsAPrimaryVarKeepsTheKnownPrimaryAndAllowsRemove() {
        val a = KeyCatalog.providers(EnvRow.parseAll(obj(oauthBody))).single()
        assertTrue(a.primaryKnown)
    }

    @Test
    fun aPrimaryVarThatIsAlreadyGoneIsNotAnError() = runBlocking {
        val f = Fake().apply { removeFails["ANTHROPIC_API_KEY"] = AdminException(AdminFailure.NOT_OFFERED, 404) }
        val c = KeysController(scope, f)
        val p = anthropic().copy(isSet = true, setVars = listOf("ANTHROPIC_API_KEY", "CLAUDE_CODE_OAUTH_TOKEN"))
        assertEquals(KeyResult.Removed("Anthropic"), c.remove(p))
        assertEquals(listOf("remove:default:ANTHROPIC_API_KEY"), f.calls.filter { it.startsWith("remove:") })
    }

    @Test
    fun saveAnywayRefusedByTheLockKeepsTheKeyWaiting() = runBlocking {
        var open = true
        val f = Fake().apply { check = KeyCheck.Unchecked }
        val c = KeysController(scope, f, gate = { open })
        assertEquals(KeyResult.CouldNotCheck, c.submit(anthropic(), Secret(secret)))
        open = false
        assertEquals(KeyResult.Locked, c.saveAnyway())
        assertTrue("still waiting, nothing was sent", c.hasPending)
        assertTrue(f.calls.none { it.startsWith("save:") })
        open = true
        assertEquals(KeyResult.Saved("Anthropic"), c.saveAnyway())
    }

    @Test
    fun aServerRefusalOfTheSaveIsAProblemWithTheServersReason() = runBlocking {
        val f = Fake().apply { saveFails = AdminException(AdminFailure.REJECTED, 400, "locked by admin") }
        val c = KeysController(scope, f)
        val r = c.submit(anthropic(), Secret(secret)) as KeyResult.Failed
        assertEquals(AdminProblem.Kind.REJECTED, r.problem.kind)
        assertEquals("locked by admin", r.problem.serverText)
    }

    @Test
    fun theListForTheStateNeverCarriesAValueAndShowAllUnhides() {
        val f = Fake().apply { envRows = EnvRow.parseAll(obj(envBody)) }
        val c = KeysController(scope, f)
        c.load()
        val s = await(c.state, "list") { !it.loading && it.providers.isNotEmpty() }
        assertEquals(setOf("anthropic", "openrouter", "env:TAVILY_API_KEY", "env:SOME_CUSTOM"), s.shown.map { it.id }.toSet())
        assertEquals(2, s.hiddenCount)
        c.setShowAll(true)
        assertEquals(6, c.state.value.shown.size)
        assertEquals("anthropic, telegram, tavily, custom hold a value", 4, c.state.value.setCount)
    }

    // ---- the whole way over HTTP: the reveal route is never touched ---------------------------------------------------------

    @Test
    fun aFullVisitNeverCallsRevealAndTheValueAppearsOnlyInTheCheckAndTheSaveBody() = runBlocking {
        on("GET api/env") { json(envBody) }
        on("POST api/providers/validate") { json("""{"ok":true,"reachable":true,"message":""}""") }
        on("PUT api/env") { json("""{"ok":true}""") }
        on("DELETE api/env") { json("""{"ok":true,"found":true}""") }
        on("GET api/model/info") { json("""{"model":"m","provider":"p","effective_context_length":0}""") }
        on("GET api/model/options") { json(optionsBody) }
        on("POST api/model/set") { json("""{"ok":true}""") }
        val b = backend()
        val c = KeysController(scope, b)
        c.load()
        await(c.state, "list") { !it.loading && it.providers.isNotEmpty() }
        val openrouter = c.state.value.providers.first { it.id == "openrouter" }
        assertEquals(KeyResult.Saved("OpenRouter"), c.submit(openrouter, Secret(secret)))
        assertEquals(KeyResult.Removed("Anthropic"), c.remove(c.state.value.providers.first { it.id == "anthropic" }))
        b.modelInfo("default"); b.modelOptions("default", true); b.setModel("default", claude, "m", false)
        assertTrue("reveal is never asked", seen.none { it.path.contains("reveal") })
        val withValue = seen.filter { it.body.contains(secret) || (it.query ?: "").contains(secret) || it.path.contains(secret) }
        assertEquals(listOf("POST api/providers/validate", "PUT api/env"), withValue.map { "${it.method} ${it.path}" })
        assertFalse(c.state.value.toString().contains(secret))
    }

    // ---- several servers: each page talks to the server it was built for, a switch builds it anew --------------------------------

    @Test
    fun eachServersControllersTalkOnlyToThatServerAndASwitchStartsFresh() = runBlocking {
        val other = MockWebServer()
        val otherSeen = CopyOnWriteArrayList<Seen>()
        other.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                otherSeen += Seen(request.method!!, request.requestUrl!!.encodedPath.trimStart('/'), request.requestUrl!!.query, request.body.readUtf8())
                return json("""{"OPENAI_API_KEY":{"is_set":false,"redacted_value":null,"description":"OpenAI","url":null,"category":"provider","is_password":true,"provider":"openai","provider_label":"OpenAI","provider_primary":true,"advanced":false,"channel_managed":false,"custom":false}}""")
            }
        }
        other.start()
        try {
            on("GET api/env") { json(envBody) }
            val first = KeysController(scope, backend())
            first.load()
            await(first.state, "first list") { !it.loading && it.providers.isNotEmpty() }
            assertTrue(first.state.value.providers.any { it.id == "anthropic" })
            assertTrue("the second server was not asked", otherSeen.isEmpty())
            // The switch: the screen is built anew with the other server's backend; nothing of the first list is carried over.
            val second = KeysController(scope, HttpServerAdmin(GatewayHttp(other.url("/"), OkHttpClient())))
            assertTrue(second.state.value.providers.isEmpty())
            second.load()
            await(second.state, "second list") { !it.loading && it.providers.isNotEmpty() }
            assertEquals(listOf("openai"), second.state.value.providers.map { it.id })
            assertEquals(1, seen.size)
            assertEquals(1, otherSeen.size)
        } finally {
            other.shutdown()
        }
    }
}
