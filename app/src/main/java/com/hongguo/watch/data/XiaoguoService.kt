// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import com.hongguo.watch.data.model.AiSearchState
import com.hongguo.watch.data.XiaoguoDiagnostics.Outcome
import com.hongguo.watch.data.redfruit.RedfruitAccountManager
import com.hongguo.watch.upstream.AiSearchPhase
import com.hongguo.watch.upstream.RequestScope
import com.hongguo.watch.upstream.XiaoguoRoute
import com.hongguo.watch.upstream.XiaoguoSession
import com.hongguo.watch.upstream.XiaoguoStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.Response
import org.json.JSONObject

internal data class XiaoguoGuide(val title: String, val questions: List<String>)
internal data class AssistantTask(val id: String, val title: String, val detail: String, val status: Int, val create: String)

/**
 * Signed-in accounts always try their native Redfruit session first so mobile (`aid=8662`) logins
 * get full cloud history and subscriptions. When the server rejects a Web-QR (`aid=513755`)
 * session at `conversation_info` with code `100103` (never `401`/`403`/`429`), the dialogue
 * seamlessly establishes a credential-free `aid=8662` device conversation so Q&A works smoothly.
 */
internal class XiaoguoService(
    private val source: AppSourceClient,
    private val account: RedfruitAccountManager,
) {
    /** One visible dialogue only. A conversation is never stored on disk or reused after logout. */
    class Dialogue(val owner: String) {
        @Volatile internal var active: XiaoguoSession? = null
        /**
         * True when a signed-in account's Web-QR (`aid=513755`) session was rejected with `100103`
         * by `ai_search_stream` and this dialogue fell back to an isolated credential-free device
         * session (`aid=8662`). Always false for native mobile sessions and for guests.
         */
        @Volatile internal var visitorFallback: Boolean = false

        val usesVisitorChat: Boolean get() = owner == "guest" || visitorFallback
    }

    private val client = SharedHttpClients.newBuilder().cache(null)
        .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
        .cookieJar(CookieJar.NO_COOKIES).authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
        .readTimeout(16, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build()

    private suspend fun verify(owner: String) = withContext(Dispatchers.Main.immediate) {
        account.awaitRestored()
        if (owner != account.readerOwner()) throw CancellationException("账号已切换")
    }

    private suspend fun <T : Any> request(
        owner: String, route: XiaoguoRoute, args: JSONObject?, params: Map<String, String>,
        visitorChat: Boolean = false,
        parse: (Response) -> T,
    ): T {
        val startNs = System.nanoTime()
        var http: Int? = null
        var status: Int? = null
        var outcome = Outcome.OK
        var cards: Int? = null
        val useVisitorTransport = owner == "guest" || visitorChat
        try {
            verify(owner)
            check(!visitorChat || route in VISITOR_ROUTES)
            val result = execute(if (useVisitorTransport) "guest" else owner, route, args, params) { response ->
                http = response.code
                if (!response.isSuccessful) {
                    val code = runCatching {
                        JSONObject(response.peekBody(8192L).string()).opt("code")?.toString()?.toIntOrNull()
                    }.getOrNull()
                    throw XiaoguoFailure(XiaoguoDiagnostics.status(http, code), route, http, code)
                }
                parse(response)
            }
            verify(owner)
            when (result) {
                is AiSearchState -> {
                    cards = result.items.size
                    if (result.phase == AiSearchPhase.FAILED) {
                        outcome = if (result.summary.isBlank() && result.items.isEmpty()) Outcome.EMPTY else Outcome.FAILED
                    }
                }
                is JSONObject -> status = result.optInt("code", -1)
            }
            return result
        } catch (error: Exception) {
            outcome = XiaoguoDiagnostics.kind(error)
            status = (error as? XiaoguoFailure)?.businessCode
            if (error is CancellationException || error is XiaoguoFailure) throw error
            throw XiaoguoFailure(outcome, route, http, status)
        } finally {
            XiaoguoDiagnostics.record(route, !useVisitorTransport, startNs, outcome, http, status, cards)
        }
    }

    private suspend fun <T : Any> execute(
        transportOwner: String, route: XiaoguoRoute, args: JSONObject?, params: Map<String, String>,
        parse: (Response) -> T,
    ): T {
        val stream = route == XiaoguoRoute.MESSAGE
        val body = args?.toString()?.toByteArray(Charsets.UTF_8)
        val request = if (transportOwner == "guest") {
            require(route in VISITOR_ROUTES)
            ContentFetch.run("小果", 8000L) { source.visitorAssistantRequest(route, params, body) }
        } else {
            account.assistantRequest(transportOwner, route, params, body)
        }.newBuilder().header("Accept", if (stream) "text/event-stream" else "application/json").build()
        return ContentFetch.run("小果", if (stream) 29_000L else 8_000L) {
            RequestScope.execute(client.newCall(request), consume = parse)
        }
    }

    private suspend fun json(
        owner: String, route: XiaoguoRoute, args: JSONObject? = null, params: Map<String, String> = emptyMap(),
        visitorChat: Boolean = false,
    ): JSONObject = request(owner, route, args, params, visitorChat) { response ->
        parseAssistantResponse(route, response)
    }

    private suspend fun conversation(owner: String, visitorChat: Boolean = false) =
        request(owner, XiaoguoRoute.SESSION, XiaoguoSession.initialize(), emptyMap(), visitorChat) { response ->
            val data = parseAssistantResponse(XiaoguoRoute.SESSION, response)
            try {
                XiaoguoSession.parse(data)
            } catch (_: IOException) {
                throw XiaoguoFailure(Outcome.INVALID, XiaoguoRoute.SESSION, response.code)
            }
        }

    suspend fun guide(dialogue: Dialogue): List<XiaoguoGuide> {
        val owner = dialogue.owner
        // Signed-in welcome feed accepts Web-QR and mobile accounts directly.
        // If PLAN itself ever returns 100103, fall back cleanly to the credential-free visitor guide.
        return try {
            loadXiaoguoGuide(
                signedIn = owner != "guest",
                visitor = { conversation(owner, visitorChat = true).also { dialogue.active = it } },
                fetch = { route, params -> json(owner, route, params = params) },
            )
        } catch (failure: XiaoguoFailure) {
            if (owner == "guest" || !failure.isWebSessionRestricted) throw failure
            loadXiaoguoGuide(
                signedIn = false,
                visitor = {
                    conversation(owner, visitorChat = true).also {
                        dialogue.active = it
                        dialogue.visitorFallback = true
                    }
                },
                fetch = { route, params -> json(owner, route, params = params, visitorChat = true) },
            )
        }
    }

    /**
     * Resolves the conversation session for [dialogue] once so the caller knows whether a signed-in
     * account succeeded natively (`aid=8662`, `visitorFallback == false`) or fell back to a
     * credential-free device conversation due to Web-QR `100103` (`visitorFallback == true`).
     */
    suspend fun ensureSession(dialogue: Dialogue): Boolean {
        val owner = dialogue.owner
        val resolved = resolveXiaoguoSession(
            signedIn = owner != "guest",
            cached = dialogue.active,
            alreadyVisitorFallback = dialogue.visitorFallback,
            openMember = { conversation(owner, visitorChat = false) },
            openVisitor = { conversation(owner, visitorChat = true) },
        )
        dialogue.active = resolved.session
        dialogue.visitorFallback = resolved.visitorFallback
        return resolved.visitorFallback
    }

    fun ask(dialogue: Dialogue, question: String): Flow<AiSearchState> = channelFlow {
        require(question.isNotBlank() && question.length <= 640)
        val owner = dialogue.owner
        var last: AiSearchState? = null
        try {
            val resolved = resolveXiaoguoSession(
                signedIn = owner != "guest",
                cached = dialogue.active,
                alreadyVisitorFallback = dialogue.visitorFallback,
                openMember = { conversation(owner, visitorChat = false) },
                openVisitor = { conversation(owner, visitorChat = true) },
            )
            dialogue.active = resolved.session
            dialogue.visitorFallback = resolved.visitorFallback
            val accumulator = XiaoguoStream(question)
            val answer = request(
                owner = owner,
                route = XiaoguoRoute.MESSAGE,
                args = resolved.session.request(question),
                params = emptyMap(),
                visitorChat = resolved.visitorFallback,
            ) { response ->
                val body = response.body ?: throw XiaoguoFailure(Outcome.EMPTY, XiaoguoRoute.MESSAGE, response.code)
                var lastUpdate = 0L
                body.source().use { reader ->
                    while (!accumulator.complete) {
                        RequestScope.ensureWithinDeadline()
                        val line = readXiaoguoLine(reader) ?: break
                        if (!accumulator.line(line)) continue
                        val now = System.nanoTime()
                        if (lastUpdate != 0L && now - lastUpdate < 180_000_000L) continue
                        val update = source.mapAiSnapshot(accumulator.snapshot())
                        last = update
                        trySend(update)
                        lastUpdate = now
                    }
                }
                val snapshot = accumulator.snapshot(done = true)
                accumulator.rejection?.let { code ->
                    throw XiaoguoFailure(XiaoguoDiagnostics.status(response.code, code), XiaoguoRoute.MESSAGE,
                        response.code, code)
                }
                source.mapAiSnapshot(snapshot)
            }
            send(answer)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            // A manual retry can get a fresh session. Never replay a user's message automatically.
            dialogue.active = null
            val member = !dialogue.usesVisitorChat
            val failure = error as? XiaoguoFailure
            val message = XiaoguoDiagnostics.explanation(XiaoguoDiagnostics.kind(error), failure?.route, member)
            send((last ?: AiSearchState(question, AiSearchPhase.THINKING))
                .copy(phase = AiSearchPhase.FAILED, errorMessage = message))
        }
    }.buffer(Channel.CONFLATED)

    suspend fun history(owner: String): List<XiaoguoHistory.Entry> {
        require(owner != "guest")
        val root = json(owner, XiaoguoRoute.HISTORY, conversation(owner).history())
        return XiaoguoResponses.history(root)
    }

    suspend fun subscriptions(owner: String, status: Int): List<AssistantTask> {
        require(owner != "guest" && status in 0..3)
        val route = if (status == 0) XiaoguoRoute.SUGGESTED else XiaoguoRoute.TASKS
        val rows = mutableListOf<AssistantTask>()
        for (n in 0..4) {
            val input = JSONObject().put("offset", n * 20).put("limit", 20)
            if (status != 0) input.put("status", status)
            val root = json(owner, route, input)
            val batch = XiaoguoResponses.tasks(root)
            rows.addAll(batch)
            if (batch.isEmpty() || !root.optBoolean("has_more")) break
        }
        return rows.distinctBy { it.id.ifBlank { it.title } }
    }

    suspend fun changeSubscription(owner: String, task: AssistantTask): Boolean {
        require(owner != "guest")
        return changeVerifiedSubscription(task, list = { subscriptions(owner, it) }) { payload ->
            json(owner, XiaoguoRoute.CHANGE, payload)
        }
    }

    private companion object {
        val VISITOR_ROUTES = setOf(XiaoguoRoute.PLAN, XiaoguoRoute.CARD, XiaoguoRoute.SESSION, XiaoguoRoute.MESSAGE)
    }
}

internal data class ResolvedXiaoguoSession(
    val session: XiaoguoSession,
    val visitorFallback: Boolean,
)

/**
 * Pure session-resolution policy for [XiaoguoService.ask]:
 * - Guest always uses [openVisitor] (`visitorFallback = false`).
 * - Signed-in account tries [openMember] first.
 * - ONLY when [openMember] fails at `XiaoguoRoute.SESSION` with code `100103` (HTTP 400/200),
 *   it falls back to an isolated credential-free [openVisitor] (`visitorFallback = true`).
 * - Auth expiry (`401`/`403`), rate limits (`429`), network/timeout errors, and cancellations
 *   are NEVER silently downgraded.
 */
internal suspend fun resolveXiaoguoSession(
    signedIn: Boolean,
    cached: XiaoguoSession?,
    alreadyVisitorFallback: Boolean,
    openMember: suspend () -> XiaoguoSession,
    openVisitor: suspend () -> XiaoguoSession,
): ResolvedXiaoguoSession {
    if (cached != null) return ResolvedXiaoguoSession(cached, signedIn && alreadyVisitorFallback)
    if (!signedIn) return ResolvedXiaoguoSession(openVisitor(), visitorFallback = false)
    if (alreadyVisitorFallback) return ResolvedXiaoguoSession(openVisitor(), visitorFallback = true)
    return try {
        ResolvedXiaoguoSession(openMember(), visitorFallback = false)
    } catch (failure: XiaoguoFailure) {
        if (!failure.invalidSessionParameters) throw failure
        ResolvedXiaoguoSession(openVisitor(), visitorFallback = true)
    }
}

/** A confirmed change can cancel or restore a subscription. Never delete or replay a write. */
internal suspend fun changeVerifiedSubscription(
    task: AssistantTask,
    list: suspend (Int) -> List<AssistantTask>,
    submit: suspend (JSONObject) -> Unit,
): Boolean {
    require(task.id.isNotBlank() && task.status in 1..2)
    val status = if (task.status == 1) 2 else 1
    val op = if (task.status == 1) 1 else 2
    if (list(task.status).none { it.id == task.id && it.status == task.status && it.title == task.title }) return false
    submit(JSONObject().put("task_id", task.id).put("op", op))
    repeat(2) {
        if (it > 0) delay(950L)
        if (list(status).any { row -> row.id == task.id && row.status == status }) return true
    }
    return false
}

/** Limit the HTTP read itself. BufferedReader.readLine would allocate an entire untrusted line first. */
internal fun readXiaoguoLine(source: okio.BufferedSource): String? {
    val max = 1_048_576L
    if (source.indexOf('\n'.code.toByte(), 0L, max + 1) < 0 && source.buffer.size > max) {
        throw XiaoguoFailure(Outcome.INVALID, XiaoguoRoute.MESSAGE)
    }
    return source.readUtf8Line()
}

internal fun parseAssistantResponse(route: XiaoguoRoute, response: Response): JSONObject {
    val body = response.body ?: throw XiaoguoFailure(Outcome.EMPTY, route, response.code)
    val limit = 4L * 1024 * 1024
    if (body.contentLength() > limit || body.source().request(limit + 1)) {
        throw XiaoguoFailure(Outcome.INVALID, route, response.code)
    }
    val text = body.string()
    if (text.isBlank()) throw XiaoguoFailure(Outcome.EMPTY, route, response.code)
    val data = JSONObject(text)
    val code = data.opt("code")?.toString()?.toIntOrNull()
        ?: throw XiaoguoFailure(Outcome.INVALID, route, response.code)
    val status = XiaoguoDiagnostics.status(response.code, code)
    if (status != Outcome.OK) throw XiaoguoFailure(status, route, response.code, code)
    return data
}

internal suspend fun loadXiaoguoGuide(
    signedIn: Boolean,
    visitor: suspend () -> XiaoguoSession,
    fetch: suspend (XiaoguoRoute, Map<String, String>) -> JSONObject,
): List<XiaoguoGuide> {
    val params = if (signedIn) XiaoguoSession.memberGuideParams() else visitor().guideParams()
    val plan = fetch(XiaoguoRoute.PLAN, params + mapOf("from" to "ai_guide_page", "scene" to "10"))
    val groups = mutableListOf<XiaoguoGuide>()
    for ((id, title) in XiaoguoResponses.guideCells(plan)) {
        val data = try {
            fetch(XiaoguoRoute.CARD, params + ("cell_id" to id))
        } catch (failure: XiaoguoFailure) {
            if (failure.outcome == Outcome.AUTH || failure.outcome == Outcome.RATE_LIMIT) throw failure
            continue
        }
        val questions = XiaoguoResponses.guideTags(data)
        if (questions.isNotEmpty()) groups += XiaoguoGuide(title, questions)
    }
    return groups
}

internal object XiaoguoResponses {
    fun guideCells(plan: JSONObject): List<Pair<String, String>> = buildList {
        val data = plan.optJSONArray("data") ?: return@buildList
        for (n in 0 until data.length()) {
            val row = data.optJSONObject(n) ?: continue
            if (row.optInt("show_type") != 671) continue
            val cells = row.optJSONArray("cell_data") ?: continue
            for (index in 0 until cells.length()) {
                val cell = cells.optJSONObject(index) ?: continue
                if (cell.optInt("show_type") != 672) continue
                val id = cell.optString("cell_id_str").ifBlank { cell.optString("cell_id") }
                val title = cell.optString("cell_name").trim().take(14)
                if (id.toLongOrNull() != null && title.isNotBlank()) add(id to title)
                if (size == 2) return@buildList
            }
        }
    }

    fun guideTags(root: JSONObject): List<String> = buildList {
        val tags = root.optJSONObject("data")?.optJSONObject("cell_view")
            ?.optJSONArray("search_tag_data") ?: return@buildList
        for (i in 0 until tags.length()) {
            val label = (tags.optJSONObject(i)?.opt("tag_title") as? String)?.trim() ?: continue
            // Render plain text only. Never follow server-defined schemes or run card actions.
            if (label.length in 2..90 && !label.contains("://") && label !in this) add(label)
            if (size == 3) break
        }
    }

    fun history(root: JSONObject): List<XiaoguoHistory.Entry> {
        val array = root.optJSONArray("conv_messages") ?: throw IOException("没有回答数据")
        val questions = mutableMapOf<String, String>()
        val answers = linkedMapOf<String, String>()
        for (i in 0 until array.length()) {
            val event = array.optJSONObject(i) ?: continue
            val cmd = event.optInt("cmd_type", -1)
            if (cmd != 1 && cmd != 10) continue
            val key = event.optString("question_id").ifBlank { event.optString("msg_id") }
            if (key.isBlank() || key == "null") continue
            val payload = event.optJSONObject("msg_data") ?: runCatching {
                JSONObject(event.optString("msg_data"))
            }.getOrNull() ?: continue
            val text = XiaoguoStream.cleanText(payload.optString("message").ifBlank { payload.optString("query") })
            if (text.isBlank() || text == "null") continue
            if (cmd == 10) questions[key] = text.take(512)
            else if (event.optBoolean("sender_is_robot", true)) answers[key] = text.take(16_000)
        }
        return answers.map { (key, text) -> XiaoguoHistory.Entry(questions[key] ?: text.take(24), text) }
    }

    fun tasks(root: JSONObject): List<AssistantTask> = buildList {
        val entries = root.optJSONArray("cards") ?: throw IOException("订阅数据暂不可用")
        for (i in 0 until entries.length()) {
            val item = entries.optJSONObject(i) ?: continue
            fun field(name: String) = (item.opt(name) as? String)?.trim().orEmpty()
            val title = field("title").take(60)
            if (title.isNotBlank()) add(AssistantTask(field("task_id"), title, field("sub_title").take(160),
                item.optInt("status", 0), field("create_query").take(300)))
        }
    }
}
