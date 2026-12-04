package org.bakasu.bakasu.data.kernel

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.bakasu.bakasu.data.shell.KsuCliRepository
import org.bakasu.bakasu.domain.model.BuiltinZygiskConfig
import org.bakasu.bakasu.domain.model.BuiltinZygiskStatus
import org.bakasu.bakasu.domain.model.InjectedZygiskModule
import org.bakasu.bakasu.domain.model.InjectedZygiskProcess
import org.bakasu.bakasu.domain.model.ZygiskImplementationInfo
import org.bakasu.bakasu.domain.model.ZygiskProcess
import org.bakasu.bakasu.domain.model.ZygoteAbiStatus
import org.json.JSONArray
import org.json.JSONObject

class BuiltinZygiskRepository(
    private val ksuCliRepository: KsuCliRepository,
) {
    private companion object {
        const val TAG = "BuiltinZygiskRepository"
    }

    private val mutablePendingSwitchName = MutableStateFlow<String?>(null)
    val pendingSwitchName: StateFlow<String?> = mutablePendingSwitchName.asStateFlow()

    fun updatePendingSwitch(name: String?) {
        mutablePendingSwitchName.value = name
    }

    private fun runZygisk(args: String): String? {
        val result = try {
            ksuCliRepository.getRootShell().newJob()
                .add("${ksuCliRepository.getKsuDaemonPath()} zygisk $args")
                .to(ArrayList(), ArrayList())
                .exec()
        } catch (error: Throwable) {
            Log.w(TAG, "ksud zygisk $args failed", error)
            return null
        }
        if (!result.isSuccess) {
            Log.w(TAG, "ksud zygisk $args failed: ${result.err.joinToString("\n")}")
            return null
        }
        return result.out.joinToString("\n").trim()
    }

    fun status(): BuiltinZygiskStatus? {
        val payload = runZygisk("status") ?: return null
        return runCatching {
            val json = JSONObject(payload.lineSequence().last { it.isNotBlank() })
            BuiltinZygiskStatus(
                enabled = json.optBoolean("enabled"),
                monitorRunning = json.optBoolean("monitor_running"),
                monitorDetached = json.optBoolean("monitor_detached"),
                daemonRunning = json.optBoolean("daemon_running"),
                zygoteInjected = json.optBoolean("zygote_injected"),
                fullyActive = json.optBoolean("fully_active"),
                zygotes = json.optJSONArray("zygotes").toZygoteAbiStatuses(),
                monitor = json.optJSONObject("monitor")?.toZygiskProcess(),
                daemons = json.optJSONArray("daemons").toZygiskProcesses(),
                version = json.optString("version"),
                versionCode = json.optString("version_code"),
            )
        }.getOrElse {
            Log.w(TAG, "cannot parse built-in Zygisk status", it)
            null
        }
    }

    fun config(): BuiltinZygiskConfig? {
        val payload = runZygisk("config get") ?: return null
        return runCatching {
            val json = JSONObject(payload.lineSequence().last { it.isNotBlank() })
            BuiltinZygiskConfig(
                anonymousMemory = json.optString("anonymous_memory") == "1",
                customLinker = json.optString("custom_linker") == "1",
                detachInitAfterBoot = json.optString("detach_init_after_boot") == "1",
                pltEngine = json.optString("plt_engine")
                    .takeIf { it.isNotBlank() }
                    ?: BuiltinZygiskConfig.PLT_ENGINE_YUKIPLT,
            )
        }.getOrElse {
            Log.w(TAG, "cannot parse built-in Zygisk options", it)
            null
        }
    }

    fun setConfig(key: String, value: String): Boolean {
        val quotedKey = ksuCliRepository.shellQuote(key)
        val quotedValue = ksuCliRepository.shellQuote(value)
        return runZygisk("config set $quotedKey $quotedValue") == "true"
    }

    fun injectedModules(): List<InjectedZygiskModule>? {
        val payload = runZygisk("modules") ?: return null
        return runCatching {
            val array = JSONObject(payload.lineSequence().last { it.isNotBlank() })
                .optJSONArray("modules")
                ?: JSONArray()
            (0 until array.length()).map { index ->
                val value = array.getJSONObject(index)
                InjectedZygiskModule(
                    id = value.optString("id"),
                    name = value.optString("name"),
                    version = value.optString("version"),
                    type = value.optString("type"),
                    abi = value.optJSONArray("abi").toStringList(),
                    targets = value.optJSONArray("targets").toStringList(),
                    companion = value.optBoolean("companion"),
                    state = value.optString("state")
                        .takeIf { it.isNotBlank() }
                        ?: InjectedZygiskModule.STATE_UNKNOWN,
                    processes = value.optJSONArray("processes").toInjectedZygiskProcesses(),
                )
            }
        }.getOrElse {
            Log.w(TAG, "cannot parse injected Zygisk modules", it)
            null
        }
    }

    fun implementationInfo(): ZygiskImplementationInfo? {
        val payload = runZygisk("info") ?: return null
        return runCatching {
            val json = JSONObject(payload.lineSequence().last { it.isNotBlank() })
            ZygiskImplementationInfo(
                state = json.optString("state").takeIf { it.isNotBlank() }
                    ?: ZygiskImplementationInfo.STATE_NONE,
                id = json.optString("id"),
                name = json.optString("name"),
                version = json.optString("version"),
                providers = json.optJSONArray("providers").toStringList(),
            )
        }.getOrElse {
            Log.w(TAG, "cannot parse the Zygisk implementation", it)
            null
        }
    }

    fun setEnabled(enabled: Boolean): Boolean = runZygisk(if (enabled) "on" else "off") == "true"

    fun switchImplementation(target: String): Boolean = runZygisk("switch ${ksuCliRepository.shellQuote(target)}") == "true"

    fun rearm(): Boolean = runZygisk("rearm") == "true"

    fun implementationLabel(): String {
        val info = implementationInfo()
        if (
            info != null &&
            info.name.isNotBlank() &&
            info.state in setOf(
                ZygiskImplementationInfo.STATE_RUNNING,
                ZygiskImplementationInfo.STATE_REBOOT,
            )
        ) {
            val label = listOf(info.name, info.version).filter { it.isNotBlank() }.joinToString(" ")
            Log.i(TAG, "Zygisk implement: $label (${info.state})")
            return label
        }
        return ksuCliRepository.getZygiskImplement().also {
            Log.i(TAG, "Zygisk implement fallback: $it")
        }
    }
}

private fun JSONObject.toZygiskProcess(): ZygiskProcess = ZygiskProcess(
    name = optString("name"),
    pid = optInt("pid"),
)

private fun JSONArray?.toZygiskProcesses(): List<ZygiskProcess> {
    if (this == null) return emptyList()
    return (0 until length()).map { getJSONObject(it).toZygiskProcess() }
}

private fun JSONArray?.toZygoteAbiStatuses(): List<ZygoteAbiStatus> {
    if (this == null) return emptyList()
    return (0 until length()).map { index ->
        val value = getJSONObject(index)
        ZygoteAbiStatus(abi = value.optString("abi"), status = value.optString("status"))
    }
}

private fun JSONArray?.toStringList(): List<String> {
    if (this == null) return emptyList()
    return (0 until length()).map { optString(it) }
}

private fun JSONArray?.toInjectedZygiskProcesses(): List<InjectedZygiskProcess> {
    if (this == null) return emptyList()
    return (0 until length()).map {
        val value = getJSONObject(it)
        InjectedZygiskProcess(
            name = value.optString("name"),
            pid = value.optInt("pid"),
            kind = value.optString("kind"),
        )
    }
}
