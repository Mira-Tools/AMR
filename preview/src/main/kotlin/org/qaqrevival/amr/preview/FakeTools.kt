package org.qaqrevival.amr.preview

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.qaqrevival.amr.core.newId
import org.qaqrevival.amr.engine.Health
import org.qaqrevival.amr.engine.HealthReport
import org.qaqrevival.amr.engine.HealthResult
import org.qaqrevival.amr.library.BackupPlace
import org.qaqrevival.amr.library.ChangeCause
import org.qaqrevival.amr.library.ChangeHistory
import org.qaqrevival.amr.library.ChangeKind
import org.qaqrevival.amr.library.ContentTypes
import org.qaqrevival.amr.library.Preset
import org.qaqrevival.amr.library.PresetExchange
import org.qaqrevival.amr.library.PresetFormatException
import org.qaqrevival.amr.library.PresetItem
import org.qaqrevival.amr.library.PresetLookup
import org.qaqrevival.amr.library.RotateAt
import org.qaqrevival.amr.library.RotationChoice
import org.qaqrevival.amr.library.RotationPool
import org.qaqrevival.amr.library.StorageReport
import org.qaqrevival.amr.library.TimeRule
import org.qaqrevival.amr.library.UsageLog
import org.qaqrevival.amr.library.changesTo
import org.qaqrevival.amr.library.drawRotation
import org.qaqrevival.amr.library.partSlots
import org.qaqrevival.amr.library.partialItems
import org.qaqrevival.amr.library.presetItems
import org.qaqrevival.amr.library.rotationChanges
import org.qaqrevival.amr.library.token
import org.qaqrevival.amr.transfer.ReceivedFile
import org.qaqrevival.amr.transfer.TransferPhase
import org.qaqrevival.amr.transfer.TransferState
import org.qaqrevival.amr.ui.LibraryTools
import org.qaqrevival.amr.ui.ShareForm
import org.qaqrevival.amr.work.GateState
import org.qaqrevival.amr.work.OperationProgress

/** The tools of the library over the sample data. They work on it in memory; nothing leaves the window. */
class FakeTools(private val controller: FakeController, private val scope: CoroutineScope) : LibraryTools {
    private val now = 1_797_700_000_000L
    private fun mods() = controller.mods.value

    private fun samplePresets(): List<Preset> {
        val used = mods().filter { it.inUse }
        if (used.isEmpty()) return emptyList()
        val others = mods().filter { !it.inUse && it.canUse }.distinctBy { it.info.file.logical }.take(9)
        val gone = PresetItem(listOf("chararts/char_350_surtr.ab|art:char_350_surtr_2"), name = "史尔特尔 夏日重绘", author = "Kuro", link = "https://example.org/mods/1", file = "0".repeat(40))
        return listOf(
            Preset("p1", "日常", items = presetItems(used), createdAt = now, updatedAt = now),
            Preset("p2", "夏日", items = presetItems(others) + gone, createdAt = now, updatedAt = now),
            Preset("p3", "阿米娅一套", only = true, items = partialItems(mods().filter { "char_002_amiya" in it.info.characters }), createdAt = now, updatedAt = now),
        )
    }

    override val presets = MutableStateFlow(samplePresets())
    override suspend fun createPreset(name: String, only: Boolean, items: List<PresetItem>): String {
        val preset = Preset(newId(), name, only = only, items = items, createdAt = now, updatedAt = now)
        presets.update { it + preset }
        return preset.id
    }
    override fun changePreset(id: String, change: (Preset) -> Preset) = presets.update { list -> list.map { if (it.id == id) change(it) else it } }
    override fun movePreset(id: String, step: Int) = presets.update { list ->
        val at = list.indexOfFirst { it.id == id }
        list.toMutableList().apply { add((at + step).coerceIn(0, size - 1), removeAt(at)) }
    }
    override fun deletePreset(id: String) = presets.update { list -> list.filter { it.id != id } }
    override fun usePreset(id: String) {
        val preset = presets.value.firstOrNull { it.id == id } ?: Preset(Preset.ORIGINAL, "")
        val plan = PresetLookup(mods()).plan(preset)
        controller.choose(plan.use, plan.drop, ChangeCause(if (id == Preset.ORIGINAL) ChangeKind.RESTORE else ChangeKind.PRESET, preset.name))
    }
    override suspend fun readPresets(text: String): Int = try {
        val read = PresetExchange.read(text)
        presets.update { it + read }
        read.size
    } catch (_: PresetFormatException) {
        0
    }
    override fun pickPresets() = Unit
    override fun sharePreset(id: String, form: ShareForm) {
        presets.value.firstOrNull { it.id == id }?.let { println(PresetExchange.file(listOf(it), "preview", "")) }
    }
    override fun copied(): String = presets.value.firstOrNull()?.let { PresetExchange.code(listOf(it)) }.orEmpty()

    override val rotations = MutableStateFlow(
        partSlots(mods()).filter { it.offers.size > 1 }.take(3).mapIndexed { i, slot ->
            RotationPool(slot.ref.token, listOf(RotationChoice(RotationPool.ORIGINAL)) + slot.offers.mapIndexed { n, mod -> RotationChoice(mod.id, TimeRule(18, 6, setOf(6, 7)).takeIf { n == 0 }) },
                at = RotateAt.entries[i], hours = 24, on = i != 2)
        },
    )
    override fun setRotation(pool: RotationPool) = rotations.update { list -> list.filter { it.part != pool.part } + listOfNotNull(pool.takeIf { it.choices.isNotEmpty() }) }
    override fun rotateNow(part: String) {
        val pool = rotations.value.firstOrNull { it.part == part } ?: return
        val draws = drawRotation(listOf(pool), java.time.LocalDateTime.now(), kotlin.random.Random.Default,
            current = { mods().firstOrNull { mod -> mod.inUse && mod.info.slots.any { it.token == part } }?.id ?: RotationPool.ORIGINAL }, batch = { null }, usable = { _, _ -> true })
        val (use, drop) = rotationChanges(draws, mods(), presets.value)
        controller.choose(use, drop, ChangeCause(ChangeKind.ROTATION))
    }

    override val history = MutableStateFlow(ChangeHistory())
    override val usage = MutableStateFlow(UsageLog(now - 9 * 86_400_000L, mods().filterIndexed { i, mod -> mod.inUse || i % 3 == 0 }.associate { it.id to now - 86_400_000L }))
    private var time = now

    fun record(cause: ChangeCause, before: Set<String>) {
        time += 3_700_000
        history.update { it.plus(cause, before, mods(), newId(), time, java.time.ZoneId.systemDefault()) }
    }

    override fun undo(id: String) {
        history.value.entries.firstOrNull { it.id == id }?.let { goBackTo(it.before) }
    }
    override fun goBackTo(chosen: List<String>) {
        val (use, drop) = changesTo(chosen, mods())
        controller.choose(use, drop, ChangeCause(ChangeKind.UNDO))
    }

    override suspend fun describe(id: String, author: String, note: String, labels: List<String>, link: String) = controller.mods.update { list ->
        list.map { if (it.id == id) it.copy(info = it.info.copy(author = author, note = note, labels = labels, link = link)) else it }
    }
    override fun pin(id: String, pinned: Boolean) = controller.mods.update { list -> list.map { if (it.id == id) it.copy(info = it.info.copy(pinned = pinned)) else it } }
    override fun export(ids: List<String>, share: Boolean) = controller.operate("导出 MOD", 5, "已保存", detailed = true)

    override val health = MutableStateFlow<HealthReport?>(null)
    override val healthProgress = MutableStateFlow<OperationProgress?>(null)
    fun sampleHealth() {
        health.value = HealthReport(SampleData.VERSION, "", now, mods().mapIndexed { i, mod ->
            when {
                mod.info.unresolved -> HealthResult(mod.id, Health.UNKNOWN)
                i % 19 == 3 -> HealthResult(mod.id, Health.BROKEN, "所选部位与当前游戏资源不兼容，已跳过此文件。")
                i % 23 == 5 -> HealthResult(mod.id, Health.GONE)
                i % 17 == 6 -> HealthResult(mod.id, Health.SAME)
                else -> HealthResult(mod.id, Health.FITS)
            }
        })
    }
    override fun checkHealth() {
        scope.launch {
            for (step in 0..4) {
                healthProgress.value = OperationProgress("检查全部 MOD", "", mods().size * step / 5, mods().size)
                delay(300)
            }
            healthProgress.value = null
            sampleHealth()
        }
    }
    override fun stopHealth() = Unit

    override suspend fun storage(): StorageReport {
        val sizes = mods().associate { it.id to it.info.file.size }
        return StorageReport(mods().groupBy { ContentTypes.classify(it.info.file.logical) }.mapValues { (_, list) -> list.sumOf { it.info.file.size } },
            originals = 212_000_000, replaced = 18_000_000, cache = 46_000_000, hd = 1_340_000_000, oldLibrary = controller.libraryBackup, free = 41_300_000_000, mods = sizes)
    }
    override suspend fun clearCache() = delay(200)
    override val backup = MutableStateFlow(BackupPlace("content://tree", "AMR 备份", now, 61, 512_000_000))
    override fun backUp(elsewhere: Boolean) = controller.operate("备份 MOD 库", 6, "新增 3 个，已有 58 个", detailed = true)
    override fun restoreBackup() = Unit

    override val gate = MutableStateFlow(GateState.OPEN)
    override fun answerGate(close: Boolean) { gate.value = if (close) GateState.OPEN else GateState.WAITING }

    private val opened = TransferState(TransferPhase.OPEN, listOf("192.168.31.86", "192.168.43.1"), 38311, "K7MF2QXA", sent = 48_200_000, active = 1,
        received = listOf(ReceivedFile("1", "能天使 新约皮肤 v2.zip", 48_200_000, 48_200_000), ReceivedFile("2", "主界面合集.rar", 220_000_000, 96_000_000)))
    override val transfer = MutableStateFlow(TransferState())
    var transferPhase = TransferPhase.OPEN
    override fun openTransfer() { transfer.value = if (transferPhase == TransferPhase.OPEN) opened else TransferState(transferPhase) }
    override fun closeTransfer() { transfer.value = TransferState() }
    override fun allowTransfer() { transferPhase = TransferPhase.OPEN; openTransfer() }
}
