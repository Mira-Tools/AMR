package org.qaqrevival.amr.ui.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import org.qaqrevival.amr.R
import org.qaqrevival.amr.core.formatBytes
import org.qaqrevival.amr.library.ContentTypes
import org.qaqrevival.amr.library.LibraryMod
import org.qaqrevival.amr.library.StorageReport
import org.qaqrevival.amr.library.duplicateMods
import org.qaqrevival.amr.library.unusedMods
import org.qaqrevival.amr.ui.AmrColors
import org.qaqrevival.amr.ui.AmrDimens
import org.qaqrevival.amr.ui.AmrDialog
import org.qaqrevival.amr.ui.ChoiceRow
import org.qaqrevival.amr.ui.ConfirmDialog
import org.qaqrevival.amr.ui.EmptyState
import org.qaqrevival.amr.ui.Footnote
import org.qaqrevival.amr.ui.LocalAmr
import org.qaqrevival.amr.ui.LocalNavigator
import org.qaqrevival.amr.ui.PageScaffold
import org.qaqrevival.amr.ui.PageTabs
import org.qaqrevival.amr.ui.Route
import org.qaqrevival.amr.ui.Section
import org.qaqrevival.amr.ui.StatusDot
import org.qaqrevival.amr.ui.TopBarButton
import org.qaqrevival.amr.ui.Wide
import org.qaqrevival.amr.ui.cardSegment
import org.qaqrevival.amr.ui.dateTime
import org.qaqrevival.amr.ui.isDarkTheme
import org.qaqrevival.amr.ui.modKind
import org.qaqrevival.amr.ui.modSubject
import org.qaqrevival.amr.ui.rememberLast
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Delete
import top.yukonga.miuix.kmp.icon.symbol.Ok
import top.yukonga.miuix.kmp.icon.symbol.SelectAll
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
private fun EndSize(text: String) {
    Text(text, style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.onSurfaceVariantActions, maxLines = 1, modifier = Modifier.padding(end = 6.dp))
}

/** What the library takes up and what can go, and its backup outside the app. */
@Composable
fun StoragePage() {
    val amr = LocalAmr.current
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val mods by amr.mods.collectAsState()
    val usage by amr.tools.usage.collectAsState()
    val backup by amr.tools.backup.collectAsState()
    val settings by amr.settings.collectAsState()
    val busy = amr.progress.collectAsState().value != null
    var report by remember { mutableStateOf<StorageReport?>(null) }
    var clearing by remember { mutableStateOf(false) }
    var clearOriginals by remember { mutableStateOf(false) }
    var oldLibrary by remember { mutableStateOf(false) }
    var libraryRestore by remember { mutableStateOf(false) }
    var libraryDelete by remember { mutableStateOf(false) }
    LaunchedEffect(mods.size, busy) { if (!busy) report = amr.tools.storage() }
    val unused = remember(mods, usage) { unusedMods(mods, usage) }
    val same = remember(mods) { duplicateMods(mods).flatMap { it.drop(1) } }
    fun sizeOf(list: List<LibraryMod>) = report?.mods?.let { sizes -> formatBytes(list.sumOf { sizes[it.id] ?: it.info.file.size }) }.orEmpty()

    PageScaffold(title = stringResource(R.string.storage_title), maxWidth = Wide.Column, onBack = { navigator.pop() }) { padding, modifier ->
        LazyColumn(modifier = modifier, contentPadding = padding) {
            item("sizes") { Sizes(report) }
            item("clean") {
                Section(stringResource(R.string.storage_versions)) {
                    ArrowPreference(title = stringResource(R.string.storage_by_size), summary = pluralStringResource(R.plurals.storage_versions_count, mods.size, mods.size),
                        endActions = { EndSize(sizeOf(mods)) }, enabled = mods.isNotEmpty(), onClick = { navigator.push(Route.StorageList(StorageKind.SIZE.name)) })
                    ArrowPreference(title = stringResource(R.string.storage_unused),
                        summary = if (unused.isEmpty()) stringResource(R.string.storage_nothing) else pluralStringResource(R.plurals.storage_versions_count, unused.size, unused.size),
                        endActions = { if (unused.isNotEmpty()) EndSize(sizeOf(unused)) }, enabled = unused.isNotEmpty(), onClick = { navigator.push(Route.StorageList(StorageKind.UNUSED.name)) })
                    ArrowPreference(title = stringResource(R.string.storage_same),
                        summary = if (same.isEmpty()) stringResource(R.string.storage_nothing) else pluralStringResource(R.plurals.storage_versions_count, same.size, same.size),
                        endActions = { if (same.isNotEmpty()) EndSize(sizeOf(same)) }, enabled = same.isNotEmpty(), onClick = { navigator.push(Route.StorageList(StorageKind.SAME.name)) })
                    val replaced = report?.replaced ?: 0
                    if (replaced > 0) ArrowPreference(title = stringResource(R.string.replaced_title), summary = stringResource(R.string.imports_title),
                        endActions = { EndSize(formatBytes(replaced)) }, onClick = { navigator.push(Route.Imports) })
                    val hd = report?.hd ?: 0
                    if (hd > 0) ArrowPreference(title = stringResource(R.string.hd_page_title), summary = stringResource(R.string.hd_cache_hint),
                        endActions = { EndSize(formatBytes(hd)) }, onClick = { navigator.push(Route.Hd) })
                    ArrowPreference(title = stringResource(R.string.storage_cache), summary = stringResource(R.string.storage_cache_summary),
                        endActions = { EndSize(report?.let { formatBytes(it.cache) }.orEmpty()) }, enabled = !busy && report != null, onClick = { clearing = true })
                }
            }
            item("originals") {
                Section(stringResource(R.string.storage_originals)) {
                    ArrowPreference(title = stringResource(R.string.settings_backups), summary = stringResource(R.string.backups_clear_message),
                        endActions = { EndSize(report?.let { formatBytes(it.originals) }.orEmpty()) }, enabled = !busy && report != null, onClick = { clearOriginals = true })
                    val keeps = listOf(0, 1, 2, 3, 5)
                    Dropdown(
                        title = stringResource(R.string.settings_keep_backups),
                        summary = stringResource(R.string.settings_keep_backups_summary),
                        items = keeps.map { it.toString() },
                        selected = keeps.indexOf(settings.keepBackupVersions).coerceAtLeast(0),
                    ) { amr.setKeepBackups(keeps[it]) }
                }
            }
            item("backup") {
                Section(stringResource(R.string.backup_section)) {
                    ArrowPreference(title = stringResource(R.string.backup_title),
                        summary = if (backup.time == 0L) stringResource(R.string.backup_summary) else stringResource(R.string.backup_last, backup.name, backup.mods, dateTime(backup.time)),
                        enabled = !busy && mods.isNotEmpty(), onClick = { amr.tools.backUp() })
                    if (backup.time > 0) ArrowPreference(title = stringResource(R.string.backup_elsewhere), enabled = !busy && mods.isNotEmpty(), onClick = { amr.tools.backUp(elsewhere = true) })
                    ArrowPreference(title = stringResource(R.string.backup_restore), summary = stringResource(R.string.backup_restore_summary), enabled = !busy, onClick = { amr.tools.restoreBackup() })
                    // Only there after an older library was converted, until it is deleted.
                    val old = report?.oldLibrary ?: 0
                    if (old > 0) ArrowPreference(title = stringResource(R.string.library_backup), summary = stringResource(R.string.library_backup_summary),
                        endActions = { EndSize(formatBytes(old)) }, enabled = !busy, onClick = { oldLibrary = true })
                }
                Footnote(stringResource(R.string.backup_uninstall))
            }
        }
    }
    ConfirmDialog(clearing, stringResource(R.string.storage_cache), stringResource(R.string.storage_cache_message), confirm = stringResource(R.string.action_clear), onDismiss = { clearing = false }) {
        scope.launch {
            amr.tools.clearCache()
            report = amr.tools.storage()
        }
    }
    ConfirmDialog(clearOriginals, stringResource(R.string.backups_clear_title), stringResource(R.string.backups_clear_message), confirm = stringResource(R.string.action_clear), onDismiss = { clearOriginals = false }) {
        scope.launch {
            amr.clearBackups()
            report = amr.tools.storage()
        }
    }
    // Restoring and deleting are each asked once more: neither can be taken back.
    AmrDialog(
        show = oldLibrary,
        title = stringResource(R.string.library_backup),
        summary = stringResource(R.string.library_backup_message, formatBytes(report?.oldLibrary ?: 0)),
        onDismissRequest = { oldLibrary = false },
        dismiss = stringResource(R.string.library_backup_restore),
        onDismissAction = {
            oldLibrary = false
            libraryRestore = true
        },
        confirm = stringResource(R.string.library_backup_delete),
        danger = true,
        onConfirm = {
            oldLibrary = false
            libraryDelete = true
        },
    )
    ConfirmDialog(
        show = libraryRestore,
        title = stringResource(R.string.library_backup_restore_title),
        message = stringResource(R.string.library_backup_restore_message),
        confirm = stringResource(R.string.action_restore),
        danger = true,
        onDismiss = { libraryRestore = false },
        onConfirm = { amr.restoreLibrary() },
    )
    ConfirmDialog(
        show = libraryDelete,
        title = stringResource(R.string.library_backup_delete_title),
        message = stringResource(R.string.library_backup_delete_message, formatBytes(report?.oldLibrary ?: 0)),
        confirm = stringResource(R.string.action_delete),
        danger = true,
        onDismiss = { libraryDelete = false },
        onConfirm = {
            scope.launch {
                amr.deleteLibraryBackup()
                report = amr.tools.storage()
            }
        },
    )
}

/** The parts of the bar. Each kind keeps its colour whatever the library holds; what is not the library is grey. */
private enum class SizeGroup(val label: Int, val types: Set<String>, val light: Long, val dark: Long) {
    ART(R.string.storage_art, setOf(ContentTypes.ORIGINAL, ContentTypes.SKIN, ContentTypes.CHIBI), 0xFF257DE0, 0xFF338CED),
    DYNAMIC(R.string.content_dynamic, setOf(ContentTypes.DYNAMIC), 0xFFF47230, 0xFFE76624),
    SOUND(R.string.storage_sound, setOf(ContentTypes.VOICE, ContentTypes.MUSIC, ContentTypes.SOUND), 0xFF00B894, 0xFF00A888),
    STORY(R.string.category_story, setOf(ContentTypes.STORY, ContentTypes.CG), 0xFFF2A600, 0xFFD28E05),
    OTHER(R.string.content_other, emptySet(), 0xFFEE7FAC, 0xFFE24D8B),
}

@Composable
private fun Sizes(report: StorageReport?) {
    val scheme = MiuixTheme.colorScheme
    val dark = isDarkTheme()
    val parts = buildList {
        for (group in SizeGroup.entries) {
            val size = report?.types.orEmpty().entries.sumOf { (type, size) ->
                if (type in group.types || group == SizeGroup.OTHER && SizeGroup.entries.none { type in it.types }) size else 0L
            }
            if (size > 0) add(Triple(stringResource(group.label), size, Color(if (dark) group.dark else group.light)))
        }
        report?.originals?.takeIf { it > 0 }?.let { add(Triple(stringResource(R.string.storage_originals), it, scheme.onSurface.copy(alpha = 0.36f))) }
        report?.hd?.takeIf { it > 0 }?.let { add(Triple(stringResource(R.string.hd_page_title), it, scheme.onSurface.copy(alpha = 0.24f))) }
        report?.run { cache + replaced + oldLibrary }?.takeIf { it > 0 }?.let { add(Triple(stringResource(R.string.storage_rest), it, scheme.onSurface.copy(alpha = 0.16f))) }
    }
    Card(Modifier.padding(horizontal = AmrDimens.Page).padding(bottom = AmrDimens.Gap).fillMaxWidth()) {
        Column(Modifier.padding(AmrDimens.Card)) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(report?.let { formatBytes(it.total) } ?: "—", fontSize = 26.sp, lineHeight = 30.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                if (report != null) Text(stringResource(R.string.storage_free, formatBytes(report.free)), style = MiuixTheme.textStyles.footnote1, color = scheme.onSurfaceVariantSummary)
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth().height(12.dp).clip(CircleShape).background(scheme.onSurface.copy(alpha = 0.06f)), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                val total = parts.sumOf { it.second }.coerceAtLeast(1)
                for ((_, size, color) in parts) Box(Modifier.weight((size.toFloat() / total).coerceAtLeast(0.01f)).fillMaxHeight().background(color))
            }
            Spacer(Modifier.height(12.dp))
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((name, size, color) in parts) Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(color)
                    Spacer(Modifier.width(6.dp))
                    Text(name, style = MiuixTheme.textStyles.footnote1)
                    Spacer(Modifier.width(4.dp))
                    Text(formatBytes(size), style = MiuixTheme.textStyles.footnote1, color = scheme.onSurfaceVariantSummary)
                }
            }
        }
    }
}

enum class StorageKind { SIZE, UNUSED, SAME }

/** The versions behind one line of the storage page, to tick and delete. */
@Composable
fun StorageListPage(kind: StorageKind) {
    val amr = LocalAmr.current
    val navigator = LocalNavigator.current
    val mods by amr.mods.collectAsState()
    val usage by amr.tools.usage.collectAsState()
    val busy = amr.progress.collectAsState().value != null
    var report by remember { mutableStateOf<StorageReport?>(null) }
    val picked = remember(kind) { mutableStateListOf<String>() }
    var deleting by remember { mutableStateOf(false) }
    LaunchedEffect(mods.size, busy) { if (!busy) report = amr.tools.storage() }
    val sizes = report?.mods.orEmpty()
    val size = { mod: LibraryMod -> sizes[mod.id] ?: mod.info.file.size }
    val groups = remember(mods) { duplicateMods(mods) }
    val list = remember(mods, usage, sizes, kind) {
        when (kind) {
            StorageKind.SIZE -> mods.sortedByDescending(size)
            StorageKind.UNUSED -> unusedMods(mods, usage).sortedByDescending(size)
            // Each with the one it is the same as before it, which stays.
            StorageKind.SAME -> groups.flatten()
        }
    }
    val kept = remember(groups) { groups.mapTo(HashSet()) { it.first().id } }
    val open = list.filter { kind != StorageKind.SAME || it.id !in kept }.map { it.id }
    val chosen = picked.filter { it in open }
    val bytes = list.filter { it.id in chosen }.sumOf(size)
    fun toggle(id: String) { if (id in picked) picked -= id else picked += id }

    PageScaffold(
        title = stringResource(when (kind) {
            StorageKind.SIZE -> R.string.storage_by_size
            StorageKind.UNUSED -> R.string.storage_unused
            StorageKind.SAME -> R.string.storage_same
        }),
        subtitle = if (chosen.isEmpty()) "" else stringResource(R.string.storage_picked, chosen.size, formatBytes(bytes)),
        maxWidth = Wide.Column, onBack = { navigator.pop() },
        actions = {
            if (open.isNotEmpty()) TopBarButton(MiuixIcons.Symbol.SelectAll, stringResource(if (chosen.size == open.size) R.string.action_select_none else R.string.action_select_all)) {
                val all = chosen.size == open.size
                picked.clear()
                if (!all) picked.addAll(open)
            }
            if (chosen.isNotEmpty()) TopBarButton(MiuixIcons.Symbol.Delete, stringResource(R.string.action_delete), tint = AmrColors.Danger) { if (!busy) deleting = true }
        },
    ) { padding, modifier ->
        LazyColumn(modifier = modifier, contentPadding = padding) {
            item("hint") {
                Footnote(when (kind) {
                    StorageKind.SIZE -> stringResource(R.string.storage_by_size_hint)
                    StorageKind.UNUSED -> stringResource(R.string.storage_unused_hint, dateTime(usage.since))
                    StorageKind.SAME -> stringResource(R.string.storage_same_hint)
                })
            }
            if (open.isEmpty() && report != null) item("empty") { EmptyState(stringResource(R.string.storage_nothing), icon = MiuixIcons.Symbol.Ok) }
            items(list, key = { it.id }) { mod ->
                val at = list.indexOf(mod)
                val stays = kind == StorageKind.SAME && mod.id in kept
                Box(Modifier.cardSegment(at, list.size)) {
                    ChoiceRow(
                        mod = mod, part = null, title = modSubject(mod.info) + " · " + mod.info.name, accent = mod.inUse,
                        summary = listOf(modKind(mod.info), formatBytes(size(mod)), when {
                            stays -> stringResource(R.string.storage_stays)
                            mod.inUse -> stringResource(R.string.parts_in_use)
                            else -> usage.last[mod.id]?.let { stringResource(R.string.storage_last, dateTime(it)) } ?: stringResource(R.string.storage_never)
                        }).joinToString(" · "),
                        onClick = { if (stays) navigator.push(Route.Mod(mod.id)) else toggle(mod.id) },
                        trailing = { if (!stays) Checkbox(state = ToggleableState(mod.id in picked), onClick = { toggle(mod.id) }, modifier = Modifier.padding(horizontal = 8.dp)) },
                    )
                }
            }
        }
    }
    val doomed = rememberLast(chosen.toList().takeIf { it.isNotEmpty() }).orEmpty()
    ConfirmDialog(
        show = deleting, title = pluralStringResource(R.plurals.mods_delete_title, doomed.size, doomed.size),
        message = stringResource(R.string.mods_delete_message),
        confirm = stringResource(R.string.action_delete), danger = true, onDismiss = { deleting = false },
        onConfirm = {
            amr.delete(doomed)
            picked.clear()
        },
    )
}
