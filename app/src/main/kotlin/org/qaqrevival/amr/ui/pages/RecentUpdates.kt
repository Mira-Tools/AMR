package org.qaqrevival.amr.ui.pages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.qaqrevival.amr.R
import org.qaqrevival.amr.core.VersionChanges
import org.qaqrevival.amr.ui.AmrSheet
import org.qaqrevival.amr.ui.InlineAction
import org.qaqrevival.amr.ui.LocalAmr
import org.qaqrevival.amr.ui.Tag
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun RecentUpdatesSheet(show: Boolean, versions: List<VersionChanges>, onDismiss: () -> Unit) {
    val amr = LocalAmr.current
    AmrSheet(show, stringResource(R.string.updates_title), onDismiss) {
        val locale = LocalLocale.current
        val traditional = locale.script == "Hant" || locale.region in setOf("TW", "HK", "MO")
        LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(versions, key = { it.version }) { version ->
                Column(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "v${version.version}", style = MiuixTheme.textStyles.headline1,
                            fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f).semantics { heading() },
                        )
                        // Old release pages are pruned, but the tagged commits remain available.
                        InlineAction(stringResource(R.string.action_details), onClick = {
                            amr.openUrl("https://github.com/${amr.info.repository}/commits/v${version.version}/")
                        })
                    }
                    val changes = when {
                        locale.language != "zh" -> version.english
                        traditional -> version.traditional
                        else -> version.simplified
                    }
                    changes.forEach { change ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Tag(change.category, Modifier.padding(top = 2.dp))
                            Text(change.text, style = MiuixTheme.textStyles.body2, modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}
