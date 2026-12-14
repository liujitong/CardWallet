package xyz.mlxkj.cradwallet.ui.component

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import androidx.compose.ui.platform.LocalContext
import xyz.mlxkj.cradwallet.data.entity.Bank
import xyz.mlxkj.cradwallet.data.entity.CardFace
import xyz.mlxkj.cradwallet.data.entity.CardFaceType
import xyz.mlxkj.cradwallet.data.entity.CardOrganization
import xyz.mlxkj.cradwallet.data.entity.CardOrganizationLogo
import xyz.mlxkj.cradwallet.util.CardFormatter

/**
 * 银行卡卡片组件
 *
 * 两种显示模式：
 * - CUSTOM（自定义卡面）：仅显示卡面图片，不加任何覆盖层
 * - PRESET（模板）：左上角银行横板 Logo + 中央卡号 + 右下角卡组织 Logo + 左下角卡片等级
 *
 * 5.0 起卡号、卡种、卡组织、等级、卡面图都在 [CardFace] 上，本组件直接接收一个
 * [CardFace]（可能为 null——迁移失败或数据损坏时）。卡面为空时退化为只显示银行标识，
 * 不出现空白块，也不显示「null」字样。
 */
@Composable
fun BankCardItem(
    face: CardFace?,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    bank: Bank? = null,
    logo: CardOrganizationLogo? = null
) {
    val isCustom = face?.cardFaceType == CardFaceType.CUSTOM && face?.cardFaceImage != null

    if (isCustom && face != null) {
        // ─── 自定义卡面模式：仅显示图片 ───
        CustomCardFace(face, modifier)
    } else {
        // ─── 模板模式 ───
        TemplateCardFace(face, compact, bank, logo, modifier)
    }
}

/**
 * 自定义卡面：仅显示图片，无任何覆盖
 */
@Composable
private fun CustomCardFace(
    face: CardFace,
    modifier: Modifier = Modifier
) {
    val customImage: ImageBitmap? = face.cardFaceImage?.let { bytes ->
        remember(bytes) {
            xyz.mlxkj.cradwallet.util.ImageUtils.safeDecodeAsImageBitmap(bytes)
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(1.586f)
            .clip(RoundedCornerShape(16.dp))
    ) {
        if (customImage != null) {
            Image(
                bitmap = customImage,
                contentDescription = null,
                modifier = Modifier
                    .matchParentSize()
                    .clip(RoundedCornerShape(16.dp)),
                contentScale = ContentScale.Crop
            )
        } else {
            // fallback：使用当前主题表面色
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            )
        }
    }
}

/**
 * 模板卡面：银行横板 Logo + 卡号 + 卡组织 Logo + 卡片等级
 *
 * [face] 为 null 时（没有卡面记录）只渲染银行标识，卡号/卡种/等级区域留空，
 * 不抛异常、不显示 null。
 */
@Composable
private fun TemplateCardFace(
    face: CardFace?,
    compact: Boolean,
    bank: Bank?,
    logo: CardOrganizationLogo?,
    modifier: Modifier = Modifier
) {
    val brandColor = remember(bank?.brandColor) {
        try {
            Color(android.graphics.Color.parseColor(bank?.brandColor ?: "#FF4657D8"))
        } catch (_: Exception) {
            Color(0xFF4657D8)
        }
    }
    val textColor = if (brandColor.luminance() < 0.56f) Color.White else Color(0xFF151821)
    val subTextColor = textColor.copy(alpha = 0.72f)
    val pad = if (compact) 14.dp else 20.dp

    // 卡面为空时这些信息都没有，统一用空串，渲染层自然留空
    val numberText = face?.cardNumber?.let { CardFormatter.maskCardNumber(it) }.orEmpty()
    val nameText = face?.cardName.orEmpty()
    val levelText = face?.cardLevel?.takeIf { it.isNotBlank() }
    val organization = face?.cardOrganization ?: CardOrganization.OTHER

    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(if (compact) 2.2f else 1.586f)
            .clip(RoundedCornerShape(20.dp))
            .background(
                Brush.linearGradient(
                    listOf(
                        brandColor.copy(alpha = if (brandColor.alpha < 1f) brandColor.alpha else 0.96f),
                        brandColor.copy(red = (brandColor.red * 0.62f).coerceIn(0f, 1f),
                            green = (brandColor.green * 0.62f).coerceIn(0f, 1f),
                            blue = (brandColor.blue * 0.72f).coerceIn(0f, 1f))
                    )
                )
            )
            .border(1.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(20.dp)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = pad, vertical = pad),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // ─── 顶部：银行横板 Logo ───
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Start,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Color.White.copy(alpha = 0.92f)
                ) {
                    Box(Modifier.padding(horizontal = 8.dp, vertical = 3.dp)) {
                        BankHorizontalLogo(bank = bank, compact = compact)
                    }
                }
            }

            // ─── 中部：卡号（仅非 compact 模式显示） ───
            if (!compact && numberText.isNotBlank()) {
                Text(
                    text = numberText,
                    color = textColor.copy(alpha = 0.9f),
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 2.sp
                )
            }

            // ─── 底部：左侧卡片等级 + 右侧卡组织 Logo ───
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom
            ) {
                // 左下角：卡片等级 + 卡种名称
                Column {
                    if (nameText.isNotBlank()) {
                        Text(
                            text = nameText,
                            color = textColor.copy(alpha = 0.9f),
                            fontSize = if (compact) 11.sp else 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (!levelText.isNullOrEmpty()) {
                        Text(
                            text = CardFormatter.levelDisplayName(levelText),
                            color = subTextColor,
                            fontSize = 10.sp,
                            maxLines = 1
                        )
                    }
                }

                // 右下角：卡组织 Logo
                CardOrganizationBadge(organization = organization, logo = logo)

                if (compact) {
                    Spacer(Modifier.width(8.dp))
                    val tail = face?.cardNumber?.takeLast(4)
                    if (!tail.isNullOrEmpty()) {
                        Text(
                            text = "**** $tail",
                            color = textColor.copy(alpha = 0.8f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }
        }
    }
}

/**
 * 银行横板 Logo
 *
 * 渲染为品牌色圆角矩形 + 白色圆形内嵌首字 + 银行名称
 */
@Composable
fun BankHorizontalLogo(
    bank: Bank?,
    compact: Boolean
) {
    if (bank == null) return

    val brandColor = try {
        Color(android.graphics.Color.parseColor(bank.brandColor))
    } catch (_: Exception) {
        Color(0xFF888888)
    }

    val height = if (compact) 28.dp else 36.dp

    val hasData = bank.horizontalLogoData != null && bank.horizontalLogoData.isNotEmpty()
    val hasSvg = bank.horizontalLogoSvg.isNotBlank()

    if (hasData) {
        val bitmap = remember(bank.horizontalLogoData) {
            BitmapFactory.decodeByteArray(bank.horizontalLogoData, 0, bank.horizontalLogoData.size)
        }
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = bank.displayName,
                modifier = Modifier
                    .height(height)
                    .clip(RoundedCornerShape(6.dp)),
                contentScale = ContentScale.Fit
            )
            return
        }
    }

    if (hasSvg) {
        val svgBytes = remember(bank.horizontalLogoSvg) { bank.horizontalLogoSvg.toByteArray() }
        AsyncImage(
            model = ImageRequest.Builder(LocalContext.current)
                .data(svgBytes)
                .build(),
            contentDescription = bank.displayName,
            modifier = Modifier
                .height(height)
                .clip(RoundedCornerShape(6.dp)),
            contentScale = ContentScale.Fit
        )
        return
    }

    // 回退：品牌色圆角矩形 + 白色圆形内嵌首字 + 银行名称
    val shortName = bank.displayName.removePrefix("中国")
    val firstChar = bank.displayName.drop("中国".length).take(1)
        .ifEmpty { bank.displayName.take(1) }

    val fontSize = if (compact) 10.sp else 12.sp
    val circleSize = if (compact) 18.dp else 24.dp
    val charFontSize = if (compact) 10.sp else 13.sp

    Box(
        modifier = Modifier
            .height(height)
            .clip(RoundedCornerShape(6.dp))
            .background(brandColor),
        contentAlignment = Alignment.CenterStart
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(horizontal = 8.dp)
        ) {
            // 白色圆形 + 首字
            Box(
                modifier = Modifier
                    .size(circleSize)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.2f)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = firstChar,
                    color = Color.White,
                    fontSize = charFontSize,
                    fontWeight = FontWeight.Bold
                )
            }
            // 银行名称
            Text(
                text = shortName,
                color = Color.White,
                fontSize = fontSize,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * 银行小 Logo
 *
 * 渲染优先级：smallLogoData（二进制图片）→ smallLogoSvg（SVG 矢量）→ 中性灰文字回退
 */
@Composable
fun BankSmallLogo(
    bank: Bank?,
    compact: Boolean
) {
    if (bank == null) return

    val size = if (compact) 24.dp else 32.dp

    val hasData = bank.smallLogoData != null && bank.smallLogoData.isNotEmpty()
    val hasSvg = bank.smallLogoSvg.isNotBlank()

    if (hasData) {
        val bitmap = remember(bank.smallLogoData) {
            BitmapFactory.decodeByteArray(bank.smallLogoData, 0, bank.smallLogoData.size)
        }
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = bank.displayName,
                modifier = Modifier
                    .size(size)
                    .clip(RoundedCornerShape(6.dp)),
                contentScale = ContentScale.Fit
            )
            return
        }
    }

    if (hasSvg) {
        val svgBytes = remember(bank.smallLogoSvg) { bank.smallLogoSvg.toByteArray() }
        AsyncImage(
            model = ImageRequest.Builder(LocalContext.current)
                .data(svgBytes)
                .build(),
            contentDescription = bank.displayName,
            modifier = Modifier
                .size(size)
                .clip(RoundedCornerShape(6.dp)),
            contentScale = ContentScale.Fit
        )
        return
    }

    // 回退：中性灰圆形 + 首字
    val firstChar = bank.displayName.drop("中国".length).take(1)
        .ifEmpty { bank.displayName.take(1) }

    val charFontSize = if (compact) 10.sp else 13.sp

    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(Color(0xFF888888)),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = firstChar,
            color = Color.White,
            fontSize = charFontSize,
            fontWeight = FontWeight.Bold
        )
    }
}

/**
 * 资产页使用的银行标识组合。白色底板保证含黑色文字的横版 SVG 在深色模式下仍清晰。
 */
@Composable
fun BankLogoLockup(bank: Bank?, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = Color(0xFFEFF1F8),
        tonalElevation = 0.dp
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 10.dp, vertical = 7.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            BankHorizontalLogo(bank = bank, compact = true)
            if (bank == null) {
                Text("?", color = Color(0xFF343743), fontWeight = FontWeight.Bold)
            }
        }
    }
}

/**
 * 卡组织标识徽章
 *
 * 渲染优先级：imageData（二进制图片）→ svgData（SVG 矢量）→ 文字回退
 */
@Composable
fun CardOrganizationBadge(
    organization: CardOrganization,
    logo: CardOrganizationLogo? = null
) {
    val bgColor = defaultBgColor(organization)

    // 优先使用二进制图片
    val hasImageData = logo?.imageData != null && logo.imageData.isNotEmpty()
    if (hasImageData) {
        val bitmap = remember(logo!!.imageData) {
            BitmapFactory.decodeByteArray(logo.imageData, 0, logo.imageData.size)
        }
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = logo.displayName,
                modifier = Modifier
                    .height(20.dp)
                    .widthIn(min = 32.dp, max = 48.dp)
                    .clip(RoundedCornerShape(4.dp)),
                contentScale = ContentScale.Fit
            )
            return
        }
    }

    // 其次使用 SVG 数据
    val hasSvg = !logo?.svgData.isNullOrBlank()
    if (hasSvg) {
        val svgBytes = remember(logo!!.svgData) { logo.svgData.toByteArray() }
        AsyncImage(
            model = ImageRequest.Builder(LocalContext.current)
                .data(svgBytes)
                .build(),
            contentDescription = logo.displayName,
            modifier = Modifier
                .height(20.dp)
                .widthIn(min = 32.dp, max = 48.dp)
                .clip(RoundedCornerShape(4.dp)),
            contentScale = ContentScale.Fit
        )
        return
    }

    // 文字回退
    val text = logo?.displayName?.ifEmpty { defaultText(organization) } ?: defaultText(organization)
    if (text.isNotEmpty()) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(4.dp))
                .background(bgColor.copy(alpha = 0.9f))
                .padding(horizontal = 8.dp, vertical = 3.dp)
        ) {
            Text(
                text = text,
                color = Color.White,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

private fun defaultText(organization: CardOrganization): String = when (organization) {
    CardOrganization.UNIONPAY -> "银联"
    CardOrganization.VISA -> "VISA"
    CardOrganization.MASTERCARD -> "MC"
    CardOrganization.AMEX -> "AMEX"
    CardOrganization.JCB -> "JCB"
    CardOrganization.OTHER -> ""
}

private fun defaultBgColor(organization: CardOrganization): Color = when (organization) {
    CardOrganization.UNIONPAY -> Color(0xFFD32F2F)
    CardOrganization.VISA -> Color(0xFF1A1F71)
    CardOrganization.MASTERCARD -> Color(0xFFEB001B)
    CardOrganization.AMEX -> Color(0xFF006FCF)
    CardOrganization.JCB -> Color(0xFF0E4C96)
    CardOrganization.OTHER -> Color.Transparent
}
