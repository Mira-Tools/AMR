package org.qaqrevival.amr.ui.pages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.qaqrevival.amr.R
import org.qaqrevival.amr.library.Preset
import org.qaqrevival.amr.library.PresetEntry
import org.qaqrevival.amr.library.PresetItem
import org.qaqrevival.amr.library.PresetLookup
import org.qaqrevival.amr.library.PresetPlan
import org.qaqrevival.amr.library.RotationChoice
import org.qaqrevival.amr.library.RotationPool
import org.qaqrevival.amr.library.partOf
import org.qaqrevival.amr.library.partialItems
import org.qaqrevival.amr.library.presetItems
import org.qaqrevival.amr.ui.ActionTone
import org.qaqrevival.amr.ui.AmrColors
import org.qaqrevival.amr.ui.AmrDialog
import org.qaqrevival.amr.ui.AmrDimens
import org.qaqrevival.amr.ui.AmrSheet
import org.qaqrevival.amr.ui.ChoiceRow
import org.qaqrevival.amr.ui.CircleAction
import org.qaqrevival.amr.ui.CircleIcon
import org.qaqrevival.amr.ui.ConfirmDialog
import org.qaqrevival.amr.ui.EmptyState
import org.qaqrevival.amr.ui.Footnote
import org.qaqrevival.amr.ui.InlineAction
import org.qaqrevival.amr.ui.InputDialog
import org.qaqrevival.amr.ui.LocalAmr
import org.qaqrevival.amr.ui.LocalNavigator
import org.qaqrevival.amr.ui.PageScaffold
import org.qaqrevival.amr.ui.PageTabs
import org.qaqrevival.amr.ui.PictureStrip
import org.qaqrevival.amr.ui.Route
import org.qaqrevival.amr.ui.Section
import org.qaqrevival.amr.ui.Segments
import org.qaqrevival.amr.ui.ShareForm
import org.qaqrevival.amr.ui.Tag
import org.qaqrevival.amr.ui.TopBarButton
import org.qaqrevival.amr.ui.Wide
import org.qaqrevival.amr.ui.byOwner
import org.qaqrevival.amr.ui.cardColumns
import org.qaqrevival.amr.ui.cards
import org.qaqrevival.amr.ui.ownerCard
import org.qaqrevival.amr.ui.ownerName
import org.qaqrevival.amr.ui.ownerOf
import org.qaqrevival.amr.ui.partName
import org.qaqrevival.amr.ui.rememberLast
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Add
import top.yukonga.miuix.kmp.icon.symbol.BookmarkSelected
import top.yukonga.miuix.kmp.icon.symbol.Link
import top.yukonga.miuix.kmp.icon.symbol.Share
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.CheckboxPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType

/** Sets of choices kept under a name, and the parts that change by themselves. */
@Composable
fun PresetsPage(rotation: Boolean = false) {
    val amr = LocalAmr.current
    val navigator = LocalNavigator.current
    val mods by amr.mods.collectAsState()
    val presets by amr.tools.presets.collectAsState()
    val rotations by amr.tools.rotations.collectAsState()
    val busy = amr.progress.collectAsState().value != null
    var tab by rememberSaveable { mutableStateOf(if (rotation) 1 else 0) }
    var saving by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    var menuFor by remember { mutableStateOf<String?>(null) }
    val lookup = remember(mods) { PresetLookup(mods) }
    val plans = remember(lookup, presets) { presets.associate { it.id to lookup.plan(it) } }
    val used = remember(mods) { mods.filter { it.inUse } }

    PageScaffold(
        title = stringResource(R.string.preset_title),
        onBack = { navigator.pop() },
        scrollKey = tab,
        actions = { if (tab == 0) TopBarButton(MiuixIcons.Symbol.Add, stringResource(R.string.preset_add)) { adding = true } },
        pinned = {
            PageTabs(listOf(stringResource(R.string.preset_title), stringResource(R.string.rotation_title)), tab, { tab = it }, Modifier.padding(bottom = 8.dp))
        },
    ) { padding, modifier ->
        val columns = cardColumns()
        LazyColumn(modifier = modifier, contentPadding = padding, verticalArrangement = if (tab == 0) Arrangement.spacedBy(AmrDimens.Gap) else Arrangement.Top) {
            if (tab == 1) {
                rotationList(rotations, presets, mods, columns)
                return@LazyColumn
            }
            item("now") {
                Card(Modifier.padding(horizontal = AmrDimens.Page).fillMaxWidth()) {
                    Row(Modifier.padding(start = AmrDimens.Card, end = 10.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.preset_now), style = MiuixTheme.textStyles.headline2, fontWeight = FontWeight.Medium)
                            Text(
                                if (used.isEmpty()) stringResource(R.string.preset_none_used) else pluralStringResource(R.plurals.versions_used, used.size, used.size),
                                style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        InlineAction(stringResource(R.string.preset_save_now), { saving = true }, enabled = used.isNotEmpty(), tone = ActionTone.Primary)
                    }
                }
            }
            item("original") {
                PresetCard(stringResource(R.string.preset_original), stringResource(R.string.preset_original_summary), null, used.isEmpty(), !busy,
                    onUse = { amr.tools.usePreset(Preset.ORIGINAL) })
            }
            if (presets.isEmpty()) item("empty") {
                EmptyState(stringResource(R.string.preset_empty), summary = stringResource(R.string.preset_empty_hint), icon = MiuixIcons.Symbol.BookmarkSelected)
            }
            cards(presets, columns, key = { it.id }) { preset ->
                val plan = plans.getValue(preset.id)
                PresetCard(preset.name, presetSummary(preset), plan, plan.ready && plan.missing.size < plan.entries.size, !busy,
                    onUse = { amr.tools.usePreset(preset.id) },
                    onMenu = { menuFor = preset.id },
                    onClick = { navigator.push(Route.Preset(preset.id)) },
                )
            }
        }
    }
    SavePresetSheet(saving) { saving = false }
    AddPresetSheet(adding) { adding = false }
    val held = rememberLast(presets.firstOrNull { it.id == menuFor })
    if (held != null) PresetMenu(menuFor != null, held, presets) { menuFor = null }
}

@Composable
internal fun presetSummary(preset: Preset): String =
    pluralStringResource(if (preset.only) R.plurals.preset_parts_only else R.plurals.preset_parts_all, preset.parts, preset.parts)

@Composable
private fun PresetCard(
    title: String, summary: String, plan: PresetPlan?, current: Boolean, enabled: Boolean, onUse: () -> Unit,
    onMenu: (() -> Unit)? = null, onClick: (() -> Unit)? = null,
) {
    Card(Modifier.padding(horizontal = AmrDimens.Page).fillMaxWidth(), pressFeedbackType = if (onClick != null) PressFeedbackType.Sink else PressFeedbackType.None,
        onClick = onClick ?: {}, onLongPress = onMenu) {
        Column(Modifier.padding(start = AmrDimens.Card, end = 10.dp, top = 8.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = MiuixTheme.textStyles.headline2, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(summary, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 1,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                        val missing = plan?.missing?.size ?: 0
                        if (missing > 0) Tag(pluralStringResource(R.plurals.preset_missing, missing, missing), color = AmrColors.Warning)
                    }
                }
                if (current) CircleAction(CircleIcon.Current, stringResource(R.string.parts_in_use), onClick = null)
                else CircleAction(if (plan == null) CircleIcon.Restore else CircleIcon.Use, stringResource(R.string.parts_use), onUse, enabled = enabled)
            }
            val pictures = plan?.entries?.mapNotNull { it.mod }?.distinctBy { it.id }.orEmpty()
            if (pictures.isNotEmpty()) PictureStrip(pictures, Modifier.padding(top = 6.dp, end = 6.dp, bottom = 8.dp))
        }
    }
}

/** Keeps what is in use under a name: all of it, or that of some operators and stories. */
@Composable
internal fun SavePresetSheet(show: Boolean, onDismiss: () -> Unit) {
    val amr = LocalAmr.current
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val mods by amr.mods.collectAsState()
    key(show) {
        val name = rememberTextFieldState("")
        var only by remember { mutableStateOf(false) }
        val chosen = remember { mutableStateListOf<String>() }
        val owners = remember(mods) { byOwner(mods.filter { it.inUse }) { ownerOf(amr, it.info) } }
        AmrSheet(
            show = show, title = stringResource(R.string.preset_save_title), onDismissRequest = onDismiss,
            confirm = stringResource(R.string.action_save), confirmEnabled = name.text.isNotBlank() && (!only || chosen.isNotEmpty()),
            onConfirm = {
                val items = if (only) partialItems(mods.filter { ownerOf(amr, it.info) in chosen }) else presetItems(mods.filter { it.inUse })
                scope.launch {
                    val id = amr.tools.createPreset(name.text.toString(), only, items)
                    onDismiss()
                    navigator.push(Route.Preset(id))
                }
            },
        ) {
            Column(Modifier.padding(horizontal = AmrDimens.Page), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                GlassTextField(state = name, label = stringResource(R.string.preset_name), lineLimits = TextFieldLineLimits.SingleLine, modifier = Modifier.fillMaxWidth())
                Segments(listOf(stringResource(R.string.preset_scope_all), stringResource(R.string.preset_scope_some)), if (only) 1 else 0, { only = it == 1 })
                Text(
                    stringResource(if (only) R.string.preset_scope_some_hint else R.string.preset_scope_all_hint),
                    style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
            if (only) {
                val height = LocalWindowInfo.current.containerDpSize.height
                LazyColumn(Modifier.fillMaxWidth().padding(top = 6.dp).heightIn(max = height * 0.42f)) {
                    items(owners, key = { it.first }) { (owner, list) ->
                        CheckboxPreference(
                            title = ownerName(owner), summary = pluralStringResource(R.plurals.versions_used, list.size, list.size),
                            checked = owner in chosen, onCheckedChange = { if (it) chosen += owner else chosen -= owner },
                        )
                    }
                }
            }
        }
    }
}

/** Presets someone sent: a line of text, or a file. */
@Composable
private fun AddPresetSheet(show: Boolean, onDismiss: () -> Unit) {
    val amr = LocalAmr.current
    val scope = rememberCoroutineScope()
    key(show) {
        val text = rememberTextFieldState("")
        var failed by remember { mutableStateOf(false) }
        AmrSheet(
            show = show, title = stringResource(R.string.preset_add), onDismissRequest = onDismiss,
            confirm = stringResource(R.string.action_import), confirmEnabled = text.text.isNotBlank(),
            onConfirm = { scope.launch { if (amr.tools.readPresets(text.text.toString()) > 0) onDismiss() else failed = true } },
        ) {
            Column(Modifier.padding(horizontal = AmrDimens.Page), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                GlassTextField(state = text, label = stringResource(R.string.preset_paste_label), lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 3, maxHeightInLines = 6),
                    modifier = Modifier.fillMaxWidth())
                if (failed) Text(stringResource(R.string.preset_unreadable), color = AmrColors.Danger, style = MiuixTheme.textStyles.footnote1)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    InlineAction(stringResource(R.string.preset_paste), {
                        failed = false
                        val copied = amr.tools.copied()
                        text.edit { replace(0, length, copied) }
                    }, tone = ActionTone.Primary)
                    InlineAction(stringResource(R.string.preset_from_file), { onDismiss(); amr.tools.pickPresets() })
                }
            }
        }
    }
}

private enum class PresetAction { Menu, Rename, Replace, Share, Delete }

/** What can be done with a preset besides using it. */
@Composable
internal fun PresetMenu(show: Boolean, preset: Preset, presets: List<Preset>, onDeleted: () -> Unit = {}, onDismiss: () -> Unit) {
    val amr = LocalAmr.current
    val mods by amr.mods.collectAsState()
    var action by remember(show) { mutableStateOf(PresetAction.Menu) }
    val at = presets.indexOfFirst { it.id == preset.id }
    AmrSheet(show && action == PresetAction.Menu, preset.name, onDismiss) {
        ArrowPreference(title = stringResource(R.string.action_rename), onClick = { action = PresetAction.Rename })
        ArrowPreference(title = stringResource(R.string.preset_replace), summary = stringResource(R.string.preset_replace_summary),
            enabled = mods.any { it.inUse }, onClick = { action = PresetAction.Replace })
        ArrowPreference(title = stringResource(R.string.preset_share), onClick = { action = PresetAction.Share })
        if (at > 0) ArrowPreference(title = stringResource(R.string.preset_up), onClick = { amr.tools.movePreset(preset.id, -1); onDismiss() })
        if (at in 0 until presets.lastIndex) ArrowPreference(title = stringResource(R.string.preset_down), onClick = { amr.tools.movePreset(preset.id, 1); onDismiss() })
        ArrowPreference(title = stringResource(R.string.action_delete), titleColor = top.yukonga.miuix.kmp.basic.BasicComponentDefaults.titleColor(color = AmrColors.Danger),
            onClick = { action = PresetAction.Delete })
    }
    InputDialog(show && action == PresetAction.Rename, stringResource(R.string.action_rename), stringResource(R.string.preset_name), initial = preset.name, onDismiss = onDismiss) { name ->
        if (name.isNotBlank()) amr.tools.changePreset(preset.id) { it.copy(name = name) }
        onDismiss()
    }
    ConfirmDialog(show && action == PresetAction.Replace, stringResource(R.string.preset_replace), stringResource(R.string.preset_replace_message, preset.name), onDismiss = onDismiss) {
        amr.tools.changePreset(preset.id) { old -> old.copy(items = replacedItems(old, mods)) }
    }
    SharePresetSheet(show && action == PresetAction.Share, preset, onDismiss)
    ConfirmDialog(show && action == PresetAction.Delete, stringResource(R.string.preset_delete_title, preset.name), stringResource(R.string.preset_delete_message),
        confirm = stringResource(R.string.action_delete), danger = true, onDismiss = onDismiss) {
        amr.tools.deletePreset(preset.id)
        onDeleted()
    }
}

/** What is in use now: all of it, or for a preset of some parts what those parts have. */
private fun replacedItems(preset: Preset, mods: List<org.qaqrevival.amr.library.LibraryMod>): List<PresetItem> {
    val used = mods.filter { it.inUse }
    if (!preset.only) return presetItems(used)
    val parts = preset.items.flatMapTo(LinkedHashSet()) { it.parts }
    val items = presetItems(used).filter { item -> item.parts.any { it in parts } }
    val held = items.flatMapTo(HashSet()) { it.parts }
    return items + parts.filter { it !in held }.map { PresetItem(listOf(it), original = true) }
}

@Composable
private fun SharePresetSheet(show: Boolean, preset: Preset, onDismiss: () -> Unit) {
    val amr = LocalAmr.current
    fun share(form: ShareForm) {
        onDismiss()
        amr.tools.sharePreset(preset.id, form)
    }
    AmrSheet(show, stringResource(R.string.preset_share), onDismiss) {
        ArrowPreference(title = stringResource(R.string.preset_share_text), summary = stringResource(R.string.preset_share_text_summary), onClick = { share(ShareForm.TEXT) })
        ArrowPreference(title = stringResource(R.string.preset_share_file), summary = stringResource(R.string.preset_share_file_summary), onClick = { share(ShareForm.FILE) })
        ArrowPreference(title = stringResource(R.string.preset_share_mods), summary = stringResource(R.string.preset_share_mods_summary), onClick = { share(ShareForm.MODS) })
    }
}

/** One preset: what it has for each part, what of it is here, and what is missing. */
@Composable
fun PresetPage(id: String) {
    val amr = LocalAmr.current
    val navigator = LocalNavigator.current
    val mods by amr.mods.collectAsState()
    val presets by amr.tools.presets.collectAsState()
    val busy = amr.progress.collectAsState().value != null
    var menu by remember { mutableStateOf(false) }
    val preset = presets.firstOrNull { it.id == id }
    if (preset == null) {
        PageScaffold(title = stringResource(R.string.preset_title), onBack = { navigator.pop() }) { padding, modifier -> LazyColumn(modifier, contentPadding = padding) {} }
        return
    }
    val plan = remember(mods, preset) { PresetLookup(mods).plan(preset) }
    val groups = remember(plan) {
        byOwner(plan.entries) { entry -> entry.mod?.let { ownerOf(amr, it.info) } ?: partOf(entry.item.parts.first())?.let { ownerOf(amr, it) }.orEmpty() }
    }
    val current = plan.ready && plan.missing.size < plan.entries.size
    PageScaffold(
        title = preset.name, subtitle = presetSummary(preset), maxWidth = Wide.Column, onBack = { navigator.pop() },
        menu = listOf(DropdownItem(text = stringResource(R.string.preset_manage), onClick = { menu = true })),
        actions = { PresetShareButton(preset) },
    ) { padding, modifier ->
        LazyColumn(modifier = modifier, contentPadding = padding) {
            item("use") {
                Section {
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(if (current) R.string.parts_in_use else R.string.parts_not_in_use), style = MiuixTheme.textStyles.headline2, fontWeight = FontWeight.Medium)
                            Text(
                                if (plan.missing.isEmpty()) stringResource(R.string.preset_complete) else pluralStringResource(R.plurals.preset_missing_hint, plan.missing.size, plan.missing.size),
                                style = MiuixTheme.textStyles.footnote1, color = if (plan.missing.isEmpty()) MiuixTheme.colorScheme.onSurfaceVariantSummary else AmrColors.Warning,
                            )
                        }
                        if (!current) InlineAction(stringResource(R.string.parts_use), { amr.tools.usePreset(id) }, enabled = !busy && !plan.ready, tone = ActionTone.Primary)
                    }
                }
            }
            item("scope") {
                Column(Modifier.padding(horizontal = AmrDimens.Page).padding(bottom = AmrDimens.Gap)) {
                    Segments(listOf(stringResource(R.string.preset_scope_all), stringResource(R.string.preset_scope_some)), if (preset.only) 1 else 0, { at ->
                        amr.tools.changePreset(id) { it.copy(only = at == 1) }
                    })
                }
                Footnote(stringResource(if (preset.only) R.string.preset_only_hint else R.string.preset_all_hint))
            }
            for ((owner, entries) in groups) ownerCard(owner, entries, id = { it.item.parts.first() }) { entry -> EntryRow(preset, entry) }
        }
    }
    PresetMenu(menu, preset, presets, onDeleted = { navigator.close(Route.Preset(id)) }) { menu = false }
}

@Composable
private fun PresetShareButton(preset: Preset) {
    var sharing by remember { mutableStateOf(false) }
    TopBarButton(MiuixIcons.Symbol.Share, stringResource(R.string.preset_share)) { sharing = true }
    SharePresetSheet(sharing, preset) { sharing = false }
}

@Composable
private fun EntryRow(preset: Preset, entry: PresetEntry) {
    val amr = LocalAmr.current
    val navigator = LocalNavigator.current
    val item = entry.item
    val part = partOf(item.parts.first()) ?: return
    val labels = item.parts.mapNotNull(::partOf).map { partName(it) }.distinct()
    ChoiceRow(
        mod = entry.mod, part = part, title = labels.joinToString(org.qaqrevival.amr.ui.listSeparator()),
        summary = when {
            item.original -> stringResource(R.string.parts_original)
            entry.mod != null -> entry.mod.info.name
            else -> listOf(item.name, item.author).filter { it.isNotEmpty() }.joinToString(" · ")
        },
        accent = entry.mod?.inUse == true,
        tags = { if (entry.missing) Tag(stringResource(R.string.preset_missing_one), color = AmrColors.Warning) },
        onClick = { navigator.push(Route.Part(part.logical, part.key)) },
        trailing = {
            if (entry.missing && item.link.isNotEmpty()) InlineAction(stringResource(R.string.link_open), { amr.openUrl(item.link) }, icon = MiuixIcons.Symbol.Link)
            CircleAction(CircleIcon.Delete, stringResource(R.string.preset_remove_part), {
                amr.tools.changePreset(preset.id) { it.copy(items = it.items - item) }
            }, tint = MiuixTheme.colorScheme.onSurface)
        },
    )
}
