package org.qaqrevival.amr.ui.pages

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.qaqrevival.amr.R
import org.qaqrevival.amr.core.ArtworkQuality
import org.qaqrevival.amr.core.QualityScope
import org.qaqrevival.amr.library.WHOLE_FILE
import org.qaqrevival.amr.ui.AmrController
import org.qaqrevival.amr.ui.EmptyState
import org.qaqrevival.amr.ui.Footnote
import org.qaqrevival.amr.ui.LocalAmr
import org.qaqrevival.amr.ui.LocalNavigator
import org.qaqrevival.amr.ui.PageScaffold
import org.qaqrevival.amr.ui.Route
import org.qaqrevival.amr.ui.Section
import org.qaqrevival.amr.ui.Wide
import org.qaqrevival.amr.ui.ownerName
import org.qaqrevival.amr.ui.partLabel
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** What was switched on by itself: operators, each with all of its forms, and then bundles and parts. */
internal fun hdOwn(amr: AmrController, quality: ArtworkQuality): List<QualityScope> =
    quality.enabledOperators.groupBy { amr.operator(it)?.id ?: it }.toSortedMap().map { (id, ids) ->
        QualityScope(operators = amr.operator(id)?.resourceIds ?: ids.toSet())
    } + quality.ownParts

/** Operators and parts with HD switched on one by one. The master switch has no say over them. */
@Composable
fun HdOwnPage() {
    val amr = LocalAmr.current
    val navigator = LocalNavigator.current
    val settings by amr.settings.collectAsState()
    val own = hdOwn(amr, settings.quality)
    // One switched off here stays in sight until the page is left, in case it was a slip.
    var seen by remember { mutableStateOf(own) }
    val added = own - seen.toSet()
    if (added.isNotEmpty()) seen = seen + added
    val (operators, parts) = seen.partition { it.operators.isNotEmpty() }
    PageScaffold(title = stringResource(R.string.hd_own_title), maxWidth = Wide.Column, onBack = { navigator.pop() }) { padding, modifier ->
        LazyColumn(modifier = modifier, contentPadding = padding) {
            if (seen.isEmpty()) item("empty") {
                EmptyState(stringResource(R.string.hd_own_empty), summary = stringResource(R.string.hd_own_empty_hint))
            } else {
                if (operators.isNotEmpty()) item("operators") {
                    Section(stringResource(R.string.hd_own_operators)) {
                        for (scope in operators) {
                            val id = scope.operators.firstNotNullOfOrNull { amr.operator(it)?.id } ?: scope.operators.first()
                            OwnRow(scope, ownerName(id), stringResource(R.string.quality_operator_hint)) { navigator.push(Route.Operator(id)) }
                        }
                    }
                }
                if (parts.isNotEmpty()) item("parts") {
                    Section(stringResource(R.string.hd_own_parts)) {
                        for (scope in parts) {
                            val logical = checkNotNull(scope.logical)
                            val key = scope.part ?: WHOLE_FILE
                            OwnRow(scope, partLabel(key, logical), partOwner(logical, key)) { navigator.push(Route.Part(logical, key)) }
                        }
                    }
                }
                item("hint") { Footnote(stringResource(R.string.hd_own_hint)) }
            }
        }
    }
}

@Composable
private fun OwnRow(scope: QualityScope, title: String, summary: String, onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MiuixTheme.textStyles.body1, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(summary, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        QualityToggle(scope, title)
    }
}
