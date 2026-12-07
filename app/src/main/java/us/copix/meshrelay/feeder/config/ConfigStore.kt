package us.copix.meshrelay.feeder.config

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

enum class ConfigSource(val label: String) {
    EMPTY("empty"),
    PHONE("From phone"),
    WEB("From web"),
    ATLAS("From Atlas"),
    FILE("From file"),
}

class ConfigStore(context: Context) {
    private val appContext = context.applicationContext
    private val file = File(appContext.filesDir, "config.json")
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
        isLenient = true
    }

    private val _config = MutableStateFlow(loadOrEmpty())
    val config: StateFlow<FeederConfig> = _config.asStateFlow()

    private val listeners = CopyOnWriteArrayList<(FeederConfig) -> Unit>()

    fun current(): FeederConfig = _config.value

    fun addListener(listener: (FeederConfig) -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: (FeederConfig) -> Unit) {
        listeners -= listener
    }

    @Synchronized
    fun apply(config: FeederConfig, source: ConfigSource): FeederConfig {
        val stamped = config.copy(
            // Device possession is the console security boundary — never require a login password.
            consolePassword = "",
            configSource = source.label,
            configAppliedAt = System.currentTimeMillis(),
        )
        file.writeText(json.encodeToString(stamped))
        _config.value = stamped
        listeners.forEach { it(stamped) }
        return stamped
    }

    fun applyJson(raw: String, source: ConfigSource): FeederConfig {
        val parsed = json.decodeFromString<FeederConfig>(raw)
        return apply(parsed, source)
    }

    fun publicView(): FeederConfig {
        val c = current()
        return c.copy(
            consolePassword = "",
            servers = c.servers.map { s ->
                s.copy(
                    feeds = s.feeds.map { f ->
                        f.copy(lmrPassword = "", zelloPassword = "")
                    }
                )
            }
        )
    }

    fun exportJson(): String = json.encodeToString(current())

    fun exportPublicJson(): String = json.encodeToString(publicView())

    private fun loadOrEmpty(): FeederConfig {
        if (!file.exists()) return FeederConfig()
        return try {
            json.decodeFromString<FeederConfig>(file.readText()).copy(consolePassword = "")
        } catch (_: Exception) {
            FeederConfig()
        }
    }

    companion object {
        @Volatile private var instance: ConfigStore? = null

        fun get(context: Context): ConfigStore {
            return instance ?: synchronized(this) {
                instance ?: ConfigStore(context).also { instance = it }
            }
        }
    }
}
