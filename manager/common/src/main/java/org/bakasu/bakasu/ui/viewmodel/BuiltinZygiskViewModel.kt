package org.bakasu.bakasu.ui.viewmodel

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.bakasu.bakasu.R
import org.bakasu.bakasu.data.kernel.BuiltinZygiskRepository
import org.bakasu.bakasu.data.module.ModuleRepository
import org.bakasu.bakasu.domain.model.BuiltinZygiskConfig
import org.bakasu.bakasu.domain.model.BuiltinZygiskStatus
import org.bakasu.bakasu.domain.model.InjectedZygiskModule
import org.bakasu.bakasu.domain.model.InstalledModule
import org.bakasu.bakasu.domain.model.ZygiskImplementationInfo
import org.bakasu.bakasu.domain.usecase.RebootUseCase

@Immutable
data class BuiltinZygiskUiState(
    val isLoading: Boolean = true,
    val isBusy: Boolean = false,
    val readFailed: Boolean = false,
    val status: BuiltinZygiskStatus = BuiltinZygiskStatus(),
    val implementation: ZygiskImplementationInfo = ZygiskImplementationInfo(),
    val config: BuiltinZygiskConfig = BuiltinZygiskConfig(),
    val injectedModules: List<InjectedZygiskModule> = emptyList(),
    val providerModules: List<InstalledModule> = emptyList(),
)

sealed interface BuiltinZygiskUiEvent {
    data class Message(val message: String) : BuiltinZygiskUiEvent
}

class BuiltinZygiskViewModel(
    private val context: Context,
    private val builtinZygiskRepository: BuiltinZygiskRepository,
    private val moduleRepository: ModuleRepository,
    private val rebootUseCase: RebootUseCase,
    /** Owns the handover, which must outlive [viewModelScope] while ksud is still switching. */
    private val applicationScope: CoroutineScope,
) : ViewModel() {
    private val mutableState = MutableStateFlow(BuiltinZygiskUiState())
    val uiState: StateFlow<BuiltinZygiskUiState> = mutableState.asStateFlow()

    private val mutableEvents = MutableSharedFlow<BuiltinZygiskUiEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<BuiltinZygiskUiEvent> = mutableEvents.asSharedFlow()
    val pendingSwitchName: StateFlow<String?> = builtinZygiskRepository.pendingSwitchName

    private var switchJob: Deferred<Boolean>? = null
    private var reloadJob: Job? = null
    private val reloadMutex = Mutex()

    init {
        refresh()
    }

    fun refresh() {
        if (mutableState.value.isBusy || reloadJob?.isActive == true) return
        mutableState.update { it.copy(isLoading = true) }
        reloadJob = viewModelScope.launch {
            try {
                reload()
            } finally {
                mutableState.update { it.copy(isLoading = false) }
            }
        }
    }

    private fun launchAction(block: suspend () -> Unit) {
        if (mutableState.value.isBusy || reloadJob?.isActive == true) return
        mutableState.update { it.copy(isBusy = true) }
        viewModelScope.launch {
            try {
                block()
            } finally {
                mutableState.update { it.copy(isBusy = false) }
                refresh()
            }
        }
    }

    fun rearm() = launchAction {
        val ok = withContext(Dispatchers.IO) { builtinZygiskRepository.rearm() }
        if (!ok) {
            mutableEvents.emit(BuiltinZygiskUiEvent.Message(context.getString(R.string.builtin_zygisk_rearm_failed)))
        }
    }

    fun setEnabled(enabled: Boolean) = launchAction {
        val ok = withContext(Dispatchers.IO) { builtinZygiskRepository.setEnabled(enabled) }
        if (!ok) {
            mutableEvents.emit(BuiltinZygiskUiEvent.Message(context.getString(R.string.builtin_zygisk_toggle_failed)))
        }
    }

    fun setOption(key: String, value: String) {
        val current = with(mutableState.value.config) {
            when (key) {
                OPTION_ANONYMOUS_MEMORY -> if (anonymousMemory) "1" else "0"
                OPTION_CUSTOM_LINKER -> if (customLinker) "1" else "0"
                OPTION_DETACH_INIT_AFTER_BOOT -> if (detachInitAfterBoot) "1" else "0"
                OPTION_PLT_ENGINE -> pltEngine
                else -> ""
            }
        }
        if (current == value) return
        launchAction {
            val ok = withContext(Dispatchers.IO) { builtinZygiskRepository.setConfig(key, value) }
            if (!ok) {
                mutableEvents.emit(BuiltinZygiskUiEvent.Message(context.getString(R.string.builtin_zygisk_option_failed)))
            }
        }
    }

    fun switchTo(target: String, targetName: String) {
        if (mutableState.value.isBusy || switchJob?.isActive == true) return
        mutableState.update { it.copy(isBusy = true) }
        val job = applicationScope.async {
            val ok = try {
                withContext(Dispatchers.IO) { builtinZygiskRepository.switchImplementation(target) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                false
            }
            if (ok) builtinZygiskRepository.updatePendingSwitch(targetName)
            mutableState.update { it.copy(isBusy = false) }
            ok
        }
        switchJob = job
        viewModelScope.launch {
            if (!job.await()) {
                mutableEvents.tryEmit(BuiltinZygiskUiEvent.Message(context.getString(R.string.builtin_zygisk_switch_failed_message)))
            }
            refresh()
        }
    }

    fun clearPendingSwitch() {
        builtinZygiskRepository.updatePendingSwitch(null)
    }

    fun restartAfterSwitch() {
        clearPendingSwitch()
        val job = switchJob
        applicationScope.launch {
            if (job == null || job.await()) {
                withContext(Dispatchers.IO) { rebootUseCase("soft_reboot") }
            }
        }
    }

    private suspend fun reload() = reloadMutex.withLock {
        withContext(Dispatchers.IO) {
            val status = builtinZygiskRepository.status()
            val implementation = builtinZygiskRepository.implementationInfo()
            val config = builtinZygiskRepository.config()
            val injectedModules = builtinZygiskRepository.injectedModules()
            val modules = runCatching { moduleRepository.queryModules() }
                .getOrElse { moduleRepository.installedModules.value.modules }
            val providerModules = modules
                .filter { (it.zygisk || it.suppressedByBuiltin) && it.enabled && !it.remove }
                .sortedBy { it.name }
            val readFailed = status == null || implementation == null || config == null || injectedModules == null
            mutableState.update { current ->
                current.copy(
                    status = status ?: current.status,
                    implementation = implementation ?: current.implementation,
                    config = config ?: current.config,
                    injectedModules = injectedModules ?: current.injectedModules,
                    providerModules = providerModules,
                    readFailed = readFailed,
                )
            }
        }
    }

    companion object {
        const val OPTION_ANONYMOUS_MEMORY = "anonymous_memory"
        const val OPTION_CUSTOM_LINKER = "custom_linker"
        const val OPTION_DETACH_INIT_AFTER_BOOT = "detach_init_after_boot"
        const val OPTION_PLT_ENGINE = "plt_engine"
    }
}
