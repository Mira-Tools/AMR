package org.qaqrevival.amr.privileged

import androidx.annotation.StringRes
import org.qaqrevival.amr.R

enum class AccessMode(val label: String) {
    ROOT("Root"),
    PORTER("Porter"),
    // ShizukuProvider also receives Sui. Keep the existing preference key for both.
    SHIZUKU("Shizuku"),
}

sealed interface AccessState {
    data object Idle : AccessState
    data class Connecting(val mode: AccessMode, val label: String = mode.label) : AccessState
    data class Ready(val mode: AccessMode, val uid: Int, val label: String = mode.label) : AccessState {
        val identity: String get() = if (uid == 0) "root" else if (uid == 2000) "shell" else "uid $uid"
    }
    data class NeedsPermission(val mode: AccessMode, val label: String = mode.label) : AccessState
    data class Unavailable(val mode: AccessMode, val reason: String, val label: String = mode.label) : AccessState
}

/** Try a saved choice first. A working manager should never need a probe for su. */
internal fun accessOrder(
    fixed: AccessMode?,
    last: AccessMode?,
    shizuku: () -> ShizukuStatus,
    rootLikely: () -> Boolean,
    porter: PorterStatus,
): Sequence<AccessMode> = sequence {
    if (fixed != null) {
        yield(fixed)
        return@sequence
    }
    if (last != null) yield(last)
    val otherPorter = porter.takeUnless { last == AccessMode.PORTER }
    if (otherPorter == PorterStatus.GRANTED) yield(AccessMode.PORTER)
    val otherShizuku = if (last == AccessMode.SHIZUKU) null else shizuku()
    if (otherShizuku?.granted == true) yield(AccessMode.SHIZUKU)
    if (last != AccessMode.ROOT && rootLikely()) yield(AccessMode.ROOT)
    if (otherPorter == PorterStatus.NEEDS_PERMISSION) yield(AccessMode.PORTER)
    if (otherShizuku?.running == true && !otherShizuku.granted) yield(AccessMode.SHIZUKU)
}.ifEmpty {
    // With nothing running, report the installed manager's setup instructions.
    sequenceOf(if (porter == PorterStatus.MISSING) AccessMode.SHIZUKU else AccessMode.PORTER)
}

enum class PorterStatus(@StringRes val hint: Int) {
    MISSING(R.string.access_porter_missing),
    UNRECOGNIZED(R.string.access_porter_unrecognized),
    STOPPED(R.string.access_porter_stopped),
    UPDATE_PORTER(R.string.access_porter_update),
    UPDATE_AMR(R.string.access_porter_update_amr),
    BLOCKED(R.string.access_porter_blocked),
    NEEDS_PERMISSION(R.string.access_porter_ungranted),
    GRANTED(R.string.access_porter_ready),
}

data class ShizukuStatus(
    val installed: Boolean, val running: Boolean, val granted: Boolean, val version: Int,
    val label: String = "Shizuku",
)

/** @param owner uid that owns the file, or -1 when that is not known. */
data class RemoteEntry(
    val name: String, val path: String, val isDirectory: Boolean, val size: Long, val modified: Long,
    val owner: Int = -1, val identity: String? = null,
)
