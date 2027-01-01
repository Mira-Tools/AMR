package org.qaqrevival.amr.ui.pages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.qaqrevival.amr.R
import org.qaqrevival.amr.core.formatBytes
import org.qaqrevival.amr.library.ContentTypes
import org.qaqrevival.amr.library.ReplacedMod
import org.qaqrevival.amr.ui.ActionTone
import org.qaqrevival.amr.ui.AmrDimens
import org.qaqrevival.amr.ui.ConfirmDialog
import org.qaqrevival.amr.ui.EmptyState
import org.qaqrevival.amr.ui.ImportBatch
import org.qaqrevival.amr.ui.InlineAction
import org.qaqrevival.amr.ui.LocalAmr
import org.qaqrevival.amr.ui.LocalNavigator
import org.qaqrevival.amr.ui.PageScaffold
import org.qaqrevival.amr.ui.batchTitle
import org.qaqrevival.amr.ui.cardColumns
import org.qaqrevival.amr.ui.cards
import org.qaqrevival.amr.ui.dateTime
import org.qaqrevival.amr.ui.importBatches
import org.qaqrevival.amr.ui.listSeparator
import org.qaqrevival.amr.ui.modLine
import org.qaqrevival.amr.ui.rememberLast
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Delete
import top.yukonga.miuix.kmp.icon.symbol.Reset
import top.yukonga.miuix.kmp.icon.symbol.Waiting
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Every import with the versions it still has in the library, newest first. An import that went
 * wrong (the wrong file, the same pack twice) is taken back here in one go.
 */
@Composable
fun ImportsPage() {
    val amr = LocalAmr.current
    val navigator = LocalNavigator.current
    val mods by amr.mods.collectAsState()
    val batches = remember(mods) { importBatches(mods) }
    var deleting by remember { mutableStateOf<ImportBatch?>(null) }
    val scope = rememberCoroutineScope()
    var replaced by remember { mutableStateOf(emptyList<ReplacedMod>()) }
    var discarding by remember { mutableStateOf<List<ReplacedMod>?>(null) }
    // An import can put more of them away, and putting one back lists it again.
    LaunchedEffect(mods) { replaced = amr.replacedMods() }

    PageScaffold(
        title = stringResource(R.string.imports_title),
        subtitle = if (batches.isEmpty()) "" else stringResource(R.string.imports_summary),
        onBack = { navigator.pop() },
    ) { padding, modifier ->
        val columns = cardColumns()
        LazyColumn(modifier = modifier, contentPadding = padding, verticalArrangement = Arrangement.spacedBy(AmrDimens.Gap)) {
            if (batches.isEmpty() && replaced.isEmpty()) {
                item("empty") {
                    EmptyState(
                        title = stringResource(R.string.imports_empty),
                        summary = stringResource(R.string.imports_empty_hint),
                        icon = MiuixIcons.Symbol.Waiting,
                    )
                }
            }
            cards(batches, columns, key = { it.id }) { batch -> ImportCard(batch) { deleting = batch } }
            if (replaced.isNotEmpty()) {
                item("replaced") {
                    Row(Modifier.fillMaxWidth().padding(start = 28.dp, end = AmrDimens.Page, top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.replaced_title), style = MiuixTheme.textStyles.headline2, fontWeight = FontWeight.Medium)
                            Text(
                                stringResource(R.string.replaced_hint) + " · " + formatBytes(replaced.sumOf { it.size }),
                                style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        InlineAction(stringResource(R.string.replaced_delete_all), { discarding = replaced }, icon = MiuixIcons.Symbol.Delete, tone = ActionTone.Danger)
                    }
                }
                cards(replaced, columns, key = { "replaced/" + it.key }) { item ->
                    ReplacedCard(item, onRestore = {
                        scope.launch {
                            amr.restoreReplaced(item.key)
                            replaced = amr.replacedMods()
                        }
                    }, onDelete = { discarding = listOf(item) })
                }
            }
        }
    }
    val shown = rememberLast(deleting)
    ConfirmDialog(
        show = deleting != null,
        title = shown?.let { pluralStringResource(R.plurals.mods_delete_title, it.mods.size, it.mods.size) }.orEmpty(),
        message = stringResource(R.string.mods_delete_message),
        confirm = stringResource(R.string.action_delete),
        danger = true,
        onDismiss = { deleting = null },
        onConfirm = { shown?.let { batch -> amr.delete(batch.mods.map { it.id }) } },
    )
    val gone = rememberLast(discarding).orEmpty()
    ConfirmDialog(
        show = discarding != null,
        title = pluralStringResource(R.plurals.replaced_delete_title, gone.size, gone.size),
        message = stringResource(R.string.replaced_delete_message, formatBytes(gone.sumOf { it.size })),
        confirm = stringResource(R.string.action_delete),
        danger = true,
        onDismiss = { discarding = null },
        onConfirm = {
            scope.launch {
                amr.deleteReplaced(gone.map { it.key })
                replaced = amr.replacedMods()
            }
        },
    )
}

@Composable
private fun ReplacedCard(item: ReplacedMod, onRestore: () -> Unit, onDelete: () -> Unit) {
    val summary = MiuixTheme.colorScheme.onSurfaceVariantSummary
    Card(Modifier.padding(horizontal = AmrDimens.Page).fillMaxWidth()) {
        Column(Modifier.fillMaxHeight().padding(AmrDimens.Card)) {
            Text(item.info.name, style = MiuixTheme.textStyles.headline1, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(4.dp))
            Text(modLine(item.info), style = MiuixTheme.textStyles.body2, color = summary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(dateTime(item.replacedAt) + " · " + formatBytes(item.size), style = MiuixTheme.textStyles.footnote1, color = summary)
            Spacer(Modifier.weight(1f))
            Row(Modifier.fillMaxWidth().padding(top = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                InlineAction(stringResource(R.string.replaced_restore), onRestore, icon = MiuixIcons.Symbol.Reset)
                InlineAction(stringResource(R.string.action_delete), onDelete, icon = MiuixIcons.Symbol.Delete, tone = ActionTone.Danger)
            }
        }
    }
}

@Composable
private fun ImportCard(batch: ImportBatch, onDelete: () -> Unit) {
    val summary = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val separator = listSeparator()
    Card(Modifier.padding(horizontal = AmrDimens.Page).fillMaxWidth()) {
        Column(Modifier.fillMaxHeight().padding(AmrDimens.Card)) {
            Text(batchTitle(batch), style = MiuixTheme.textStyles.headline1, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(4.dp))
            Text(
                listOf(dateTime(batch.importedAt), stringResource(R.string.mods_subtitle, batch.mods.size, batch.used)).joinToString(" · "),
                style = MiuixTheme.textStyles.body2,
                color = summary,
            )
            // What was picked, when it is not simply the name again.
            val sources = batch.sources.take(3).joinToString(separator) + if (batch.sources.size > 3) "…" else ""
            if (sources.isNotEmpty() && sources.substringBeforeLast('.') != batchTitle(batch)) {
                Text(sources, style = MiuixTheme.textStyles.footnote1, color = summary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(10.dp))
            val types = remember(batch) { ContentTypes.ALL.mapNotNull { t -> batch.mods.count { t in it.info.tags }.takeIf { it > 0 }?.let { t to it } } }
            Text(
                types.map { (type, count) -> "${stringResource(ContentTypes.label(type))} $count" }.joinToString(" · "),
                style = MiuixTheme.textStyles.footnote1,
                color = summary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            // At the bottom also of a card made higher by the one beside it.
            Spacer(Modifier.weight(1f))
            Row(Modifier.fillMaxWidth().padding(top = 2.dp), horizontalArrangement = Arrangement.End) {
                InlineAction(stringResource(R.string.imports_delete), onDelete, icon = MiuixIcons.Symbol.Delete, tone = ActionTone.Danger)
            }
        }
    }
}
