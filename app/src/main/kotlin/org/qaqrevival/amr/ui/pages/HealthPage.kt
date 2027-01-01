package org.qaqrevival.amr.ui.pages

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.qaqrevival.amr.R
import org.qaqrevival.amr.engine.Health
import org.qaqrevival.amr.ui.ActionTone
import org.qaqrevival.amr.ui.AmrButton
import org.qaqrevival.amr.ui.AmrColors
import org.qaqrevival.amr.ui.AmrDimens
import org.qaqrevival.amr.ui.ChoiceRow
import org.qaqrevival.amr.ui.ConfirmDialog
import org.qaqrevival.amr.ui.EmptyState
import org.qaqrevival.amr.ui.Footnote
import org.qaqrevival.amr.ui.InlineAction
import org.qaqrevival.amr.ui.LocalAmr
import org.qaqrevival.amr.ui.LocalNavigator
import org.qaqrevival.amr.ui.PageScaffold
import org.qaqrevival.amr.ui.PageTabs
import org.qaqrevival.amr.ui.Route
import org.qaqrevival.amr.ui.Section
import org.qaqrevival.amr.ui.StatusDot
import org.qaqrevival.amr.ui.Wide
import org.qaqrevival.amr.ui.byOwner
import org.qaqrevival.amr.ui.dateTime
import org.qaqrevival.amr.ui.modKind
import org.qaqrevival.amr.ui.ownerCard
import org.qaqrevival.amr.ui.ownerOf
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.HealthyPhoneUsage
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val order = listOf(Health.BROKEN, Health.GONE, Health.UNKNOWN, Health.SAME, Health.FITS)

private fun label(health: Health): Int = when (health) {
    Health.FITS -> R.string.health_fits
    Health.SAME -> R.string.health_same
    Health.GONE -> R.string.health_gone
    Health.UNKNOWN -> R.string.health_unknown
    Health.BROKEN -> R.string.health_broken
}

private fun hint(health: Health): Int = when (health) {
    Health.FITS -> R.string.health_fits_hint
    Health.SAME -> R.string.health_same_hint
    Health.GONE -> R.string.health_gone_hint
    Health.UNKNOWN -> R.string.health_unknown_hint
    Health.BROKEN -> R.string.health_broken_hint
}

private fun color(health: Health): Color = when (health) {
    Health.FITS -> AmrColors.Success
    Health.SAME -> AmrColors.rarity(0)
    Health.UNKNOWN -> AmrColors.Warning
    else -> AmrColors.Danger
}

/** Tries every version of the library with the game as it is now, and says which do not go with it any more. */
@Composable
fun HealthPage() {
    val amr = LocalAmr.current
    val navigator = LocalNavigator.current
    val mods by amr.mods.collectAsState()
    val report by amr.tools.health.collectAsState()
    val progress by amr.tools.healthProgress.collectAsState()
    val game by amr.game.collectAsState()
    var picked by rememberSaveable { mutableStateOf<Health?>(null) }
    var deleting by remember { mutableStateOf(false) }
    val byId = remember(mods) { mods.associateBy { it.id } }
    val results = remember(report, byId) { report?.results.orEmpty().filter { it.id in byId }.groupBy { it.health } }
    val shown = order.filter { it in results }
    val current = picked?.takeIf { it in results } ?: shown.firstOrNull()

    PageScaffold(
        title = stringResource(R.string.health_title), maxWidth = Wide.Column, onBack = { navigator.pop() }, scrollKey = current,
        pinned = {
            if (shown.size > 1) PageTabs(shown.map { stringResource(label(it)) + " " + results.getValue(it).size }, shown.indexOf(current), { picked = shown[it] }, Modifier.padding(bottom = 8.dp))
        },
    ) { padding, modifier ->
        LazyColumn(modifier = modifier, contentPadding = padding) {
            val running = progress
            item("run") {
                Section {
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            val last = report
                            Text(
                                when {
                                    running != null -> stringResource(R.string.health_running)
                                    last == null -> stringResource(R.string.health_intro)
                                    !last.complete -> stringResource(R.string.health_stopped, dateTime(last.time))
                                    last.version != game.versionId && game.versionId != null -> stringResource(R.string.health_outdated)
                                    else -> dateTime(last.time)
                                },
                                style = MiuixTheme.textStyles.body2,
                            )
                            if (running != null) {
                                Text(if (running.total > 0) "${running.done} / ${running.total}" else "", style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                                Spacer(Modifier.height(6.dp))
                                LinearProgressIndicator(progress = running.fraction.takeIf { running.total > 0 }, modifier = Modifier.fillMaxWidth())
                            }
                        }
                        Spacer(Modifier.width(10.dp))
                        if (running != null) InlineAction(stringResource(R.string.health_stop), { amr.tools.stopHealth() })
                        else InlineAction(stringResource(if (report == null) R.string.health_start else R.string.health_again), { amr.tools.checkHealth() },
                            enabled = mods.isNotEmpty() && game.game != null, tone = ActionTone.Primary)
                    }
                }
                if (report == null) Footnote(stringResource(R.string.health_intro_hint))
            }
            if (current == null) return@LazyColumn
            item("hint") {
                Row(Modifier.fillMaxWidth().padding(start = AmrDimens.Page + 16.dp, end = AmrDimens.Page, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(color(current))
                    Text(stringResource(hint(current)), style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.weight(1f).padding(horizontal = 8.dp))
                    if (current == Health.GONE || current == Health.SAME) InlineAction(stringResource(R.string.health_delete), { deleting = true }, tone = ActionTone.Danger)
                }
            }
            for ((owner, list) in byOwner(results.getValue(current)) { ownerOf(amr, byId.getValue(it.id).info) }) ownerCard(owner, list, id = { it.id }) { result ->
                val mod = byId.getValue(result.id)
                Column {
                    ChoiceRow(mod = mod, part = null, title = modKind(mod.info), summary = mod.info.name, onClick = { navigator.push(Route.Mod(mod.id)) })
                    if (result.detail.isNotEmpty()) Text(result.detail, style = MiuixTheme.textStyles.footnote1, color = AmrColors.Danger, maxLines = 3, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 76.dp, end = 16.dp, bottom = 10.dp))
                }
            }
        }
    }
    val doomed = current?.let { results[it] }.orEmpty().map { it.id }
    ConfirmDialog(
        show = deleting, title = pluralStringResource(R.plurals.mods_delete_title, doomed.size, doomed.size), message = stringResource(R.string.mods_delete_message),
        confirm = stringResource(R.string.action_delete), danger = true, onDismiss = { deleting = false }, onConfirm = { amr.delete(doomed) },
    )
}
