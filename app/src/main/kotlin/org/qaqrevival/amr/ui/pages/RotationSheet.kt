package org.qaqrevival.amr.ui.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.qaqrevival.amr.R
import org.qaqrevival.amr.library.LibraryMod
import org.qaqrevival.amr.library.PartRef
import org.qaqrevival.amr.library.Preset
import org.qaqrevival.amr.library.RotateAt
import org.qaqrevival.amr.library.RotationChoice
import org.qaqrevival.amr.library.RotationPool
import org.qaqrevival.amr.library.TimeRule
import org.qaqrevival.amr.library.partOf
import org.qaqrevival.amr.library.partSlots
import org.qaqrevival.amr.library.token
import org.qaqrevival.amr.ui.ActionTone
import org.qaqrevival.amr.ui.AmrColors
import org.qaqrevival.amr.ui.AmrDialog
import org.qaqrevival.amr.ui.AmrDimens
import org.qaqrevival.amr.ui.AmrIcons
import org.qaqrevival.amr.ui.AmrSheet
import org.qaqrevival.amr.ui.CircleAction
import org.qaqrevival.amr.ui.CircleIcon
import org.qaqrevival.amr.ui.EmptyState
import org.qaqrevival.amr.ui.InlineAction
import org.qaqrevival.amr.ui.LocalAmr
import org.qaqrevival.amr.ui.MenuPill
import org.qaqrevival.amr.ui.ModThumbnail
import org.qaqrevival.amr.ui.PictureStrip
import org.qaqrevival.amr.ui.Segments
import org.qaqrevival.amr.ui.TopBarButton
import org.qaqrevival.amr.ui.cards
import org.qaqrevival.amr.ui.partLabel
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType

/** The button of a part's page that has it change by itself; accented while it does. */
@Composable
internal fun RotationButton(part: PartRef) {
    val amr = LocalAmr.current
    val pools by amr.tools.rotations.collectAsState()
    val token = part.token
    val on = pools.any { it.part == token && it.on }
    var open by remember(token) { mutableStateOf(false) }
    TopBarButton(AmrIcons.Rotate, stringResource(R.string.rotation_title), tint = if (on) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onBackground) { open = true }
    RotationSheet(open, token) { open = false }
}

@Composable
private fun poolTitle(pool: RotationPool): String {
    val part = partOf(pool.part) ?: return stringResource(R.string.rotation_presets)
    return partOwner(part.logical, part.key) + " · " + partLabel(part.key, part.logical)
}

@Composable
private fun hoursLabel(hours: Int): String =
    if (hours == 24) stringResource(R.string.rotation_daily) else if (hours % 24 == 0) pluralStringResource(R.plurals.rotation_days, hours / 24, hours / 24) else pluralStringResource(R.plurals.interval_hours, hours, hours)

@Composable
private fun poolSummary(pool: RotationPool): String {
    val at = when (pool.at) {
        RotateAt.LAUNCH -> stringResource(R.string.rotation_at_launch)
        RotateAt.HOURS -> hoursLabel(pool.hours)
        RotateAt.MANUAL -> stringResource(R.string.rotation_at_manual)
    }
    return at + " · " + pluralStringResource(R.plurals.rotation_choices, pool.choices.size, pool.choices.size)
}

/** The second tab of the presets page: whole presets in turn, then the parts that have a rotation. */
internal fun LazyListScope.rotationList(pools: List<RotationPool>, presets: List<Preset>, mods: List<LibraryMod>, columns: Int) {
    val byId = mods.associateBy { it.id }
    val live = presets.mapTo(HashSet()) { it.id }.let { known -> pools.map { it.among(byId.keys, known) } }
    val own = live.filter { it.part != RotationPool.PRESETS && it.choices.isNotEmpty() }
    val whole = live.firstOrNull { it.part == RotationPool.PRESETS } ?: RotationPool(RotationPool.PRESETS, emptyList(), on = false)
    item("presets") { PoolCard(whole, emptyList(), stringResource(R.string.rotation_presets),
        if (whole.choices.size < 2) stringResource(R.string.rotation_presets_hint) else poolSummary(whole), enabled = presets.isNotEmpty()) }
    if (own.isEmpty()) item("empty") {
        EmptyState(stringResource(R.string.rotation_empty), summary = stringResource(R.string.rotation_empty_hint))
    }
    cards(own, columns, key = { it.part }) { pool -> PoolCard(pool, pool.picks.mapNotNull(byId::get), poolTitle(pool), poolSummary(pool)) }
}

@Composable
private fun PoolCard(pool: RotationPool, mods: List<LibraryMod>, title: String, summary: String, enabled: Boolean = true) {
    val amr = LocalAmr.current
    val busy = amr.progress.collectAsState().value != null
    var open by remember { mutableStateOf(false) }
    Card(Modifier.padding(horizontal = AmrDimens.Page).padding(bottom = AmrDimens.Gap).fillMaxWidth(),
        pressFeedbackType = if (enabled) PressFeedbackType.Sink else PressFeedbackType.None, onClick = { if (enabled) open = true }) {
        Column(Modifier.padding(start = AmrDimens.Card, end = 10.dp, top = 8.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = MiuixTheme.textStyles.headline2, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(if (pool.on || pool.choices.size < 2) summary else stringResource(R.string.rotation_off) + " · " + summary,
                        style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (pool.choices.size > 1) CircleAction(CircleIcon.Next, stringResource(R.string.rotation_next), { amr.tools.rotateNow(pool.part) }, enabled = !busy)
            }
            if (mods.isNotEmpty()) PictureStrip(mods, Modifier.padding(top = 6.dp, end = 6.dp, bottom = 8.dp))
        }
    }
    RotationSheet(open, pool.part) { open = false }
}

/** Which versions a part takes in turn, and when. Saved with the tick; fewer than two choices end it. */
@Composable
internal fun RotationSheet(show: Boolean, part: String, onDismiss: () -> Unit) {
    val amr = LocalAmr.current
    val mods by amr.mods.collectAsState()
    val presets by amr.tools.presets.collectAsState()
    val pools by amr.tools.rotations.collectAsState()
    val busy = amr.progress.collectAsState().value != null
    val ref = partOf(part)
    val saved = remember(pools, mods, presets, part) {
        pools.firstOrNull { it.part == part }?.among(mods.mapTo(HashSet()) { it.id }, presets.mapTo(HashSet()) { it.id })
    }
    key(show) {
        var pool by remember { mutableStateOf(saved ?: RotationPool(part, emptyList())) }
        var timing by remember { mutableStateOf<String?>(null) }
        val offers = remember(mods, part) { ref?.let { r -> partSlots(mods.filter { it.info.file.logical?.lowercase() == r.logical }, listOf(r)).firstOrNull { it.ref == r }?.offers }.orEmpty() }
        val height = LocalWindowInfo.current.containerDpSize.height
        AmrSheet(
            show = show, title = if (ref == null) stringResource(R.string.rotation_presets) else stringResource(R.string.rotation_title), onDismissRequest = onDismiss,
            confirm = stringResource(R.string.action_save), confirmEnabled = pool.choices.size != 1,
            onConfirm = {
                amr.tools.setRotation(pool.copy(on = pool.on || saved == null || saved.choices.size < 2))
                onDismiss()
            },
        ) {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = height * 0.72f)) {
                if (saved != null && saved.choices.size > 1) item("on") {
                    SwitchPreference(title = stringResource(R.string.rotation_on), checked = pool.on, onCheckedChange = { pool = pool.copy(on = it) })
                }
                item("when") {
                    Column(Modifier.padding(horizontal = AmrDimens.Page, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Segments(listOf(stringResource(R.string.rotation_at_launch), stringResource(R.string.rotation_at_hours), stringResource(R.string.rotation_at_manual)),
                            pool.at.ordinal, { pool = pool.copy(at = RotateAt.entries[it]) })
                        if (pool.at == RotateAt.HOURS) Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.rotation_every), style = MiuixTheme.textStyles.body2, modifier = Modifier.weight(1f))
                            MenuPill(RotationPool.HOURS.map { hoursLabel(it) }, RotationPool.HOURS.indexOf(pool.hours).coerceAtLeast(0), { pool = pool.copy(hours = RotationPool.HOURS[it]) })
                        }
                        Text(stringResource(when (pool.at) {
                            RotateAt.LAUNCH -> R.string.rotation_launch_hint
                            RotateAt.HOURS -> R.string.rotation_hours_hint
                            RotateAt.MANUAL -> R.string.rotation_manual_hint
                        }), style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, modifier = Modifier.padding(horizontal = 4.dp))
                    }
                }
                val rows: List<Pair<String, @Composable () -> Unit>> = buildList {
                    if (ref != null) {
                        add(RotationPool.ORIGINAL to { PartThumbnail(null, ref.logical, ref.key, Modifier.size(44.dp), corner = 10.dp) })
                        for (mod in offers) add(mod.id to { ModThumbnail(mod, Modifier.size(44.dp), corner = 10.dp) })
                    } else {
                        add(Preset.ORIGINAL to {})
                        for (preset in presets) add(preset.id to {})
                    }
                }
                items(rows, key = { "pick:" + it.first }) { (pick, picture) ->
                    val name = when {
                        ref == null -> presets.firstOrNull { it.id == pick }?.name ?: stringResource(R.string.preset_original)
                        pick == RotationPool.ORIGINAL -> stringResource(R.string.parts_original)
                        else -> offers.first { it.id == pick }.let { versionName(it, offers) }
                    }
                    val choice = pool.choices.firstOrNull { it.pick == pick }
                    PickRow(name, choice, picture, onTime = { timing = pick }) {
                        pool = pool.copy(choices = if (choice != null) pool.choices - choice else rows.map { it.first }.mapNotNull { id -> pool.choices.firstOrNull { it.pick == id } ?: RotationChoice(id).takeIf { id == pick } })
                    }
                }
                if (ref != null) item("together") {
                    SwitchPreference(title = stringResource(R.string.rotation_together), summary = stringResource(R.string.rotation_together_summary),
                        checked = pool.together, onCheckedChange = { pool = pool.copy(together = it) })
                }
                if (saved != null && saved.choices.size > 1 && pool == saved) item("next") {
                    Row(Modifier.fillMaxWidth().padding(horizontal = AmrDimens.Page), horizontalArrangement = Arrangement.End) {
                        InlineAction(stringResource(R.string.rotation_next), { onDismiss(); amr.tools.rotateNow(part) }, enabled = !busy, tone = ActionTone.Primary)
                    }
                }
            }
        }
        val asked = timing
        TimeDialog(asked != null, pool.choices.firstOrNull { it.pick == asked }?.rule, onDismiss = { timing = null }) { rule ->
            pool = pool.copy(choices = pool.choices.map { if (it.pick == asked) it.copy(rule = rule) else it })
            timing = null
        }
    }
}

@Composable
private fun ruleText(rule: TimeRule): String {
    val hours = if (rule.from == rule.to || rule.from == 0 && rule.to == 24) null else stringResource(R.string.rotation_hours, rule.from, rule.to)
    val names = weekdays()
    val days = rule.days.takeIf { it.size in 1..6 }?.sorted()?.joinToString(" ") { names[it - 1] }
    return listOfNotNull(days, hours).joinToString(" · ")
}

@Composable
private fun weekdays(): List<String> {
    val locale = java.util.Locale.forLanguageTag(androidx.compose.ui.platform.LocalLocale.current.toLanguageTag())
    return remember(locale) { java.time.DayOfWeek.entries.map { it.getDisplayName(java.time.format.TextStyle.SHORT, locale) } }
}

@Composable
private fun PickRow(name: String, choice: RotationChoice?, picture: @Composable () -> Unit, onTime: () -> Unit, onToggle: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(start = AmrDimens.Page + 4.dp, end = AmrDimens.Page, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(state = ToggleableState(choice != null), onClick = onToggle)
        Spacer(Modifier.width(12.dp))
        picture()
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(name, style = MiuixTheme.textStyles.body1, maxLines = 1, overflow = TextOverflow.Ellipsis)
            choice?.rule?.let { Text(ruleText(it), style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.primary) }
        }
        if (choice != null) CircleAction(CircleIcon.Clock, stringResource(R.string.rotation_time), onTime,
            tint = if (choice.rule != null) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface) else Spacer(Modifier.size(48.dp))
    }
}

/** The hours and weekdays a choice may come up in. */
@Composable
private fun TimeDialog(show: Boolean, rule: TimeRule?, onDismiss: () -> Unit, onDone: (TimeRule?) -> Unit) {
    key(show) {
        var from by remember { mutableStateOf(rule?.from ?: 0) }
        var to by remember { mutableStateOf(rule?.to ?: 24) }
        var days by remember { mutableStateOf(rule?.days.orEmpty().ifEmpty { (1..7).toSet() }) }
        AmrDialog(
            show = show, title = stringResource(R.string.rotation_time), summary = stringResource(R.string.rotation_time_hint), onDismissRequest = onDismiss,
            dismiss = stringResource(R.string.rotation_always), onDismissAction = { onDone(null) },
            confirm = stringResource(R.string.action_ok), confirmEnabled = days.isNotEmpty(),
            onConfirm = { onDone(TimeRule(from, to, if (days.size == 7) emptySet() else days).takeUnless { it.always }) },
        ) {
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                MenuPill((0..23).map { "$it:00" }, from, { from = it })
                Text("–", modifier = Modifier.padding(horizontal = 12.dp))
                MenuPill((1..24).map { "$it:00" }, to - 1, { to = it + 1 })
            }
            Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val scheme = MiuixTheme.colorScheme
                weekdays().forEachIndexed { i, name ->
                    val day = i + 1
                    val on = day in days
                    Box(
                        Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(if (on) scheme.primary.copy(alpha = 0.14f) else scheme.onSurface.copy(alpha = 0.06f))
                            .clickable { days = if (on) days - day else days + day }.padding(vertical = 9.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(name.removePrefix("周").removePrefix("週"), style = MiuixTheme.textStyles.footnote1, fontWeight = FontWeight.Medium, maxLines = 1, color = if (on) scheme.primary else scheme.onSurfaceVariantSummary)
                    }
                }
            }
        }
    }
}
