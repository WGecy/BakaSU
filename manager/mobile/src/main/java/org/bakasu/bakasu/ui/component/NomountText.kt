package org.bakasu.bakasu.ui.component

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import org.bakasu.bakasu.R
import org.bakasu.bakasu.domain.model.FolkMountStatus
import org.bakasu.bakasu.domain.model.NomountDriverState
import org.bakasu.bakasu.domain.model.NomountStatus

@Composable
fun nomountDriverStateLabel(state: NomountDriverState): String = stringResource(
    when (state) {
        NomountDriverState.ABSENT -> R.string.nomount_driver_absent
        NomountDriverState.OUTDATED -> R.string.nomount_driver_outdated
        NomountDriverState.READY -> R.string.nomount_driver_ready
    },
)

@Composable
fun nomountUnavailableReason(status: NomountStatus): String? {
    val detail = status.unavailableDetail.orEmpty()
    return when (status.unavailableCode) {
        "no_asset_for_kmi" -> stringResource(R.string.nomount_unavailable_no_asset, detail)
        "outdated" -> stringResource(R.string.nomount_unavailable_outdated, detail)
        "not_loaded" -> stringResource(R.string.nomount_unavailable_not_loaded)
        "unknown_kmi" -> stringResource(R.string.nomount_unavailable_unknown_kmi)
        else -> null
    }
}

@Composable
fun folkMountWarningText(status: FolkMountStatus): String? {
    val code = status.bootWarningCode ?: return status.bootWarning
    val res = when (code) {
        "nomount_ui_fallback" -> R.string.settings_folk_mount_nomount_ui_fallback
        "nomount_ui_unconfirmed" -> R.string.settings_folk_mount_nomount_ui_unconfirmed
        "nomount_driver_unavailable" -> R.string.settings_folk_mount_nomount_unavailable_hint
        "mount_step_interrupted" -> R.string.settings_folk_mount_step_interrupted
        "mount_full_reboot_required" -> R.string.settings_folk_mount_full_reboot_required
        else -> return status.bootWarning
    }
    return stringResource(res)
}
