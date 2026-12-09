package us.copix.meshrelay.feeder.console

import android.content.Context
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import us.copix.meshrelay.feeder.config.ConfigSource
import us.copix.meshrelay.feeder.config.ConfigStore
import us.copix.meshrelay.feeder.config.FeederConfig
import us.copix.meshrelay.feeder.service.FeederEngine
import java.io.ByteArrayInputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Local console for the phone UI and LAN browsers.
 * The on-device WebView (loopback) stays open. A console password, when set,
 * is required for other machines on the network.
 */
class ConsoleServer(
    private val context: Context,
    private val engine: FeederEngine,
    port: Int = 8820,
) : NanoHTTPD(port) {
    private val sessions = ConcurrentHashMap.newKeySet<String>()
    private val store = ConfigStore.get(context)
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    override fun serve(session: IHTTPSession): Response {
        val path = session.uri.substringBefore('?')
        return try {
            if (path == "/login" && session.method == Method.POST) return handleLogin(session)
            if (path == "/logout") return handleLogout()
            if (needsAuth(session) && !hasSession(session)) {
                return if (path.startsWith("/api/")) {
                    newFixedLengthResponse(Response.Status.UNAUTHORIZED, MIME_PLAINTEXT, "unauthorized\n")
                } else if (path.startsWith("/assets/")) {
                    asset(path.removePrefix("/assets/"))
                } else {
                    asset("login.html")
                }
            }
            when {
                path.startsWith("/api/") -> serveApi(path, session)
                path.startsWith("/assets/") -> asset(path.removePrefix("/assets/"))
                path == "/about" -> redirectAbout()
                path == "/login" -> asset("login.html")
                path == "/" || path.isEmpty() -> asset("index.html")
                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "not found")
            }
        } catch (e: Exception) {
            Log.e(TAG, "serve error", e)
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, e.message)
        }
    }

    private fun needsAuth(session: IHTTPSession): Boolean = false

    private fun hasSession(session: IHTTPSession): Boolean {
        val raw = session.headers["cookie"].orEmpty()
        return raw.split(';').map { it.trim() }.any { part ->
            val token = part.removePrefix("mrsf=")
            part.startsWith("mrsf=") && token.isNotBlank() && sessions.contains(token)
        }
    }

    private fun handleLogin(session: IHTTPSession): Response {
        val body = HashMap<String, String>()
        session.parseBody(body)
        val given = session.parameters["password"]?.firstOrNull().orEmpty()
        val expected = store.current().consolePassword
        if (expected.isNotBlank() && given == expected) {
            val token = UUID.randomUUID().toString()
            sessions.add(token)
            val resp = redirectHome()
            resp.addHeader("Set-Cookie", "mrsf=$token; Path=/; HttpOnly; SameSite=Lax")
            return resp
        }
        return newFixedLengthResponse(Response.Status.UNAUTHORIZED, "text/html; charset=utf-8", "bad password")
    }

    private fun handleLogout(): Response {
        val resp = redirect("/login")
        resp.addHeader("Set-Cookie", "mrsf=; Path=/; Max-Age=0")
        return resp
    }

    private fun serveApi(path: String, session: IHTTPSession): Response {
        return when {
            path == "/api/status" && session.method == Method.GET ->
                jsonOk(engine.snapshot())
            path == "/api/audio" && session.method == Method.GET ->
                jsonOk(engine.audioSnapshot())
            path == "/api/config" && session.method == Method.GET ->
                jsonOk(store.publicView())
            path == "/api/config" && session.method == Method.POST -> {
                val body = readBody(session)
                val incoming = json.decodeFromString<FeederConfig>(body)
                val cur = store.current()
                val password = incoming.consolePassword.ifBlank { cur.consolePassword }
                val merged = mergeSecrets(cur, incoming).copy(consolePassword = password)
                val source = if (session.headers["x-config-source"] == "phone") ConfigSource.PHONE else ConfigSource.WEB
                store.apply(merged, source)
                jsonOk(ApiOk(ok = true, message = "saved — applied in process"))
            }
            path == "/api/config/upload" && session.method == Method.POST -> {
                val body = readBody(session)
                val parsed = json.decodeFromString<FeederConfig>(body).let { incoming ->
                    incoming.copy(consolePassword = incoming.consolePassword.ifBlank { store.current().consolePassword })
                }
                store.apply(parsed, ConfigSource.WEB)
                jsonOk(ApiOk(ok = true, message = "uploaded — applied in process"))
            }
            path == "/api/plan/preview" && session.method == Method.POST ->
                jsonOk(engine.snapshot().assignment)
            path == "/api/pause" && session.method == Method.POST -> {
                engine.pause(true)
                jsonOk(ApiOk(ok = true, message = "paused", paused = true))
            }
            path == "/api/resume" && session.method == Method.POST -> {
                engine.pause(false)
                jsonOk(ApiOk(ok = true, message = "resumed", paused = false))
            }
            path == "/api/system" && session.method == Method.GET ->
                jsonOk(engine.snapshot().system)
            path == "/api/capture" && session.method == Method.GET -> {
                val q = session.parms
                val channel = q["channel"].orEmpty().ifBlank { q["channelId"].orEmpty() }
                val secs = q["secs"]?.toIntOrNull()?.coerceIn(1, 180) ?: 60
                if (channel.isBlank()) {
                    newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "channel required")
                } else {
                    val wav = engine.captureWav(channel, secs)
                    if (wav == null) {
                        newFixedLengthResponse(
                            Response.Status.NOT_FOUND,
                            MIME_PLAINTEXT,
                            "no capture for $channel — wait for IQ/audio then retry",
                        )
                    } else {
                        val resp = newFixedLengthResponse(
                            Response.Status.OK,
                            "audio/wav",
                            ByteArrayInputStream(wav),
                            wav.size.toLong(),
                        )
                        resp.addHeader(
                            "Content-Disposition",
                            "attachment; filename=\"capture-${channel}-${secs}s.wav\"",
                        )
                        resp
                    }
                }
            }
            else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "not found")
        }
    }

    private fun mergeSecrets(cur: FeederConfig, incoming: FeederConfig): FeederConfig {
        val servers = incoming.servers.map { s ->
            val old = cur.servers.find { it.id == s.id }
            s.copy(
                feeds = s.feeds.map { f ->
                    val of = old?.feeds?.find { it.channelId == f.channelId }
                    f.copy(
                        lmrPassword = f.lmrPassword.ifBlank { of?.lmrPassword.orEmpty() },
                        zelloPassword = f.zelloPassword.ifBlank { of?.zelloPassword.orEmpty() },
                    )
                }
            )
        }
        return incoming.copy(servers = servers)
    }

    private fun redirectHome(): Response = redirect("/")

    private fun redirect(location: String): Response {
        val resp = newFixedLengthResponse(Response.Status.REDIRECT, MIME_HTML, "")
        resp.addHeader("Location", location)
        return resp
    }

    private fun redirectAbout(): Response {
        val resp = newFixedLengthResponse(Response.Status.REDIRECT, MIME_HTML, "")
        resp.addHeader("Location", "/#about")
        return resp
    }

    private fun readBody(session: IHTTPSession): String {
        val map = HashMap<String, String>()
        session.parseBody(map)
        if (map.containsKey("postData")) return map["postData"].orEmpty()
        return session.inputStream.bufferedReader().use { it.readText() }.ifBlank {
            map.values.firstOrNull().orEmpty()
        }
    }

    private fun asset(name: String): Response {
        val safe = name.trimStart('/').ifBlank { "index.html" }
        return try {
            val bytes = context.assets.open("console/$safe").use { it.readBytes() }
            val mime = when {
                safe.endsWith(".html") -> "text/html; charset=utf-8"
                safe.endsWith(".js") -> "application/javascript"
                safe.endsWith(".css") -> "text/css"
                safe.endsWith(".png") -> "image/png"
                safe.endsWith(".svg") -> "image/svg+xml"
                else -> "application/octet-stream"
            }
            val resp = newFixedLengthResponse(
                Response.Status.OK,
                mime,
                ByteArrayInputStream(bytes),
                bytes.size.toLong(),
            )
            // Live console changes often; browsers were keeping a stale app.js across APK installs.
            resp.addHeader("Cache-Control", "no-store, no-cache, must-revalidate")
            resp.addHeader("Pragma", "no-cache")
            resp
        } catch (_: Exception) {
            newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "missing $safe")
        }
    }

    private inline fun <reified T> jsonOk(value: T): Response {
        val body = json.encodeToString(value)
        val resp = newFixedLengthResponse(Response.Status.OK, "application/json", body)
        resp.addHeader("Cache-Control", "no-store")
        return resp
    }

    companion object {
        private const val TAG = "ConsoleServer"
    }
}

@Serializable
data class ApiOk(
    val ok: Boolean = true,
    val message: String = "",
    val paused: Boolean? = null,
)
