package org.qaqrevival.amr.ui.pages

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.qaqrevival.amr.R
import org.qaqrevival.amr.library.ChangeEntry
import org.qaqrevival.amr.library.ChangeKind
import org.qaqrevival.amr.library.Preset
import org.qaqrevival.amr.library.RestorePoint
import org.qaqrevival.amr.library.changesTo
import org.qaqrevival.amr.library.partOf
import org.qaqrevival.amr.ui.ActionTone
import org.qaqrevival.amr.ui.AmrDimens
import org.qaqrevival.amr.ui.AmrIcons
import org.qaqrevival.amr.ui.ChoiceRow
import org.qaqrevival.amr.ui.CircleAction
import org.qaqrevival.amr.ui.CircleIcon
import org.qaqrevival.amr.ui.ConfirmDialog
import org.qaqrevival.amr.ui.EmptyState
import org.qaqrevival.amr.ui.Footnote
import org.qaqrevival.amr.ui.InlineAction
import org.qaqrevival.amr.ui.LocalAmr
import org.qaqrevival.amr.ui.LocalNavigator
import org.qaqrevival.amr.ui.LocalStoryActions
import org.qaqrevival.amr.ui.PageScaffold
import org.qaqrevival.amr.ui.PreviewLines
import org.qaqrevival.amr.ui.Route
import org.qaqrevival.amr.ui.Section
import org.qaqrevival.amr.ui.SectionTitle
import org.qaqrevival.amr.ui.StatusTag
import org.qaqrevival.amr.ui.TopBarButton
import org.qaqrevival.amr.ui.Wide
import org.qaqrevival.amr.ui.byOwner
import org.qaqrevival.amr.ui.dateTime
import org.qaqrevival.amr.ui.listSeparator
import org.qaqrevival.amr.ui.modKind
import org.qaqrevival.amr.ui.ownerCard
import org.qaqrevival.amr.ui.ownerName
import org.qaqrevival.amr.ui.ownerOf
import org.qaqrevival.amr.ui.partName
import org.qaqrevival.amr.ui.rememberLast
import org.qaqrevival.amr.ui.statusOf
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Layers
import top.yukonga.miuix.kmp.icon.symbol.Recent
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Everything the game has from here, by whom it is for: to see it together, and to take a version out again. */
@Composable
fun InUsePage() {
    val amr = LocalAmr.current
    val navigator = LocalNavigator.current
    val actions = LocalStoryActions.current
    val mods by amr.mods.collectAsState()
    val update by amr.update.collectAsState()
    val applied by amr.applied.collectAsState()
    val loaded by amr.libraryLoaded.collectAsState()
    val busy = amr.progress.collectAsState().value != null
    var saving by remember { mutableStateOf(false) }
    val used = remember(mods) { mods.filter { it.inUse } }
    val groups = remember(used) { byOwner(used) { ownerOf(amr, it.info) } }
    // What did not take effect comes first, whoever it belongs to.
    val problems = remember(used, applied, update) { used.filter { statusOf(it, applied, update)?.needsAttention == true } }

    PageScaffold(
        title = stringResource(R.string.inuse_title),
        subtitle = if (used.isEmpty()) "" else pluralStringResource(R.plurals.versions_used, used.size, used.size),
        maxWidth = Wide.Column,
        onBack = { navigator.pop() },
        actions = { TopBarButton(AmrIcons.Clock, stringResource(R.string.history_title)) { navigator.push(Route.History) } },
        menu = listOf(
            DropdownItem(text = stringResource(R.string.preset_save_now), enabled = used.isNotEmpty(), onClick = { saving = true }),
            DropdownItem(text = stringResource(R.string.health_title), onClick = { navigator.push(Route.Health) }),
            DropdownItem(text = stringResource(R.string.preset_original), enabled = used.isNotEmpty() && !busy, onClick = { amr.tools.usePreset(Preset.ORIGINAL) }),
        ),
    ) { padding, modifier ->
        LazyColumn(modifier = modifier, contentPadding = padding) {
            if (used.isEmpty() && loaded) item("empty") {
                EmptyState(stringResource(R.string.preset_none_used), summary = stringResource(R.string.inuse_empty_hint), icon = MiuixIcons.Symbol.Layers)
            }
            if (problems.isNotEmpty()) item("problems") {
                Section {
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(pluralStringResource(R.plurals.inuse_problems, problems.size, problems.size), style = MiuixTheme.textStyles.body2, modifier = Modifier.weight(1f))
                        if (update?.needsRepair == true) InlineAction(stringResource(R.string.home_repair_button), { amr.repair() }, enabled = !busy, tone = ActionTone.Primary)
                    }
                }
            }
            for ((owner, list) in groups) ownerCard(owner, list, id = { it.id }) { mod ->
                val slot = mod.info.slots.firstOrNull()
                val status = statusOf(mod, applied, update)
                ChoiceRow(
                    mod = mod, part = slot, title = mod.info.slots.map { partName(it) }.distinct().joinToString(listSeparator()).ifEmpty { modKind(mod.info) },
                    summary = mod.info.name,
                    tags = { if (status?.needsAttention == true) StatusTag(status) },
                    onClick = { navigator.push(if (slot != null) Route.Part(slot.logical, slot.key) else Route.Mod(mod.id)) },
                    trailing = { CircleAction(CircleIcon.Restore, stringResource(R.string.parts_restore), { actions.choose(emptyList(), listOf(mod.id)) }, enabled = !busy) },
                )
            }
        }
    }
    SavePresetSheet(saving) { saving = false }
}

/** The last changes of what is in use, each of which can be gone back behind, and a point for every day. */
@Composable
fun HistoryPage() {
    val amr = LocalAmr.current
    val navigator = LocalNavigator.current
    val history by amr.tools.history.collectAsState()
    val mods by amr.mods.collectAsState()
    val busy = amr.progress.collectAsState().value != null
    var asked by remember { mutableStateOf<Pair<Long, List<String>>?>(null) }

    PageScaffold(title = stringResource(R.string.history_title), maxWidth = Wide.Column, onBack = { navigator.pop() }) { padding, modifier ->
        LazyColumn(modifier = modifier, contentPadding = padding) {
            if (history.entries.isEmpty() && history.points.isEmpty()) item("empty") {
                EmptyState(stringResource(R.string.history_empty), summary = stringResource(R.string.history_empty_hint), icon = MiuixIcons.Symbol.Recent)
            }
            items(history.entries, key = { it.id }) { entry ->
                ChangeCard(entry, enabled = !busy) { if (entry.id == history.entries.first().id) amr.tools.undo(entry.id) else asked = entry.time to entry.before }
            }
            if (history.points.isNotEmpty()) {
                item("points") { SectionTitle(stringResource(R.string.history_points)) }
                items(history.points, key = { "point:${it.time}" }) { point -> PointCard(point, enabled = !busy) { asked = point.time to point.chosen } }
                item("points-hint") { Footnote(stringResource(R.string.history_points_hint)) }
            }
        }
    }
    val shown = rememberLast(asked)
    val (use, drop) = remember(shown, mods) { shown?.let { changesTo(it.second, mods) } ?: (emptyList<String>() to emptyList()) }
    ConfirmDialog(
        show = asked != null, title = stringResource(R.string.history_back_title, shown?.let { dateTime(it.first) }.orEmpty()),
        message = if (use.isEmpty() && drop.isEmpty()) stringResource(R.string.history_same) else stringResource(R.string.history_back_message, use.size, drop.size),
        confirm = stringResource(R.string.action_restore), onDismiss = { asked = null }, onConfirm = { shown?.let { amr.tools.goBackTo(it.second) } },
    )
}

@Composable
private fun changeTitle(entry: ChangeEntry): String = when (entry.kind) {
    ChangeKind.SWITCH -> pluralStringResource(R.plurals.history_switch, entry.count, entry.count)
    ChangeKind.PRESET -> stringResource(R.string.history_preset, entry.label)
    ChangeKind.ROTATION -> stringResource(R.string.rotation_title)
    ChangeKind.RESTORE -> stringResource(R.string.preset_original)
    ChangeKind.UNDO -> stringResource(R.string.history_undo)
}

@Composable
private fun ChangeCard(entry: ChangeEntry, enabled: Boolean, onUndo: () -> Unit) {
    Card(Modifier.padding(horizontal = AmrDimens.Page).padding(bottom = AmrDimens.Gap).fillMaxWidth()) {
        Column(Modifier.padding(start = AmrDimens.Card, end = 10.dp, top = 6.dp, bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(changeTitle(entry), style = MiuixTheme.textStyles.headline2, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(dateTime(entry.time), style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                }
                CircleAction(CircleIcon.Undo, stringResource(R.string.history_before), onUndo, enabled = enabled)
            }
            val amr = LocalAmr.current
            val lines = entry.items.take(4).map { item ->
                val part = item.parts.firstOrNull()?.let(::partOf)
                val place = part?.let { ownerName(ownerOf(amr, it)) + " · " + partName(it) }.orEmpty()
                stringResource(if (item.used) R.string.history_line_used else R.string.history_line_dropped, listOf(place, item.name).filter { it.isNotEmpty() }.joinToString(" · "))
            }
            PreviewLines(lines, Modifier.padding(top = 6.dp, end = 6.dp), max = 4, count = entry.count)
        }
    }
}

@Composable
private fun PointCard(point: RestorePoint, enabled: Boolean, onRestore: () -> Unit) {
    Card(Modifier.padding(horizontal = AmrDimens.Page).padding(bottom = 8.dp).fillMaxWidth()) {
        Row(Modifier.padding(start = AmrDimens.Card, end = 10.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(dateTime(point.time), style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.Medium)
                Text(if (point.chosen.isEmpty()) stringResource(R.string.preset_none_used) else pluralStringResource(R.plurals.versions_used, point.chosen.size, point.chosen.size),
                    style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            }
            CircleAction(CircleIcon.Undo, stringResource(R.string.history_before), onRestore, enabled = enabled)
        }
    }
}
