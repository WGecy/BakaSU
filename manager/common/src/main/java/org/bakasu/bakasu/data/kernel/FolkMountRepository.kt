package org.bakasu.bakasu.data.kernel

import android.content.Context
import android.os.SystemClock
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.bakasu.bakasu.R
import org.bakasu.bakasu.data.shell.KsuCliRepository
import org.bakasu.bakasu.domain.model.FolkMountMode
import org.bakasu.bakasu.domain.model.FolkMountProvider
import org.bakasu.bakasu.domain.model.FolkMountState
import org.bakasu.bakasu.domain.model.FolkMountStatus
import org.bakasu.bakasu.domain.model.NomountStatus
import org.json.JSONObject

class FolkMountRepository(
    private val ksuCliRepository: KsuCliRepository,
    private val context: Context,
) {
    private class MountBackendAnswer(val provider: FolkMountProvider?, val at: Long)

    private companion object {
        const val MOUNT_BACKEND_CACHE_MS = 5_000L
    }

    private val mutex = Mutex()
    private val mountBackendLock = Any()
    private var mountBackendCache: MountBackendAnswer? = null
    private val mutableState = MutableStateFlow(FolkMountState())
    val state: StateFlow<FolkMountState> = mutableState.asStateFlow()

    suspend fun refresh(): Result<Unit> = mutex.withLock {
        withContext(Dispatchers.IO) { reload() }
    }

    private suspend fun <T> catching(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        Result.failure(error)
    }

    suspend fun setMode(mode: FolkMountMode): Result<Unit> = mutex.withLock {
        withContext(Dispatchers.IO) {
            mutableState.update { it.copy(isWriting = true) }
            val write = catching { execMount("set-mode ${mode.token}").getOrThrow() }
            if (write.isSuccess) invalidateMountBackendCache()
            val refreshed = reload()
            mutableState.update { it.copy(isWriting = false) }
            write.mapCatching { refreshed.getOrThrow() }
        }
    }

    private suspend fun reload(): Result<Unit> = catching {
        val raw = execMount("status --json").getOrThrow()
        val status = parseStatus(raw)
        val nomount = readNomountStatus().getOrNull()
        mutableState.update {
            it.copy(
                status = status,
                nomountStatus = nomount ?: it.nomountStatus,
                nomountReadError = nomount == null,
                isLoading = false,
                isWriting = false,
                readFailed = false,
                error = null,
            )
        }
    }.onFailure { error ->
        mutableState.update {
            it.copy(
                isLoading = false,
                isWriting = false,
                readFailed = true,
                nomountReadError = true,
                error = error.message ?: error.toString(),
            )
        }
    }

    private fun execKsudResult(args: String): Shell.Result = ksuCliRepository.getRootShell().newJob()
        .add("${ksuCliRepository.getKsuDaemonPath()} $args")
        .to(ArrayList<String>(), ArrayList<String>())
        .exec()

    private suspend fun execMount(args: String): Result<String> = withContext(Dispatchers.IO) {
        catching {
            val result = execKsudResult("mount $args")
            if (!result.isSuccess) {
                throw IllegalStateException(
                    (result.err + result.out).joinToString("\n").trim()
                        .ifBlank { "mount $args failed" },
                )
            }
            result.out.joinToString("\n")
        }
    }

    private fun invalidateMountBackendCache() {
        synchronized(mountBackendLock) { mountBackendCache = null }
    }

    fun getMountProvider(): FolkMountProvider? {
        val now = SystemClock.elapsedRealtime()
        synchronized(mountBackendLock) {
            mountBackendCache?.takeIf { now - it.at < MOUNT_BACKEND_CACHE_MS }?.let { return it.provider }
        }
        val provider = runCatching {
            val raw = ksuCliRepository.runCmd(
                ksuCliRepository.getRootShell(),
                "${ksuCliRepository.getKsuDaemonPath()} mount status --json",
            )
            val payload = raw.lineSequence().firstOrNull { it.trimStart().startsWith("{") }
            FolkMountStatus.fromJson(JSONObject(payload ?: return@runCatching null)).effectiveProvider
        }.getOrNull()
        synchronized(mountBackendLock) { mountBackendCache = MountBackendAnswer(provider, now) }
        return provider
    }

    fun isBuiltInMountEngine(): Boolean = when (getMountProvider()) {
        FolkMountProvider.BUILTIN, FolkMountProvider.NOMOUNT -> true
        FolkMountProvider.METAMODULE, FolkMountProvider.NONE, null -> false
    }

    private suspend fun readNomountStatus(): Result<NomountStatus> = catching {
        val result = execKsudResult("nomount status --json")
        check(result.isSuccess) { "ksud nomount status failed (exit ${result.code})" }
        val payload = result.out.firstOrNull { it.isNotBlank() }
            ?: error("ksud nomount status returned no payload")
        NomountStatus.fromJson(JSONObject(payload))
    }

    suspend fun setNomountIsolated(enabled: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        catching {
            val state = if (enabled) "on" else "off"
            check(ksuCliRepository.execKsud("nomount uid isolated $state", true)) {
                "ksud nomount uid isolated $state failed"
            }
        }
    }

    suspend fun injectNomountRules(): Result<Unit> = withContext(Dispatchers.IO) {
        catching {
            check(ksuCliRepository.execKsud("nomount inject", true)) { "ksud nomount inject failed" }
        }
    }

    suspend fun clearNomountRules(): Result<Unit> = withContext(Dispatchers.IO) {
        catching {
            check(ksuCliRepository.execKsud("nomount clear", true)) { "ksud nomount clear failed" }
        }
    }

    suspend fun clearNomountEverything(): Result<Unit> = clearNomountRules().mapCatching {
        setNomountUids(emptyList()).getOrThrow()
    }

    suspend fun setNomountUids(uids: List<Int>): Result<Unit> = withContext(Dispatchers.IO) {
        catching {
            val list = uids.distinct().sorted().joinToString(" ")
            val command = if (list.isEmpty()) "nomount uid set" else "nomount uid set $list"
            check(ksuCliRepository.execKsud(command, true)) { "ksud nomount uid set failed" }
        }
    }

    suspend fun hotLoadNomountModule(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        catching {
            check(
                ksuCliRepository.execKsud(
                    "nomount hot-load ${ksuCliRepository.shellQuote(id)}",
                    true,
                ),
            ) { "ksud nomount hot-load failed" }
        }
    }

    suspend fun hotUnloadNomountModule(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        catching {
            check(
                ksuCliRepository.execKsud(
                    "nomount hot-unload ${ksuCliRepository.shellQuote(id)}",
                    true,
                ),
            ) { "ksud nomount hot-unload failed" }
        }
    }

    private fun parseStatus(raw: String): FolkMountStatus {
        val trimmed = raw.trim()
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start < 0 || end <= start) {
            throw IllegalStateException(
                trimmed.ifBlank { context.getString(R.string.folk_mount_no_data) },
            )
        }
        val json = runCatching { JSONObject(trimmed.substring(start, end + 1)) }.getOrNull()
            ?: throw IllegalStateException(context.getString(R.string.folk_mount_no_data))

        val schema = if (json.has("schema_version") && !json.isNull("schema_version")) {
            json.optInt("schema_version", -1)
        } else {
            -1
        }
        if (schema !in FolkMountStatus.OLDEST_SCHEMA_VERSION..FolkMountStatus.SCHEMA_VERSION) {
            throw IllegalStateException(
                context.getString(R.string.folk_mount_unsupported_schema, schema),
            )
        }
        return runCatching { FolkMountStatus.fromJson(json) }.getOrElse { error ->
            val message = error.message.orEmpty()
            throw IllegalStateException(
                if (message.contains("configured_mode")) {
                    context.getString(R.string.folk_mount_no_mode)
                } else {
                    message.takeIf { it.isNotBlank() }
                        ?: context.getString(R.string.folk_mount_no_data)
                },
            )
        }
    }
}
