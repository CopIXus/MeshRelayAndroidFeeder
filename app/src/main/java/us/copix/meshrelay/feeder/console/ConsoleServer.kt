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

/**
 * Local console for the phone UI and LAN browsers.
 * No login — physical access to the device (and LAN reachability) is the security boundary.
 */
class ConsoleServer(
    private val context: Context,
    private val engine: FeederEngine,
    port: Int = 8820,
) : NanoHTTPD(port) {
    private val store = ConfigStore.get(context)
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    override fun serve(session: IHTTPSession): Response {
        val path = session.uri.substringBefore('?')
        return try {
            when {
                path.startsWith("/api/") -> serveApi(path, session)
                path.startsWith("/assets/") -> asset(path.removePrefix("/assets/"))
                path == "/about" -> redirectAbout()
                path == "/login" || path == "/logout" -> redirectHome()
                path == "/" || path.isEmpty() -> asset("index.html")
                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "not found")
            }
        } catch (e: Exception) {
            Log.e(TAG, "serve error", e)
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, e.message)
        }
    }

    private fun serveApi(path: String, session: IHTTPSession): Response {
        return when {
            path == "/api/status" && session.method == Method.GET ->
                jsonOk(engine.snapshot())
            path == "/api/config" && session.method == Method.GET ->
                jsonOk(store.publicView())
            path == "/api/config" && session.method == Method.POST -> {
                val body = readBody(session)
                val incoming = json.decodeFromString<FeederConfig>(body)
                val cur = store.current()
                val merged = mergeSecrets(cur, incoming).copy(consolePassword = "")
                val source = if (session.headers["x-config-source"] == "phone") ConfigSource.PHONE else ConfigSource.WEB
                store.apply(merged, source)
                jsonOk(ApiOk(ok = true, message = "saved — applied in process"))
            }
            path == "/api/config/upload" && session.method == Method.POST -> {
                val body = readBody(session)
                val parsed = json.decodeFromString<FeederConfig>(body).copy(consolePassword = "")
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
        return incoming.copy(consolePassword = "", servers = servers)
    }

    private fun redirectHome(): Response {
        val resp = newFixedLengthResponse(Response.Status.REDIRECT, MIME_HTML, "")
        resp.addHeader("Location", "/")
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
            newFixedLengthResponse(Response.Status.OK, mime, ByteArrayInputStream(bytes), bytes.size.toLong())
        } catch (_: Exception) {
            newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "missing $safe")
        }
    }

    private inline fun <reified T> jsonOk(value: T): Response {
        val body = json.encodeToString(value)
        return newFixedLengthResponse(Response.Status.OK, "application/json", body)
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
