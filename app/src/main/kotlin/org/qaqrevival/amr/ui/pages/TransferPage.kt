package org.qaqrevival.amr.ui.pages

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.qaqrevival.amr.R
import org.qaqrevival.amr.core.formatBytes
import org.qaqrevival.amr.transfer.TransferPhase
import org.qaqrevival.amr.transfer.TransferState
import org.qaqrevival.amr.ui.AmrButton
import org.qaqrevival.amr.ui.AmrColors
import org.qaqrevival.amr.ui.AmrDimens
import org.qaqrevival.amr.ui.EmptyState
import org.qaqrevival.amr.ui.Footnote
import org.qaqrevival.amr.ui.LocalAmr
import org.qaqrevival.amr.ui.LocalNavigator
import org.qaqrevival.amr.ui.MenuPill
import org.qaqrevival.amr.ui.PageScaffold
import org.qaqrevival.amr.ui.QrCode
import org.qaqrevival.amr.ui.Section
import org.qaqrevival.amr.ui.StatusDot
import org.qaqrevival.amr.ui.Wide
import org.qaqrevival.amr.ui.copyOnHold
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Wlan
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Opens the library to a computer or another phone in the same network, for as long as it is on screen. */
@Composable
fun TransferPage() {
    val amr = LocalAmr.current
    val navigator = LocalNavigator.current
    val state by amr.tools.transfer.collectAsState()
    DisposableEffect(amr) {
        amr.tools.openTransfer()
        onDispose { amr.tools.closeTransfer() }
    }
    PageScaffold(title = stringResource(R.string.transfer_title), maxWidth = Wide.Column, onBack = { navigator.pop() }) { padding, modifier ->
        LazyColumn(modifier = modifier, contentPadding = padding) {
            when (state.phase) {
                TransferPhase.OPEN -> {
                    item("address") { Address(state) }
                    item("status") { Status(state) }
                    if (state.received.isNotEmpty()) item("received") {
                        Section(stringResource(R.string.transfer_received)) {
                            Column(Modifier.padding(vertical = 5.dp)) {
                                for (file in state.received.asReversed()) Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 9.dp)) {
                                    Row {
                                        Text(file.name, style = MiuixTheme.textStyles.body2, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, modifier = Modifier.weight(1f))
                                        Text(formatBytes(file.size), style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, modifier = Modifier.padding(start = 10.dp))
                                    }
                                    if (!file.complete) LinearProgressIndicator(progress = file.done.toFloat() / file.size, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                                }
                            }
                        }
                    }
                    item("steps") {
                        Section(stringResource(R.string.transfer_how)) {
                            Column(Modifier.padding(AmrDimens.Card), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                for (step in listOf(R.string.transfer_step_browser, R.string.transfer_step_phone))
                                    Text(stringResource(step), style = MiuixTheme.textStyles.body2)
                            }
                        }
                        Footnote(stringResource(R.string.transfer_hint))
                    }
                }
                TransferPhase.NO_NETWORK -> item("offline") {
                    EmptyState(stringResource(R.string.transfer_offline), summary = stringResource(R.string.transfer_offline_hint), icon = MiuixIcons.Symbol.Wlan)
                }
                TransferPhase.NEEDS_PERMISSION -> item("permission") {
                    EmptyState(stringResource(R.string.transfer_permission), summary = stringResource(R.string.transfer_permission_hint), icon = MiuixIcons.Symbol.Wlan,
                        action = { AmrButton(stringResource(R.string.action_allow), { amr.tools.allowTransfer() }, primary = true) })
                }
                TransferPhase.FAILED -> item("failed") {
                    EmptyState(stringResource(R.string.transfer_failed), summary = state.error, icon = MiuixIcons.Symbol.Wlan)
                }
                TransferPhase.CLOSED -> Unit
            }
        }
    }
}

@Composable
private fun Address(state: TransferState) {
    var picked by remember { mutableStateOf<String?>(null) }
    val address = picked?.takeIf { it in state.addresses } ?: state.addresses.first()
    val link = state.link(address)
    Card(Modifier.padding(horizontal = AmrDimens.Page).padding(bottom = AmrDimens.Gap).fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(AmrDimens.Card), horizontalAlignment = Alignment.CenterHorizontally) {
            QrPicture(link, Modifier.padding(top = 4.dp, bottom = 14.dp).size(196.dp))
            Text("http://$address:${state.port}", style = MiuixTheme.textStyles.headline1, fontWeight = FontWeight.Medium, modifier = Modifier.copyOnHold(link))
            Spacer(Modifier.height(10.dp))
            Text(stringResource(R.string.transfer_code), style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            Text(state.key.chunked(4).joinToString(" "), fontFamily = FontFamily.Monospace, fontSize = 26.sp, lineHeight = 34.sp, fontWeight = FontWeight.SemiBold,
                color = MiuixTheme.colorScheme.primary, modifier = Modifier.copyOnHold(state.key))
            if (state.addresses.size > 1) Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.transfer_other_address), style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                MenuPill(state.addresses, state.addresses.indexOf(address), { picked = state.addresses[it] }, Modifier.padding(start = 8.dp))
            }
        }
    }
}

@Composable
private fun Status(state: TransferState) {
    Card(Modifier.padding(horizontal = AmrDimens.Page).padding(bottom = AmrDimens.Gap).fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            StatusDot(if (state.active > 0) AmrColors.Success else MiuixTheme.colorScheme.onSurfaceVariantSummary)
            Spacer(Modifier.width(10.dp))
            Text(stringResource(if (state.active > 0) R.string.transfer_active else R.string.transfer_ready), style = MiuixTheme.textStyles.body2, modifier = Modifier.weight(1f))
            if (state.sent > 0) Text(stringResource(R.string.transfer_sent, formatBytes(state.sent)), style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        }
    }
}

/** [text] as a code for a camera: always dark on white, with the quiet edge readers need. */
@Composable
private fun QrPicture(text: String, modifier: Modifier) {
    val code = remember(text) { QrCode.of(text) }
    val label = stringResource(R.string.transfer_qr)
    Box(modifier.clip(RoundedCornerShape(14.dp)).background(Color.White).semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxWidth().padding(12.dp).size(172.dp)) {
            val step = size.minDimension / code.size
            for (y in 0 until code.size) {
                var x = 0
                while (x < code.size) {
                    if (!code[x, y]) { x++; continue }
                    val start = x
                    while (x < code.size && code[x, y]) x++
                    drawRect(Color.Black, Offset(start * step, y * step), Size((x - start) * step + 0.5f, step + 0.5f))
                }
            }
        }
    }
}
