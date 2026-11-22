package com.clahbot.ui.design

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clahbot.R

/** Semantic colour pairs used by every status chip in the app. */
enum class AcTone(val foreground: Int, val background: Int) {
    NEUTRAL(Ds.MUTED, Ds.INPUT),
    ACCENT(Ds.LINK, Ds.SELECTED_ROW),
    SUCCESS(Ds.SUCCESS, Ds.SUCCESS_BG),
    WARN(Ds.WARN, Ds.WARN_BG),
    DANGER(Ds.DANGER_TEXT, Ds.WARN_BG);

    val fg: Color get() = Color(foreground)
    val bg: Color get() = Color(background)
}

/** Card surface with the shared radius, hairline border and 14 dp padding. */
@Composable
fun AcSurface(
    modifier: Modifier = Modifier,
    container: Color = Color(Ds.PANEL),
    borderColor: Color = Color(Ds.PANEL_BORDER),
    radiusDp: Int = Ds.RADIUS_CARD,
    padding: Int = Ds.SPACE_4,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(radiusDp.dp),
        colors = CardDefaults.cardColors(containerColor = container),
        border = BorderStroke(1.dp, borderColor),
    ) {
        Column(Modifier.fillMaxWidth().padding(padding.dp), content = content)
    }
}

@Composable
fun AcChip(
    text: String,
    tone: AcTone = AcTone.NEUTRAL,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .clip(RoundedCornerShape(999.dp))
            .background(tone.bg)
            .padding(horizontal = 7.dp, vertical = 3.dp),
    ) {
        Text(
            text,
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold,
            color = tone.fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Uppercase section label with optional trailing meta text. */
@Composable
fun AcSectionLabel(text: String, meta: String? = null) {
    Row(
        Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            color = Color(Ds.MUTED),
            letterSpacing = 0.6.sp,
            modifier = Modifier.weight(1f),
        )
        if (meta != null) {
            Text(meta, fontSize = 10.sp, color = Color(Ds.MUTED))
        }
    }
}

data class AcOption(
    val label: String,
    val selected: Boolean,
    val onClick: () -> Unit,
)

/** Compact segmented control. Options share the row evenly and keep a 36 dp body. */
@Composable
fun AcSegmented(
    options: List<AcOption>,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Ds.RADIUS_BUTTON.dp))
            .background(Color(Ds.INPUT))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        options.forEach { option ->
            Box(
                Modifier
                    .weight(1f)
                    .height(32.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (option.selected) Color(Ds.ACCENT) else Color.Transparent)
                    .clickable(onClick = option.onClick),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    option.label,
                    fontSize = 11.sp,
                    fontWeight = if (option.selected) FontWeight.Bold else FontWeight.Medium,
                    color = if (option.selected) Color.White else Color(Ds.MUTED),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Wrapping row of small choice chips (used for five-way priority pickers). */
@Composable
fun AcChoiceRow(
    options: List<AcOption>,
    modifier: Modifier = Modifier,
    spacing: Int = 6,
) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(spacing.dp)) {
        options.forEach { option ->
            Box(
                Modifier
                    .weight(1f)
                    .heightIn(min = 34.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(if (option.selected) Color(Ds.ACCENT) else Color(Ds.BUTTON))
                    .clickable(onClick = option.onClick)
                    .padding(horizontal = 4.dp, vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    option.label,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (option.selected) Color.White else Color(Ds.MUTED),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    lineHeight = 12.sp,
                )
            }
        }
    }
}

@Composable
fun AcPrimaryButton(
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(44.dp),
        shape = RoundedCornerShape(Ds.RADIUS_BUTTON.dp),
        contentPadding = ButtonDefaults.ContentPadding,
        colors = ButtonDefaults.buttonColors(
            containerColor = Color(Ds.ACCENT),
            contentColor = Color.White,
            disabledContainerColor = Color(Ds.BUTTON),
            disabledContentColor = Color(Ds.MUTED).copy(alpha = 0.5f),
        ),
    ) {
        Text(label, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

@Composable
fun AcSecondaryButton(
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(44.dp),
        shape = RoundedCornerShape(Ds.RADIUS_BUTTON.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = Color(Ds.TEXT),
            disabledContentColor = Color(Ds.MUTED).copy(alpha = 0.45f),
        ),
        border = BorderStroke(1.dp, Color(Ds.PANEL_BORDER)),
    ) {
        Text(label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/** Small 28-32 dp inline action used inside dense rows. */
@Composable
fun AcInlineAction(
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tone: AcTone = AcTone.ACCENT,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .heightIn(min = 30.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(tone.bg)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            color = if (enabled) tone.fg else Color(Ds.MUTED).copy(alpha = 0.45f),
            maxLines = 1,
        )
    }
}

/** Bordered square icon target with a 40 dp body (44 dp reachable area). */
@Composable
fun AcIconAction(
    icon: Int,
    contentDescription: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(40.dp)
            .clip(RoundedCornerShape(9.dp))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.foundation.Image(
            painterResource(icon),
            contentDescription = contentDescription,
            modifier = Modifier.size(18.dp),
            colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(
                if (enabled) Color(Ds.TEXT) else Color(Ds.MUTED).copy(alpha = 0.4f)
            ),
        )
    }
}

data class AcMenuItem(
    val label: String,
    val destructive: Boolean = false,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

/** Three-dot overflow menu. Secondary actions never take a row of their own. */
@Composable
fun AcOverflowMenu(
    items: List<AcMenuItem>,
    contentDescription: String = "More actions",
    modifier: Modifier = Modifier,
) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        AcIconAction(R.drawable.ic_more, contentDescription) { open = true }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            items.forEach { item ->
                DropdownMenuItem(
                    enabled = item.enabled,
                    text = {
                        Text(
                            item.label,
                            fontSize = 12.sp,
                            color = when {
                                !item.enabled -> Color(Ds.MUTED).copy(alpha = 0.45f)
                                item.destructive -> Color(Ds.DANGER_TEXT)
                                else -> Color(Ds.TEXT)
                            },
                        )
                    },
                    onClick = {
                        open = false
                        item.onClick()
                    },
                )
            }
        }
    }
}

/** Label on the left, value on the right. */
@Composable
fun AcKeyValueRow(
    label: String,
    value: String,
    valueTone: AcTone = AcTone.NEUTRAL,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            fontSize = 11.sp,
            color = Color(Ds.MUTED),
            modifier = Modifier.weight(1f),
        )
        Text(
            value,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = valueTone.fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** One compact metric tile: value on top, label under it. */
@Composable
fun AcMetricTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    tone: AcTone = AcTone.NEUTRAL,
) {
    Column(
        modifier
            .clip(RoundedCornerShape(Ds.RADIUS_ROW.dp))
            .background(Color(Ds.INPUT))
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Text(
            value,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            color = if (tone == AcTone.NEUTRAL) Color(Ds.TEXT) else tone.fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            label,
            fontSize = 9.sp,
            color = Color(Ds.MUTED),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Two-per-row metric grid; an odd last tile stays half width. */
@Composable
fun AcMetricGrid(metrics: List<Triple<String, String, AcTone>>, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        metrics.chunked(2).forEach { pair ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                pair.forEach { (label, value, tone) ->
                    AcMetricTile(label, value, Modifier.weight(1f), tone)
                }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

/** Header row for a collapsed/expanded sub-section. */
@Composable
fun AcDisclosureHeader(
    title: String,
    summary: String?,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .clickable(onClick = onToggle),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = Color(Ds.TEXT))
            if (summary != null) {
                Text(
                    summary,
                    fontSize = 10.sp,
                    color = Color(Ds.MUTED),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            if (expanded) "Hide" else "Show",
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Bold,
            color = Color(Ds.LINK),
        )
    }
}

@Composable
fun AcDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier.padding(vertical = 8.dp),
        thickness = 1.dp,
        color = Color(Ds.DIVIDER),
    )
}

@Composable
fun AcEmptyState(
    title: String,
    body: String,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Ds.RADIUS_ROW.dp))
            .background(Color(Ds.INPUT))
            .padding(12.dp),
    ) {
        Text(title, fontSize = 12.5.sp, fontWeight = FontWeight.Bold, color = Color(Ds.TEXT))
        Spacer(Modifier.height(3.dp))
        Text(body, fontSize = 10.5.sp, color = Color(Ds.MUTED), lineHeight = 14.sp)
        Spacer(Modifier.height(9.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            actions()
        }
    }
}

/** Small text action that keeps a 40 dp touch height without looking like a button. */
@Composable
fun AcTextAction(
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(36.dp),
        contentPadding = ButtonDefaults.TextButtonContentPadding,
    ) {
        Text(
            label,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = when {
                !enabled -> Color(Ds.MUTED).copy(alpha = 0.45f)
                destructive -> Color(Ds.DANGER_TEXT)
                else -> Color(Ds.LINK)
            },
        )
    }
}

@Composable
fun AcVerticalGap(heightDp: Int) {
    Spacer(Modifier.height(heightDp.dp))
    Unit
}

@Composable
fun AcHorizontalGap(widthDp: Int) {
    Spacer(Modifier.width(widthDp.dp))
    Unit
}

/** Shared toggle row used by settings-like switches inside cards. */
@Composable
fun AcSwitchRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 12.sp, color = Color(Ds.TEXT))
            if (subtitle != null) {
                Text(subtitle, fontSize = 9.5.sp, color = Color(Ds.MUTED))
            }
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/** Hairline container for one dense data row. */
@Composable
fun AcRowSurface(
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Ds.RADIUS_ROW.dp))
            .background(Color(Ds.INPUT))
            .border(1.dp, Color(Ds.DIVIDER), RoundedCornerShape(Ds.RADIUS_ROW.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}
