package org.qaqrevival.amr.ui

import kotlinx.coroutines.flow.StateFlow
import org.qaqrevival.amr.engine.HealthReport
import org.qaqrevival.amr.library.BackupPlace
import org.qaqrevival.amr.library.ChangeHistory
import org.qaqrevival.amr.library.Preset
import org.qaqrevival.amr.library.PresetItem
import org.qaqrevival.amr.library.RotationPool
import org.qaqrevival.amr.library.StorageReport
import org.qaqrevival.amr.library.UsageLog
import org.qaqrevival.amr.transfer.TransferState
import org.qaqrevival.amr.work.GateState
import org.qaqrevival.amr.work.OperationProgress

/** How a preset leaves the app: as text, as a small file, or with the versions it uses. */
enum class ShareForm { TEXT, FILE, MODS }

/** The part of [AmrController] that works on the choices and the library as a whole. */
interface LibraryTools {
    // ---- presets -------------------------------------------------------------------------------
    val presets: StateFlow<List<Preset>>
    /** Saves [items] as a preset and returns its id. */
    suspend fun createPreset(name: String, only: Boolean, items: List<PresetItem>): String
    fun changePreset(id: String, change: (Preset) -> Preset)
    fun movePreset(id: String, step: Int)
    fun deletePreset(id: String)
    /** [Preset.ORIGINAL] gives every part the game's own. */
    fun usePreset(id: String)
    /** Adds the presets [text] holds; 0 when it holds none. */
    suspend fun readPresets(text: String): Int
    fun pickPresets()
    fun sharePreset(id: String, form: ShareForm)
    /** What was last copied, asked for when the user wants to paste. */
    fun copied(): String

    // ---- rotation ------------------------------------------------------------------------------
    val rotations: StateFlow<List<RotationPool>>
    /** Saves the pool of its part; one without choices ends the rotation. */
    fun setRotation(pool: RotationPool)
    fun rotateNow(part: String)

    // ---- history -------------------------------------------------------------------------------
    val history: StateFlow<ChangeHistory>
    val usage: StateFlow<UsageLog>
    /** Goes back to the choices before the change [id]. */
    fun undo(id: String)
    /** Has exactly these versions in use, as far as they are still in the library. */
    fun goBackTo(chosen: List<String>)

    // ---- versions ------------------------------------------------------------------------------
    suspend fun describe(id: String, author: String, note: String, labels: List<String>, link: String)
    fun pin(id: String, pinned: Boolean)
    /** An archive of these versions: handed to another app, or saved where the user says. */
    fun export(ids: List<String>, share: Boolean)

    // ---- health --------------------------------------------------------------------------------
    /** The last check of the whole library against the game. */
    val health: StateFlow<HealthReport?>
    val healthProgress: StateFlow<OperationProgress?>
    fun checkHealth()
    fun stopHealth()

    // ---- storage -------------------------------------------------------------------------------
    suspend fun storage(): StorageReport
    suspend fun clearCache()
    val backup: StateFlow<BackupPlace>
    /** Backs up into the folder used last, or asks for one the first time or when [elsewhere]. */
    fun backUp(elsewhere: Boolean = false)
    fun restoreBackup()

    // ---- while the game runs -------------------------------------------------------------------
    val gate: StateFlow<GateState>
    /** Closes the game and writes what waits, or leaves it waiting until the game is closed. */
    fun answerGate(close: Boolean)

    // ---- transfer ------------------------------------------------------------------------------
    val transfer: StateFlow<TransferState>
    fun openTransfer()
    fun closeTransfer()
    fun allowTransfer()
}
