package org.qaqrevival.amr.ui.pages

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.qaqrevival.amr.R
import org.qaqrevival.amr.library.ContentTypes
import org.qaqrevival.amr.ui.AmrDialog
import org.qaqrevival.amr.ui.resourceName
import org.qaqrevival.amr.ui.voiceLabel
import org.qaqrevival.amr.work.TargetQuestion
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Asks which of several places in the game an imported file is for. The import waits for the answer. */
@Composable
internal fun TargetDialog(show: Boolean, question: TargetQuestion?, onAnswer: (Set<Int>) -> Unit) {
    val options = question?.options.orEmpty()
    val voices = options.isNotEmpty() && options.all { ContentTypes.classify(it) == ContentTypes.VOICE }
    // Every language of a voice is the likely answer; of different places only one can be meant.
    var chosen by remember(question) { mutableStateOf(if (question?.several == true) options.indices.toSet() else emptySet()) }
    AmrDialog(
        show = show,
        title = stringResource(if (voices) R.string.target_languages_title else R.string.target_title),
        summary = if (voices) stringResource(R.string.target_languages_summary)
            else stringResource(R.string.target_summary, question?.files?.firstOrNull().orEmpty()),
        onDismissRequest = { onAnswer(emptySet()) },
        dismiss = stringResource(if (question?.own == true) R.string.target_keep else R.string.target_skip),
        confirm = stringResource(R.string.action_import),
        confirmEnabled = chosen.isNotEmpty(),
        onConfirm = { onAnswer(chosen) },
    ) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
            itemsIndexed(options) { i, logical ->
                val ticked = i in chosen
                val toggle = {
                    chosen = if (question?.several != true) setOf(i) else if (ticked) chosen - i else chosen + i
                }
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = toggle).padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(state = ToggleableState(ticked), onClick = toggle)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (voices) stringResource(voiceLabel(ContentTypes.voiceFolder(logical).orEmpty())) else resourceName(logical),
                            style = MiuixTheme.textStyles.body1, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            logical.removeSuffix(".ab"),
                            style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 1, overflow = TextOverflow.StartEllipsis,
                        )
                    }
                }
            }
        }
    }
}
