package org.qaqrevival.amr.ui.pages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.qaqrevival.amr.R
import org.qaqrevival.amr.core.formatBytes
import org.qaqrevival.amr.hd.HD_CACHE_LIMITS
import org.qaqrevival.amr.hd.HdEstimate
import org.qaqrevival.amr.hd.HdMode
import org.qaqrevival.amr.hd.HdScope
import org.qaqrevival.amr.hd.HdStatus
import org.qaqrevival.amr.ui.AmrDimens
import org.qaqrevival.amr.ui.AmrSheet
import org.qaqrevival.amr.ui.ConfirmDialog
import org.qaqrevival.amr.ui.Footnote
import org.qaqrevival.amr.ui.InlineAction
import org.qaqrevival.amr.ui.LocalAmr
import org.qaqrevival.amr.ui.LocalNavigator
import org.qaqrevival.amr.ui.PageScaffold
import org.qaqrevival.amr.ui.Section
import org.qaqrevival.amr.ui.Wide
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** A span of time in the two units that matter for a wait. */
@Composable
internal fun spanText(seconds: Long): String {
    val minutes = (seconds + 59) / 60
    return if (minutes < 60) stringResource(R.string.hd_minutes, minutes.coerceAtLeast(1).toInt())
        else stringResource(R.string.hd_hours, (minutes / 60).toInt(), (minutes % 60).toInt())
}

/** What the queue is doing, in one line for the settings and the page. */
@Composable
internal fun hdStatusText(status: HdStatus): String {
    val hold = status.hold
    return when {
        !status.available -> stringResource(R.string.hd_unavailable)
        hold != null -> stringResource(hold.label)
        status.running -> stringResource(R.string.hd_queue, status.done + 1, status.total)
        status.ready > 0 -> stringResource(R.string.hd_ready, status.ready)
        else -> stringResource(R.string.hd_summary)
    }
}

@Composable
fun HdPage() {
    val amr = LocalAmr.current
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val settings by amr.settings.collectAsState()
    val status by amr.hd.collectAsState()
    var size by remember { mutableLongStateOf(-1L) }
    var clearing by remember { mutableStateOf(false) }
    var choosing by remember { mutableStateOf(false) }
    LaunchedEffect(status.done, status.running) { size = amr.hdCacheSize() }
    val enabled = settings.quality.enabled && status.available

    PageScaffold(title = stringResource(R.string.hd_page_title), maxWidth = Wide.Column, onBack = { navigator.pop() }) { padding, modifier ->
        LazyColumn(modifier = modifier, contentPadding = padding) {
            item("status") { Section { HdProgress(status) { amr.stopHd() } } }
            item("model") {
                Section {
                    Dropdown(
                        title = stringResource(R.string.hd_mode),
                        items = HdMode.entries.map { stringResource(it.label) },
                        selected = settings.hdMode.ordinal,
                        summary = stringResource(R.string.hd_mode_hint),
                        enabled = settings.quality.any && status.available,
                    ) { amr.setHdMode(HdMode.entries[it]) }
                    ArrowPreference(
                        title = stringResource(R.string.quality_all),
                        summary = stringResource(R.string.hd_all_summary),
                        enabled = enabled,
                        onClick = { choosing = true },
                    )
                }
            }
            item("cache") {
                Section(stringResource(R.string.hd_cache)) {
                    Dropdown(
                        title = stringResource(R.string.hd_cache_limit),
                        items = HD_CACHE_LIMITS.map { if (it == 0) stringResource(R.string.hd_cache_unlimited) else "$it GB" },
                        selected = HD_CACHE_LIMITS.indexOf(settings.hdCacheGb).coerceAtLeast(0),
                    ) { amr.setHdCacheLimit(HD_CACHE_LIMITS[it]) }
                    ArrowPreference(
                        title = stringResource(R.string.hd_cache_clear),
                        endActions = { if (size >= 0) EndText(formatBytes(size)) },
                        enabled = size > 0 && !status.running,
                        onClick = { clearing = true },
                    )
                }
                Footnote(stringResource(R.string.hd_cache_hint))
            }
        }
    }
    HdScopeSheet(choosing) { choosing = false }
    ConfirmDialog(
        show = clearing,
        title = stringResource(R.string.hd_cache_clear),
        message = stringResource(R.string.hd_cache_clear_message, formatBytes(size.coerceAtLeast(0))),
        confirm = stringResource(R.string.action_clear),
        onDismiss = { clearing = false },
        onConfirm = {
            scope.launch {
                amr.clearHdCache()
                size = amr.hdCacheSize()
            }
        },
    )
}

@Composable
private fun HdProgress(status: HdStatus, onStop: () -> Unit) {
    val scheme = MiuixTheme.colorScheme
    val active = status.running || status.waiting > 0
    Column(Modifier.fillMaxWidth().padding(AmrDimens.Card), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(if (status.running) R.string.hd_working else if (active) R.string.hd_left_over else R.string.hd_idle), style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.Medium)
                Text(hdStatusText(status), style = MiuixTheme.textStyles.footnote1, color = scheme.onSurfaceVariantSummary)
            }
            if (active) InlineAction(stringResource(R.string.action_stop), onStop)
        }
        if (active) {
            LinearProgressIndicator(progress = status.fraction, modifier = Modifier.fillMaxWidth())
            if (status.pages > 0) Text(
                stringResource(R.string.hd_page_of, status.logical.substringAfterLast('/').substringBeforeLast('.'), status.page + 1, status.pages),
                style = MiuixTheme.textStyles.footnote1, color = scheme.onSurfaceVariantSummary, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
            )
            status.secondsLeft?.let {
                Text(stringResource(R.string.hd_left, spanText(it)), style = MiuixTheme.textStyles.footnote1, color = scheme.onSurfaceVariantSummary)
            }
        }
    }
}

/** Picks a scope and tells what it takes before anything starts. */
@Composable
private fun HdScopeSheet(show: Boolean, onHide: () -> Unit) {
    val amr = LocalAmr.current
    var which by rememberSaveable { mutableStateOf(HdScope.WITH_MODS) }
    var charging by rememberSaveable { mutableStateOf(true) }
    val estimate by produceState<Result<HdEstimate>?>(null, show, which) {
        value = null
        if (show) value = amr.hdEstimate(which)
    }
    val known = estimate?.getOrNull()
    AmrSheet(
        show = show, title = stringResource(R.string.quality_all), onDismissRequest = onHide,
        confirm = stringResource(R.string.hd_start), confirmEnabled = known != null && known.files > 0 && known.fits,
        onConfirm = {
            amr.startHd(which, charging)
            onHide()
        },
    ) {
        Dropdown(
            title = stringResource(R.string.hd_scope),
            items = HdScope.entries.map { stringResource(it.label) },
            selected = which.ordinal,
        ) { which = HdScope.entries[it] }
        SwitchPreference(checked = charging, onCheckedChange = { charging = it }, title = stringResource(R.string.hd_only_charging))
        val time = known?.seconds
        Text(
            when {
                estimate == null -> stringResource(R.string.hd_estimating)
                known == null -> stringResource(R.string.hd_estimate_failed)
                known.files == 0 -> stringResource(R.string.hd_estimate_none)
                else -> stringResource(R.string.hd_estimate, known.files, formatBytes(known.bytes), formatBytes(known.free)) + "\n" + when {
                    !known.fits -> stringResource(R.string.hd_no_room)
                    time != null -> stringResource(R.string.hd_estimate_time, spanText(time))
                    else -> stringResource(R.string.hd_estimate_unknown)
                }
            },
            modifier = Modifier.padding(horizontal = AmrDimens.Page, vertical = 12.dp),
            style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}
