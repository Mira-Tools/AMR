package org.qaqrevival.amr.ui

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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.qaqrevival.amr.library.ContentTypes
import org.qaqrevival.amr.library.LibraryMod
import org.qaqrevival.amr.library.ModInfo
import org.qaqrevival.amr.library.PartRef
import org.qaqrevival.amr.ui.pages.PartThumbnail
import top.yukonga.miuix.kmp.basic.DropdownImpl
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowListPopup

// Lists of what is in use, in a preset or in a check are laid out by whose they are.

private const val STORY = "story|"
private const val TYPE = "type|"

/** What a version is listed under: its operator, the one story it is for, or its kind. */
fun ownerOf(amr: AmrController, info: ModInfo): String =
    info.characters.firstOrNull() ?: amr.resources.storyIds(info).singleOrNull()?.let { STORY + it } ?: (TYPE + ContentTypes.classify(info.file.logical))

/** The same for a part no version here is for. */
fun ownerOf(amr: AmrController, part: PartRef): String =
    org.qaqrevival.amr.unity.ark.LogicalPath.characterIds(part.logical).firstNotNullOfOrNull { amr.operator(it)?.id }
        ?: amr.resources.portraitOwner(part.logical)?.let { amr.operator(it)?.id }
        ?: keyStories(amr, part.logical, part.key).singleOrNull()?.let { STORY + it }
        ?: (TYPE + ContentTypes.classify(part.logical))

@Composable
fun ownerName(owner: String): String = when {
    owner.startsWith(STORY) -> storyTitle(owner.removePrefix(STORY))
    owner.startsWith(TYPE) -> stringResource(ContentTypes.label(owner.removePrefix(TYPE)))
    else -> LocalAmr.current.operator(owner)?.let { operatorName(it) } ?: owner
}

/** "Coral Coast · Artwork", "Voice · Chinese": a part where its operator or story is named already. */
@Composable
fun partName(part: PartRef): String {
    val label = partLabel(part.key, part.logical)
    if (ContentTypes.voiceFolder(part.logical) != null) return stringResource(ContentTypes.label(ContentTypes.VOICE)) + " · " + label
    // The default look goes without saying; an outfit is named by its `#`.
    if ('#' !in part.key && '@' !in part.key) return label
    return org.qaqrevival.amr.ui.viewer.outfitName(org.qaqrevival.amr.ui.viewer.outfitKey(LocalAmr.current, org.qaqrevival.amr.library.partOutfit(part.key))) + " · " + label
}

/** Operators first, then stories, then the rest, each in the order they come. */
fun <T> byOwner(items: List<T>, owner: (T) -> String): List<Pair<String, List<T>>> = items.groupBy(owner).toList()
    .sortedBy { (key, _) -> if (key.startsWith(STORY)) 1 else if (key.startsWith(TYPE)) 2 else 0 }

fun ownerRoute(owner: String): Route? = when {
    owner.startsWith(STORY) -> Route.Story(owner.removePrefix(STORY))
    owner.startsWith(TYPE) -> null
    else -> Route.Operator(owner)
}

/** [items] as the rows of one card under the name of their owner. */
fun <T> LazyListScope.ownerCard(owner: String, items: List<T>, id: (T) -> Any, trailing: @Composable () -> Unit = {}, row: @Composable (T) -> Unit) {
    item("owner:$owner") {
        val navigator = LocalNavigator.current
        val route = ownerRoute(owner)
        Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(start = AmrDimens.Page + 16.dp, end = AmrDimens.Page), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f, fill = false).clip(RoundedCornerShape(8.dp)).clickable(enabled = route != null) { route?.let(navigator::push) }.padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(ownerName(owner), style = MiuixTheme.textStyles.subtitle, fontWeight = FontWeight.Medium, color = MiuixTheme.colorScheme.onBackgroundVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if (route != null) Icon(symbol(MiuixIcons.Symbol.ChevronForward), contentDescription = null, tint = MiuixTheme.colorScheme.onBackgroundVariant, modifier = Modifier.padding(start = 2.dp).size(12.dp))
            }
            Spacer(Modifier.weight(0.01f))
            trailing()
        }
    }
    items(items.size, key = { "owned:$owner:${id(items[it])}" }) { i -> Box(Modifier.cardSegment(i, items.size)) { row(items[i]) } }
    item("owned-gap:$owner") { Spacer(Modifier.size(AmrDimens.Gap)) }
}

/**
 * A part and what it has: its picture, what the part is, and the version's name.
 *
 * @param mod null for the game's own, or for a version that is not here.
 */
@Composable
fun ChoiceRow(
    mod: LibraryMod?, part: PartRef?, title: String, summary: String, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null,
    accent: Boolean = false, tags: @Composable () -> Unit = {}, trailing: @Composable () -> Unit = {},
) {
    Row(
        modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(start = 12.dp, end = 8.dp, top = 9.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (mod != null) ModThumbnail(mod, Modifier.size(52.dp))
        else if (part != null) PartThumbnail(null, part.logical, part.key, Modifier.size(52.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MiuixTheme.textStyles.headline2, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(Modifier.padding(top = 3.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(summary, style = MiuixTheme.textStyles.footnote1, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (accent) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary, modifier = Modifier.weight(1f, fill = false))
                tags()
            }
        }
        trailing()
    }
}

/** A few of [mods] beside each other, and how many more there are. */
@Composable
fun PictureStrip(mods: List<LibraryMod>, modifier: Modifier = Modifier, max: Int = 5) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        val shown = if (mods.size > max) mods.take(max - 1) else mods
        for (mod in shown) key(mod.id) { ModThumbnail(mod, Modifier.weight(1f).heightIn(min = 60.dp, max = 60.dp), corner = 10.dp) }
        if (mods.size > shown.size) Box(
            Modifier.weight(1f).heightIn(min = 60.dp, max = 60.dp).clip(RoundedCornerShape(10.dp)).background(MiuixTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) { Text("+${mods.size - shown.size}", style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Medium, color = MiuixTheme.colorScheme.onSurfaceContainerHigh) }
        else repeat(max - shown.size) { Spacer(Modifier.weight(1f)) }
    }
}

/** A small value that opens its choices when tapped, for forms in sheets and dialogs. */
@Composable
fun MenuPill(options: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    val scheme = MiuixTheme.colorScheme
    Box(modifier) {
        Row(
            Modifier.clip(CircleShape).background(scheme.onSurface.copy(alpha = 0.06f)).clickable { open = true }.padding(horizontal = 14.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(options.getOrElse(selected) { "" }, style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Medium, maxLines = 1)
            Icon(symbol(MiuixIcons.Symbol.ChevronForward), contentDescription = null, tint = scheme.onSurfaceVariantSummary, modifier = Modifier.padding(start = 4.dp).size(12.dp).rotate(90f))
        }
        WindowListPopup(show = open, alignment = PopupPositionProvider.Align.End, onDismissRequest = { open = false }) {
            ListPopupColumn {
                options.forEachIndexed { i, option ->
                    DropdownImpl(text = option, optionSize = options.size, isSelected = i == selected, index = i, onSelectedIndexChange = {
                        open = false
                        onSelect(it)
                    })
                }
            }
        }
    }
}

/** Two or three words to pick one of, all in view. */
@Composable
fun Segments(options: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    val scheme = MiuixTheme.colorScheme
    Row(modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(scheme.onSurface.copy(alpha = 0.06f)).padding(3.dp)) {
        options.forEachIndexed { i, option ->
            val on = i == selected
            Box(
                Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(if (on) scheme.surfaceContainer else androidx.compose.ui.graphics.Color.Transparent)
                    .clickable { onSelect(i) }.padding(horizontal = 4.dp, vertical = 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(option, style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (on) scheme.primary else scheme.onSurfaceVariantSummary)
            }
        }
    }
}
