package com.newmanhua.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonElevation
import androidx.compose.material3.CardColors
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CardElevation
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 对齐 web src/styles.css 的深色工作台配色 */
object AppColors {
    val bg = Color(0xFF0E1015)
    val bar = Color(0xFF14171E)
    val card = Color(0xFF171B23)
    val input = Color(0xFF11151C)
    val chip = Color(0xFF1E232D)
    val border = Color(0xFF272D39)
    val inputBorder = Color(0xFF333A48)
    val text = Color(0xFFE6E9F0)
    val sub = Color(0xFF7F8899)
    val dim = Color(0xFF636C7D)
    val accent = Color(0xFFE8503A)
    val accentLight = Color(0xFFFF6A52)
    val purple = Color(0xFF6D5CE7)
    val blue = Color(0xFF8AB4FF)
    val danger = Color(0xFFFF8A72)
}

/** 对齐 web 的深色配色与圆角/层级；包内同名组件覆盖 M3 默认按钮与卡片外观 */
@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val scheme = darkColorScheme(
        primary = AppColors.accent,
        onPrimary = Color.White,
        primaryContainer = Color(0xFF3A2220),
        onPrimaryContainer = Color(0xFFFFB4A2),
        secondary = AppColors.purple,
        onSecondary = Color.White,
        secondaryContainer = Color(0xFF2A2548),
        onSecondaryContainer = Color(0xFFD6D0FF),
        background = AppColors.bg,
        onBackground = AppColors.text,
        surface = AppColors.bar,
        onSurface = AppColors.text,
        surfaceVariant = AppColors.card,
        onSurfaceVariant = AppColors.sub,
        surfaceContainerLowest = AppColors.bg,
        surfaceContainerLow = AppColors.input,
        surfaceContainer = AppColors.card,
        surfaceContainerHigh = AppColors.chip,
        surfaceContainerHighest = Color(0xFF242A36),
        outline = AppColors.inputBorder,
        outlineVariant = AppColors.border,
        error = AppColors.danger,
        onError = Color(0xFF2A1B1B),
        errorContainer = Color(0xFF3A2220),
        onErrorContainer = Color(0xFFFFB4A2),
        scrim = Color(0x99000000),
    )
    MaterialTheme(colorScheme = scheme, content = content)
}

/** 主按钮：web button.primary 珊瑚红 */
@Composable
fun Button(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(8.dp),
    colors: ButtonColors = ButtonDefaults.buttonColors(
        containerColor = AppColors.accent,
        contentColor = Color.White,
        disabledContainerColor = AppColors.accent.copy(alpha = 0.35f),
        disabledContentColor = Color.White.copy(alpha = 0.55f),
    ),
    elevation: ButtonElevation? = null,
    border: BorderStroke? = null,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable RowScope.() -> Unit,
) = androidx.compose.material3.Button(
    onClick = onClick, modifier = modifier, enabled = enabled, shape = shape,
    colors = colors, elevation = elevation, border = border,
    contentPadding = contentPadding, content = content,
)

/** 次按钮：web button.ghost 深灰底 + 灰描边 */
@Composable
fun OutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(8.dp),
    colors: ButtonColors = ButtonDefaults.outlinedButtonColors(
        containerColor = AppColors.chip,
        contentColor = AppColors.text,
        disabledContainerColor = AppColors.chip.copy(alpha = 0.45f),
        disabledContentColor = AppColors.sub.copy(alpha = 0.5f),
    ),
    elevation: ButtonElevation? = null,
    border: BorderStroke? = BorderStroke(1.dp, AppColors.inputBorder),
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable RowScope.() -> Unit,
) = androidx.compose.material3.OutlinedButton(
    onClick = onClick, modifier = modifier, enabled = enabled, shape = shape,
    colors = colors, elevation = elevation, border = border,
    contentPadding = contentPadding, content = content,
)

/** 轻量文字按钮：web button.text-btn / button.mini */
@Composable
fun TextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(6.dp),
    colors: ButtonColors = ButtonDefaults.textButtonColors(
        contentColor = AppColors.blue,
        disabledContentColor = AppColors.dim,
    ),
    elevation: ButtonElevation? = null,
    border: BorderStroke? = null,
    contentPadding: PaddingValues = ButtonDefaults.TextButtonContentPadding,
    content: @Composable RowScope.() -> Unit,
) = androidx.compose.material3.TextButton(
    onClick = onClick, modifier = modifier, enabled = enabled, shape = shape,
    colors = colors, elevation = elevation, border = border,
    contentPadding = contentPadding, content = content,
)

/** 筛选标签：web .chip / FilterChip */
@Composable
fun FilterChip(
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(16.dp),
    colors: androidx.compose.material3.SelectableChipColors = FilterChipDefaults.filterChipColors(
        selectedContainerColor = Color(0xFF3A2220),
        selectedLabelColor = Color(0xFFFFB4A2),
        containerColor = AppColors.chip,
        labelColor = AppColors.sub,
        disabledContainerColor = AppColors.chip.copy(alpha = 0.45f),
        disabledLabelColor = AppColors.dim,
    ),
    elevation: androidx.compose.material3.SelectableChipElevation? = null,
    border: BorderStroke? = BorderStroke(
        1.dp,
        if (selected) AppColors.accent.copy(alpha = 0.7f) else AppColors.inputBorder,
    ),
    leadingIcon: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    label: @Composable () -> Unit,
) = androidx.compose.material3.FilterChip(
    selected = selected, onClick = onClick, modifier = modifier, enabled = enabled,
    shape = shape, colors = colors, elevation = elevation, border = border,
    leadingIcon = leadingIcon, trailingIcon = trailingIcon, label = label,
)

/** 卡片：web .card #171b23 + 1px #272d39 描边 + 12px 圆角 */
@Composable
fun Card(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(12.dp),
    colors: CardColors = CardDefaults.cardColors(containerColor = AppColors.card),
    elevation: CardElevation = CardDefaults.cardElevation(),
    border: BorderStroke? = BorderStroke(1.dp, AppColors.border),
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) = androidx.compose.material3.Card(
    modifier = modifier, shape = shape, colors = colors, elevation = elevation,
    border = border, content = content,
)

/** 页面标题：对齐 web .page-head h1 / p */
@Composable
fun PageHeading(title: String, subtitle: String? = null) {
    Column {
        androidx.compose.material3.Text(
            title, fontSize = 19.sp, fontWeight = FontWeight.Bold, color = AppColors.text,
        )
        if (!subtitle.isNullOrBlank()) {
            androidx.compose.material3.Text(
                subtitle, fontSize = 12.sp, color = AppColors.sub, lineHeight = 18.sp,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

/** 卡片内小节标题：对齐 web .card h2 */
@Composable
fun SectionHeading(title: String, trailing: @Composable (() -> Unit)? = null) {
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        androidx.compose.material3.Text(
            title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = AppColors.text,
        )
        if (trailing != null) {
            Spacer(Modifier.weight(1f))
            trailing()
        }
    }
}

/** 说明文字：对齐 web .hint */
@Composable
fun HintText(text: String, modifier: Modifier = Modifier) {
    androidx.compose.material3.Text(
        text, fontSize = 12.sp, color = AppColors.sub, lineHeight = 18.sp, modifier = modifier,
    )
}
