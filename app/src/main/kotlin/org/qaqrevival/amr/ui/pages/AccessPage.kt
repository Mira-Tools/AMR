package org.qaqrevival.amr.ui.pages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.qaqrevival.amr.R
import org.qaqrevival.amr.privileged.AccessMode
import org.qaqrevival.amr.privileged.AccessState
import org.qaqrevival.amr.privileged.PorterStatus
import org.qaqrevival.amr.privileged.ShizukuStatus
import org.qaqrevival.amr.privileged.accessOrder
import org.qaqrevival.amr.ui.ActionTone
import org.qaqrevival.amr.ui.AmrColors
import org.qaqrevival.amr.ui.AmrDimens
import org.qaqrevival.amr.ui.Footnote
import org.qaqrevival.amr.ui.InlineAction
import org.qaqrevival.amr.ui.LocalAmr
import org.qaqrevival.amr.ui.LocalNavigator
import org.qaqrevival.amr.ui.PageScaffold
import org.qaqrevival.amr.ui.StatusDot
import org.qaqrevival.amr.ui.Tag
import org.qaqrevival.amr.ui.Wide
import org.qaqrevival.amr.ui.accessLabel
import org.qaqrevival.amr.ui.cardColumns
import org.qaqrevival.amr.ui.cards
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun AccessPage() {
    val amr = LocalAmr.current
    val navigator = LocalNavigator.current
    val access by amr.access.collectAsState()
    val settings by amr.settings.collectAsState()
    var porter by remember { mutableStateOf(PorterStatus.MISSING) }
    var shizuku by remember { mutableStateOf(ShizukuStatus(false, false, false, 0)) }
    var rootLikely by remember { mutableStateOf(false) }
    LaunchedEffect(amr) { rootLikely = withContext(Dispatchers.IO) { amr.rootLikely } }
    // Both managers can be started or granted outside AMR.
    LaunchedEffect(amr) {
        while (true) {
            shizuku = withContext(Dispatchers.IO) { amr.shizukuStatus() }
            porter = amr.porterStatus()
            delay(1000)
        }
    }
    val connecting = access is AccessState.Connecting
    val active = (access as? AccessState.Ready)?.mode

    PageScaffold(title = stringResource(R.string.access_page_title), maxWidth = Wide.Grid, onBack = { navigator.pop() }) { padding, modifier ->
        val columns = if (cardColumns() >= 3) 3 else 1
        LazyColumn(modifier = modifier, contentPadding = padding) {
            item("state") {
                Card(Modifier.padding(horizontal = AmrDimens.Page).padding(bottom = AmrDimens.Gap).fillMaxWidth()) {
                    Row(Modifier.padding(AmrDimens.Card), verticalAlignment = Alignment.CenterVertically) {
                        StatusDot(
                            when (access) {
                                is AccessState.Ready -> AmrColors.Success
                                is AccessState.Unavailable -> AmrColors.Danger
                                else -> AmrColors.Warning
                            },
                            size = 10.dp,
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.access_current), style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                            Text(
                                when (val state = access) {
                                    is AccessState.Ready -> stringResource(R.string.access_connected, state.label, state.identity)
                                    else -> accessLabel(state)
                                },
                                style = MiuixTheme.textStyles.headline2,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }
            }
            cards(AccessMode.entries, columns, key = { it }) { mode ->
                val chosen = settings.accessMode == mode
                when (mode) {
                    AccessMode.ROOT -> MethodCard(
                        name = mode.label,
                        hint = stringResource(if (rootLikely) R.string.access_root_found else R.string.access_root_not_found),
                        chosen = chosen,
                        active = active == mode,
                        action = stringResource(R.string.access_use_root),
                        enabled = !connecting,
                        onUse = { amr.connect(mode) },
                    )
                    AccessMode.PORTER -> {
                        val (action, onUse) = when (porter) {
                            PorterStatus.GRANTED -> R.string.access_use to { amr.connect(mode) }
                            PorterStatus.NEEDS_PERMISSION -> R.string.access_grant to { amr.connect(mode) }
                            PorterStatus.STOPPED, PorterStatus.BLOCKED -> R.string.access_open to { amr.openAccessManager(mode) }
                            PorterStatus.UPDATE_AMR -> R.string.access_update_amr to { amr.openUrl("https://github.com/${amr.info.repository}/releases") }
                            else -> R.string.access_get to { amr.openUrl("https://github.com/d4rken-org/porter/releases") }
                        }
                        MethodCard(
                            name = mode.label,
                            hint = stringResource(porter.hint),
                            chosen = chosen,
                            active = active == mode,
                            action = stringResource(action, mode.label),
                            enabled = !connecting,
                            onUse = onUse,
                        )
                    }
                    AccessMode.SHIZUKU -> MethodCard(
                        name = if (shizuku.running) shizuku.label else "Shizuku / Sui",
                        hint = when {
                            !shizuku.installed -> stringResource(R.string.access_shizuku_missing_hint)
                            !shizuku.running -> stringResource(R.string.access_shizuku_stopped_hint)
                            !shizuku.granted -> stringResource(R.string.access_shizuku_ungranted_hint, shizuku.label, shizuku.version)
                            else -> stringResource(R.string.access_shizuku_ready_hint, shizuku.label, shizuku.version)
                        },
                        chosen = chosen,
                        active = active == mode,
                        action = stringResource(when {
                            !shizuku.installed -> R.string.access_get
                            !shizuku.running -> R.string.access_open
                            shizuku.granted -> R.string.access_use
                            else -> R.string.access_grant
                        }, shizuku.label),
                        enabled = !connecting,
                        onUse = {
                            when {
                                !shizuku.installed -> amr.openUrl("https://github.com/thedjchi/Shizuku/releases")
                                !shizuku.running -> amr.openAccessManager(mode)
                                else -> amr.connect(mode)
                            }
                        },
                        onGetSui = if (shizuku.installed) null else ({ amr.openUrl("https://github.com/XiaoTong6666/Sui/releases") }),
                    )
                }
            }
            item("auto") {
                Card(Modifier.padding(horizontal = AmrDimens.Page).padding(bottom = AmrDimens.Gap).fillMaxWidth()) {
                    SwitchPreference(
                        checked = settings.accessMode == null,
                        onCheckedChange = { auto ->
                            val current = active ?: accessOrder(null, null, { shizuku }, { rootLikely }, porter).first()
                            amr.setAccessMode(if (auto) null else current)
                        },
                        title = stringResource(R.string.access_auto),
                        summary = stringResource(R.string.access_auto_summary),
                        enabled = !connecting,
                    )
                }
            }
            item("note") { Footnote(stringResource(R.string.access_note)) }
        }
    }
}

@Composable
private fun MethodCard(
    name: String, hint: String, chosen: Boolean, active: Boolean,
    action: String, enabled: Boolean, onUse: () -> Unit, onGetSui: (() -> Unit)? = null,
) {
    Card(Modifier.padding(horizontal = AmrDimens.Page).padding(bottom = AmrDimens.Gap).fillMaxWidth()) {
        Column(Modifier.padding(AmrDimens.Card)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(name, style = MiuixTheme.textStyles.headline1, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                if (active) Tag(stringResource(R.string.access_in_use), color = AmrColors.Success)
            }
            Spacer(Modifier.height(4.dp))
            Text(hint, style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            if (!active) {
                Row(Modifier.fillMaxWidth().padding(top = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    if (onGetSui != null) InlineAction(stringResource(R.string.access_get, "Sui"), onGetSui, enabled = enabled)
                    InlineAction(action, onUse, enabled = enabled, tone = if (chosen) ActionTone.Primary else ActionTone.Neutral)
                }
            }
        }
    }
}
