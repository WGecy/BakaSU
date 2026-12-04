package org.bakasu.bakasu.ui.viewmodel

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.bakasu.bakasu.R
import org.bakasu.bakasu.data.kernel.FolkMountRepository
import org.bakasu.bakasu.data.packageinfo.InstalledPackageRepository
import org.bakasu.bakasu.data.profile.ProfileRepository
import org.bakasu.bakasu.domain.model.FolkMountMode
import org.bakasu.bakasu.domain.model.FolkMountStatus
import org.bakasu.bakasu.domain.model.NomountStatus

/** One row of the exclusion picker. */
@Immutable
data class ExclusionApp(
    val uid: Int,
    val label: String,
    val packageName: String,
    val isSystem: Boolean,
    val firstInstallTime: Long = 0L,
    val lastUpdateTime: Long = 0L,
    val appCount: Int = 1,
)

/** Sort keys the exclusion picker offers. */
enum class ExclusionSortType(@param:StringRes val displayNameRes: Int) {
    NAME(R.string.sort_by_name),
    PACKAGE_NAME(R.string.sort_by_package_name),
    INSTALL_TIME(R.string.sort_by_install_time),
    UPDATE_TIME(R.string.sort_by_update_time),
}

@Immutable
data class NomountUiState(
    val isLoading: Boolean = true,
    val isWriting: Boolean = false,
    val status: NomountStatus? = null,
    val folkMountStatus: FolkMountStatus? = null,
    val readError: Boolean = false,
    val actionError: Boolean = false,
    val exclusionsSaved: Boolean = false,
    val apps: List<ExclusionApp> = emptyList(),
    val appsLoading: Boolean = true,
    val showSystemApps: Boolean = false,
)

class NomountViewModel(
    private val folkMountRepository: FolkMountRepository,
    private val installedPackageRepository: InstalledPackageRepository,
    private val profileRepository: ProfileRepository,
) : ViewModel() {
    private val mutableState = MutableStateFlow(NomountUiState())
    val uiState: StateFlow<NomountUiState> = mutableState.asStateFlow()
    private var appsJob: Job? = null

    init {
        refresh()
    }

    fun refresh() {
        if (mutableState.value.isWriting) return
        mutableState.update { it.copy(isLoading = true, actionError = false) }
        viewModelScope.launch { refreshStatuses() }
    }

    fun enableNomount() {
        if (mutableState.value.isWriting) return
        mutableState.update { it.copy(isWriting = true, actionError = false) }
        viewModelScope.launch {
            val result = folkMountRepository.setMode(FolkMountMode.NOMOUNT)
            refreshStatuses(actionError = result.isFailure)
        }
    }

    private suspend fun refreshStatuses(actionError: Boolean? = null) {
        val statusResult = folkMountRepository.getNomountStatus()
        folkMountRepository.refresh()
        val mountStatus = folkMountRepository.state.value.status
        mutableState.update {
            it.copy(
                isLoading = false,
                isWriting = false,
                status = statusResult.getOrNull() ?: it.status,
                folkMountStatus = mountStatus ?: it.folkMountStatus,
                readError = statusResult.isFailure,
                actionError = actionError ?: it.actionError,
            )
        }
    }

    fun injectRules() = runAction { folkMountRepository.injectNomountRules() }

    fun clearRules() = runAction { folkMountRepository.clearNomountRules() }

    fun clearEverything() = runAction { folkMountRepository.clearNomountEverything() }

    fun setIsolated(enabled: Boolean) = runAction { folkMountRepository.setNomountIsolated(enabled) }

    fun hotLoad(id: String) = runAction { folkMountRepository.hotLoadNomountModule(id) }

    fun hotUnload(id: String) = runAction { folkMountRepository.hotUnloadNomountModule(id) }

    fun setSkip(id: String, skip: Boolean) = runAction {
        folkMountRepository.setModuleSkip(id, skip).also { result ->
            if (result.isSuccess) folkMountRepository.injectNomountRules()
        }
    }

    fun setShowSystemApps(show: Boolean) {
        mutableState.update { it.copy(showSystemApps = show) }
    }

    /** Load the installed apps so the exclusion picker can offer them. */
    fun loadApps(force: Boolean = false) {
        if (appsJob?.isActive == true) return
        if (!force && mutableState.value.apps.isNotEmpty()) return
        mutableState.update { it.copy(appsLoading = true) }
        appsJob = viewModelScope.launch {
            val apps = runCatching { loadExclusionApps() }.getOrElse { emptyList() }
            mutableState.update {
                it.copy(
                    apps = if (apps.isNotEmpty()) apps else it.apps,
                    appsLoading = false,
                    actionError = apps.isEmpty() || it.actionError,
                )
            }
        }
    }

    /** Refresh both the driver status and the installed-app list. */
    fun refreshAll() {
        refresh()
        loadApps(force = true)
    }

    fun saveExclusions(uids: List<Int>) = runAction(savingExclusions = true) {
        folkMountRepository.setNomountUids(uids)
    }

    fun consumeExclusionsSaved() {
        mutableState.update { it.copy(exclusionsSaved = false) }
    }

    fun clearExclusions() = runAction { folkMountRepository.setNomountUids(emptyList()) }

    suspend fun profileExcludedUids(includeSystem: Boolean): List<Int> = withContext(Dispatchers.IO) {
        mutableState.value.apps
            .filter { app ->
                (includeSystem || !app.isSystem) &&
                    runCatching { profileRepository.uidShouldUmount(app.uid) }
                        .getOrDefault(false)
            }
            .map { app -> app.uid }
    }

    private fun runAction(savingExclusions: Boolean = false, block: suspend () -> Result<Unit>) {
        if (mutableState.value.isWriting) return
        mutableState.update { it.copy(isWriting = true, actionError = false, exclusionsSaved = false) }
        viewModelScope.launch {
            val result = block()
            // Re-read instead of assuming the action produced the state we asked
            // for: the kernel may have refused part of it.
            val refreshed = folkMountRepository.getNomountStatus()
            mutableState.update {
                it.copy(
                    isWriting = false,
                    actionError = result.isFailure,
                    exclusionsSaved = savingExclusions && result.isSuccess,
                    status = refreshed.getOrNull() ?: it.status,
                    readError = refreshed.isFailure,
                )
            }
        }
    }

    private suspend fun loadExclusionApps(): List<ExclusionApp> = withContext(Dispatchers.IO) {
        val cached = installedPackageRepository.packages.value
        val packages = if (cached.isEmpty()) {
            installedPackageRepository.refresh()
            installedPackageRepository.packages.value
        } else {
            cached
        }
        packages
            .groupBy { it.uid }
            .map { (uid, group) ->
                val primary = group.first()
                ExclusionApp(
                    uid = uid,
                    label = primary.appLabel.ifBlank { primary.packageName },
                    packageName = primary.packageName,
                    isSystem = group.any { it.isSystem },
                    firstInstallTime = primary.firstInstallTime,
                    lastUpdateTime = primary.lastUpdateTime,
                    appCount = group.size,
                )
            }
            .sortedBy { it.label.lowercase() }
    }
}

internal fun shouldShowNomountSetup(
    status: NomountStatus?,
    mount: FolkMountStatus?,
): Boolean = mount != null &&
    status != null &&
    status.deferredTo == null &&
    (mount.configuredMode != FolkMountMode.NOMOUNT || mount.shouldWrite(FolkMountMode.NOMOUNT))
