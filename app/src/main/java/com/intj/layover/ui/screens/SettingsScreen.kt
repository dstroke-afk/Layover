package com.intj.layover.ui.screens

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Wallpaper
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.intj.layover.navigation.LayoverBackground
import com.intj.layover.navigation.LocalCustomBackgroundBitmap
import com.intj.layover.ui.components.decodeSampledBitmapFromUri
import com.intj.layover.ui.theme.LayoverTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal const val BACKGROUND_MIN_ZOOM = 1f
internal const val BACKGROUND_MAX_ZOOM = 5f
internal const val BACKGROUND_MAX_SHORT_EDGE_PX = 1080
internal const val BACKGROUND_MAX_LONG_EDGE_PX = 2400
private const val BACKGROUND_SOURCE_MAX_DIM = 2400
private const val BACKGROUND_JPEG_QUALITY = 90

internal data class BackgroundViewportGeometry(
    val coverScale: Float,
    val scaledWidth: Float,
    val scaledHeight: Float,
    val requiredLocalWidth: Float,
    val requiredLocalHeight: Float
)

/**
 * Computes cover scale and image-space dimensions so the rotated source image completely fills
 * the rectangular viewport ([viewportWidth] x [viewportHeight]) at [zoom] >= 1f without leaving
 * empty corners at any rotation angle.
 */
internal fun computeBackgroundViewportGeometry(
    srcWidth: Float,
    srcHeight: Float,
    viewportWidth: Float,
    viewportHeight: Float,
    zoom: Float,
    rotationDegrees: Float
): BackgroundViewportGeometry {
    val safeSrcW = srcWidth.coerceAtLeast(1f)
    val safeSrcH = srcHeight.coerceAtLeast(1f)
    val safeVpW = viewportWidth.coerceAtLeast(1f)
    val safeVpH = viewportHeight.coerceAtLeast(1f)
    val safeZoom = zoom.coerceIn(BACKGROUND_MIN_ZOOM, BACKGROUND_MAX_ZOOM)

    val rad = Math.toRadians(rotationDegrees.toDouble())
    val absCos = abs(cos(rad)).toFloat()
    val absSin = abs(sin(rad)).toFloat()

    val requiredLocalW = safeVpW * absCos + safeVpH * absSin
    val requiredLocalH = safeVpW * absSin + safeVpH * absCos

    val coverScale = max(requiredLocalW / safeSrcW, requiredLocalH / safeSrcH)
    val totalScale = coverScale * safeZoom
    return BackgroundViewportGeometry(
        coverScale = coverScale,
        scaledWidth = safeSrcW * totalScale,
        scaledHeight = safeSrcH * totalScale,
        requiredLocalWidth = requiredLocalW,
        requiredLocalHeight = requiredLocalH
    )
}

/**
 * Clamps a screen-space pan offset so all four corners of the viewport remain covered by the
 * transformed image at any zoom and rotation angle.
 */
internal fun clampBackgroundPanOffset(
    rawPan: Offset,
    srcWidth: Float,
    srcHeight: Float,
    viewportWidth: Float,
    viewportHeight: Float,
    zoom: Float,
    rotationDegrees: Float
): Offset {
    val geom = computeBackgroundViewportGeometry(
        srcWidth = srcWidth,
        srcHeight = srcHeight,
        viewportWidth = viewportWidth,
        viewportHeight = viewportHeight,
        zoom = zoom,
        rotationDegrees = rotationDegrees
    )
    val maxLocalPanX = max(0f, (geom.scaledWidth - geom.requiredLocalWidth) / 2f)
    val maxLocalPanY = max(0f, (geom.scaledHeight - geom.requiredLocalHeight) / 2f)

    val rad = Math.toRadians(rotationDegrees.toDouble())
    val cosA = cos(rad).toFloat()
    val sinA = sin(rad).toFloat()

    // Rotate screen-space pan into image-local coordinates (-theta)
    val localX = rawPan.x * cosA + rawPan.y * sinA
    val localY = -rawPan.x * sinA + rawPan.y * cosA

    val clampedLocalX = localX.coerceIn(-maxLocalPanX, maxLocalPanX)
    val clampedLocalY = localY.coerceIn(-maxLocalPanY, maxLocalPanY)

    // Rotate clamped local coordinates back to screen space (+theta)
    val screenX = clampedLocalX * cosA - clampedLocalY * sinA
    val screenY = clampedLocalX * sinA + clampedLocalY * cosA
    return Offset(screenX, screenY)
}

/**
 * Computes rendered output dimensions preserving the exact viewport aspect ratio while capping
 * the short edge at [maxShortEdge] (default 1080px) and the long edge at [maxLongEdge] (default 2400px).
 */
internal fun computeBackgroundOutputSize(
    viewportWidth: Int,
    viewportHeight: Int,
    maxShortEdge: Int = BACKGROUND_MAX_SHORT_EDGE_PX,
    maxLongEdge: Int = BACKGROUND_MAX_LONG_EDGE_PX
): Pair<Int, Int> {
    val safeW = viewportWidth.coerceAtLeast(1).toFloat()
    val safeH = viewportHeight.coerceAtLeast(1).toFloat()
    val shortSide = min(safeW, safeH)
    val longSide = max(safeW, safeH)
    val scale = min(
        1f,
        min(maxShortEdge.toFloat() / shortSide, maxLongEdge.toFloat() / longSide)
    )
    val outW = (safeW * scale).roundToInt().coerceAtLeast(1)
    val outH = (safeH * scale).roundToInt().coerceAtLeast(1)
    return outW to outH
}

private fun renderTransformedBackgroundJpeg(
    source: Bitmap,
    panOffsetPx: Offset,
    zoom: Float,
    rotationDegrees: Float,
    viewportWidthPx: Int,
    viewportHeightPx: Int
): ByteArray? {
    val safeVpW = viewportWidthPx.coerceAtLeast(1)
    val safeVpH = viewportHeightPx.coerceAtLeast(1)
    val srcW = source.width.toFloat().coerceAtLeast(1f)
    val srcH = source.height.toFloat().coerceAtLeast(1f)

    val clampedPan = clampBackgroundPanOffset(
        rawPan = panOffsetPx,
        srcWidth = srcW,
        srcHeight = srcH,
        viewportWidth = safeVpW.toFloat(),
        viewportHeight = safeVpH.toFloat(),
        zoom = zoom,
        rotationDegrees = rotationDegrees
    )
    val geom = computeBackgroundViewportGeometry(
        srcWidth = srcW,
        srcHeight = srcH,
        viewportWidth = safeVpW.toFloat(),
        viewportHeight = safeVpH.toFloat(),
        zoom = zoom,
        rotationDegrees = rotationDegrees
    )

    val (outW, outH) = computeBackgroundOutputSize(safeVpW, safeVpH)
    val scaleRatio = outW.toFloat() / safeVpW.toFloat()

    val rendered = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
    return try {
        val canvas = Canvas(rendered)
        canvas.drawColor(android.graphics.Color.BLACK)

        val outCx = outW / 2f
        val outCy = outH / 2f
        val outPanX = clampedPan.x * scaleRatio
        val outPanY = clampedPan.y * scaleRatio
        val outScaledW = geom.scaledWidth * scaleRatio
        val outScaledH = geom.scaledHeight * scaleRatio

        canvas.save()
        canvas.translate(outCx + outPanX, outCy + outPanY)
        canvas.rotate(rotationDegrees)
        val dstRect = RectF(
            -outScaledW / 2f,
            -outScaledH / 2f,
            outScaledW / 2f,
            outScaledH / 2f
        )
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(source, null, dstRect, paint)
        canvas.restore()

        val outStream = ByteArrayOutputStream()
        if (!rendered.compress(Bitmap.CompressFormat.JPEG, BACKGROUND_JPEG_QUALITY, outStream)) {
            null
        } else {
            outStream.toByteArray().takeIf { it.isNotEmpty() }
        }
    } finally {
        rendered.recycle()
    }
}

internal fun formatBackupTimestamp(
    timestampMillis: Long?,
    nowMillis: Long = System.currentTimeMillis(),
    timeZone: TimeZone = TimeZone.getDefault(),
    locale: Locale = Locale.getDefault()
): String {
    if (timestampMillis == null || timestampMillis <= 0L) {
        return "Not backed up yet"
    }
    val targetCal = Calendar.getInstance(timeZone, locale).apply {
        timeInMillis = timestampMillis
    }
    val nowCal = Calendar.getInstance(timeZone, locale).apply {
        timeInMillis = nowMillis
    }
    val timeFormatter = SimpleDateFormat("HH:mm", locale).apply {
        this.timeZone = timeZone
    }
    val timeLabel = timeFormatter.format(Date(timestampMillis))

    val sameYear = targetCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR)
    val sameDay = sameYear && targetCal.get(Calendar.DAY_OF_YEAR) == nowCal.get(Calendar.DAY_OF_YEAR)
    if (sameDay) {
        return "Last backed up: today at $timeLabel"
    }

    val yesterdayCal = (nowCal.clone() as Calendar).apply {
        add(Calendar.DAY_OF_YEAR, -1)
    }
    val isYesterday = targetCal.get(Calendar.YEAR) == yesterdayCal.get(Calendar.YEAR) &&
        targetCal.get(Calendar.DAY_OF_YEAR) == yesterdayCal.get(Calendar.DAY_OF_YEAR)
    if (isYesterday) {
        return "Last backed up: yesterday at $timeLabel"
    }

    val datePattern = if (sameYear) "MMM d 'at' HH:mm" else "MMM d, yyyy 'at' HH:mm"
    val dateFormatter = SimpleDateFormat(datePattern, locale).apply {
        this.timeZone = timeZone
    }
    return "Last backed up: ${dateFormatter.format(Date(timestampMillis))}"
}

@Composable
fun SettingsScreen(
    customBackgroundPath: String?,
    onSaveCustomBackground: (ByteArray) -> Unit,
    onClearCustomBackground: () -> Unit,
    onNavigateBack: () -> Unit,
    lastBackupAtMillis: Long? = null,
    onBackUpNow: (suspend () -> Result<Long>)? = null,
    onNavigateToLogout: (() -> Unit)? = null
) {
    val colors = LayoverTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentBackgroundBitmap = LocalCustomBackgroundBitmap.current

    var pendingSourceBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var isProcessingImage by remember { mutableStateOf(false) }
    var isBackingUp by remember { mutableStateOf(false) }
    var backupFeedbackMessage by remember { mutableStateOf<String?>(null) }
    var backupFeedbackIsError by remember { mutableStateOf(false) }

    val pickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                isProcessingImage = true
                val decoded = withContext(Dispatchers.IO) {
                    decodeSampledBitmapFromUri(context, uri, maxDim = BACKGROUND_SOURCE_MAX_DIM)
                }
                isProcessingImage = false
                if (decoded != null) {
                    pendingSourceBitmap = decoded
                } else {
                    Toast.makeText(context, "Unable to decode selected image", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    pendingSourceBitmap?.let { sourceBmp ->
        BackgroundEditorDialog(
            sourceBitmap = sourceBmp,
            isSaving = isProcessingImage,
            onDismiss = {
                if (!isProcessingImage) {
                    sourceBmp.recycle()
                    pendingSourceBitmap = null
                }
            },
            onConfirmBackground = { panOffsetPx, zoom, rotationDegrees, viewportWidthPx, viewportHeightPx ->
                scope.launch {
                    isProcessingImage = true
                    val jpegBytes = withContext(Dispatchers.Default) {
                        renderTransformedBackgroundJpeg(
                            source = sourceBmp,
                            panOffsetPx = panOffsetPx,
                            zoom = zoom,
                            rotationDegrees = rotationDegrees,
                            viewportWidthPx = viewportWidthPx,
                            viewportHeightPx = viewportHeightPx
                        )
                    }
                    sourceBmp.recycle()
                    pendingSourceBitmap = null
                    isProcessingImage = false

                    if (jpegBytes != null) {
                        onSaveCustomBackground(jpegBytes)
                        Toast.makeText(context, "Background updated", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(context, "Failed to render background image", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )
    }

    LayoverBackground {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onNavigateBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = colors.lightText
                    )
                }
                Text(
                    text = "Settings",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = colors.lightText
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = colors.cardSurface.copy(alpha = 0.92f)),
                shape = RoundedCornerShape(22.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(18.dp)
                ) {
                    Text(
                        text = "Appearance",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.cyanAccent
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    val hasCustomBackground = !customBackgroundPath.isNullOrBlank()
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .border(1.dp, colors.cyanPrimary.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
                            .clickable(enabled = !isProcessingImage) {
                                pickerLauncher.launch(arrayOf("image/*"))
                            },
                        color = colors.darkBackground.copy(alpha = 0.72f),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(colors.cyanPrimary.copy(alpha = 0.16f))
                                    .border(1.dp, colors.cyanPrimary.copy(alpha = 0.45f), RoundedCornerShape(12.dp)),
                                contentAlignment = Alignment.Center
                            ) {
                                if (isProcessingImage) {
                                    CircularProgressIndicator(
                                        color = colors.cyanPrimary,
                                        strokeWidth = 2.dp,
                                        modifier = Modifier.size(22.dp)
                                    )
                                } else if (currentBackgroundBitmap != null) {
                                    Image(
                                        bitmap = currentBackgroundBitmap,
                                        contentDescription = "Current background preview",
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Default.Wallpaper,
                                        contentDescription = null,
                                        tint = colors.cyanPrimary,
                                        modifier = Modifier.size(24.dp)
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.width(14.dp))

                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Set Background Image",
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.lightText
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = "Choose, pan, zoom, and rotate an image for all pages",
                                    fontSize = 12.sp,
                                    color = colors.mutedText
                                )
                            }
                        }
                    }

                    if (hasCustomBackground) {
                        Spacer(modifier = Modifier.height(12.dp))
                        OutlinedButton(
                            onClick = {
                                onClearCustomBackground()
                                Toast.makeText(context, "Background reset to default", Toast.LENGTH_SHORT).show()
                            },
                            enabled = !isProcessingImage,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = Color(0xFFFF6B6B)
                            )
                        ) {
                            Icon(
                                imageVector = Icons.Default.DeleteOutline,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Reset Background to Default",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = colors.cardSurface.copy(alpha = 0.92f)),
                shape = RoundedCornerShape(22.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(18.dp)
                ) {
                    Text(
                        text = "Chat & Media Backup",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.cyanAccent
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .border(1.dp, colors.cyanPrimary.copy(alpha = 0.35f), RoundedCornerShape(16.dp)),
                        color = colors.darkBackground.copy(alpha = 0.72f),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(colors.cyanPrimary.copy(alpha = 0.16f))
                                    .border(1.dp, colors.cyanPrimary.copy(alpha = 0.45f), RoundedCornerShape(12.dp)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (lastBackupAtMillis != null && lastBackupAtMillis > 0L) {
                                        Icons.Default.CloudDone
                                    } else {
                                        Icons.Default.CloudUpload
                                    },
                                    contentDescription = null,
                                    tint = colors.cyanPrimary,
                                    modifier = Modifier.size(24.dp)
                                )
                            }

                            Spacer(modifier = Modifier.width(14.dp))

                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = formatBackupTimestamp(lastBackupAtMillis),
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.lightText
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = "End-to-end encrypted with your account password",
                                    fontSize = 12.sp,
                                    color = colors.mutedText
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    Button(
                        onClick = {
                            if (isBackingUp || onBackUpNow == null) return@Button
                            scope.launch {
                                isBackingUp = true
                                backupFeedbackMessage = null
                                backupFeedbackIsError = false
                                val result = onBackUpNow()
                                isBackingUp = false
                                result.onSuccess {
                                    backupFeedbackIsError = false
                                    backupFeedbackMessage = "Chats and media backed up securely."
                                }.onFailure { err ->
                                    backupFeedbackIsError = true
                                    backupFeedbackMessage = err.message?.takeIf { it.isNotBlank() }
                                        ?: "Backup failed. Check your connection and try again."
                                }
                            }
                        },
                        enabled = !isBackingUp && onBackUpNow != null,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(46.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.cyanPrimary,
                            contentColor = if (colors.isDark) colors.darkBackground else Color.White
                        )
                    ) {
                        if (isBackingUp) {
                            CircularProgressIndicator(
                                color = if (colors.isDark) colors.darkBackground else Color.White,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Backing Up...",
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.CloudUpload,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Back Up Now",
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp
                            )
                        }
                    }

                    backupFeedbackMessage?.let { feedback ->
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = feedback,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (backupFeedbackIsError) Color(0xFFFF6B6B) else Color(0xFF4ADE80)
                        )
                    }
                }
            }

            if (onNavigateToLogout != null) {
                Spacer(modifier = Modifier.height(16.dp))

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = colors.cardSurface.copy(alpha = 0.92f)),
                    shape = RoundedCornerShape(22.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(18.dp)
                    ) {
                        Text(
                            text = "Account",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.cyanAccent
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        OutlinedButton(
                            onClick = onNavigateToLogout,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = Color(0xFFFF6B6B)
                            )
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Logout,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Log Out",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BackgroundEditorDialog(
    sourceBitmap: Bitmap,
    isSaving: Boolean,
    onDismiss: () -> Unit,
    onConfirmBackground: (
        panOffsetPx: Offset,
        zoom: Float,
        rotationDegrees: Float,
        viewportWidthPx: Int,
        viewportHeightPx: Int
    ) -> Unit
) {
    val colors = LayoverTheme.colors
    val srcW = sourceBitmap.width.toFloat().coerceAtLeast(1f)
    val srcH = sourceBitmap.height.toFloat().coerceAtLeast(1f)
    val imageBitmap = remember(sourceBitmap) { sourceBitmap.asImageBitmap() }

    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }
    var zoom by remember { mutableFloatStateOf(BACKGROUND_MIN_ZOOM) }
    var rotationDegrees by remember { mutableFloatStateOf(0f) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .onSizeChanged { newSize ->
                    viewportSize = newSize
                    if (newSize.width > 0 && newSize.height > 0) {
                        panOffset = clampBackgroundPanOffset(
                            rawPan = panOffset,
                            srcWidth = srcW,
                            srcHeight = srcH,
                            viewportWidth = newSize.width.toFloat(),
                            viewportHeight = newSize.height.toFloat(),
                            zoom = zoom,
                            rotationDegrees = rotationDegrees
                        )
                    }
                }
                .pointerInput(srcW, srcH, viewportSize) {
                    detectTransformGestures(panZoomLock = false) { _, pan, gestureZoom, gestureRotation ->
                        if (viewportSize.width <= 0 || viewportSize.height <= 0) return@detectTransformGestures
                        val nextZoom = (zoom * gestureZoom).coerceIn(BACKGROUND_MIN_ZOOM, BACKGROUND_MAX_ZOOM)
                        val nextRotation = (rotationDegrees + gestureRotation) % 360f
                        zoom = nextZoom
                        rotationDegrees = nextRotation
                        panOffset = clampBackgroundPanOffset(
                            rawPan = panOffset + pan,
                            srcWidth = srcW,
                            srcHeight = srcH,
                            viewportWidth = viewportSize.width.toFloat(),
                            viewportHeight = viewportSize.height.toFloat(),
                            zoom = nextZoom,
                            rotationDegrees = nextRotation
                        )
                    }
                }
        ) {
            // WYSIWYG full-screen transformed preview matching the exact offscreen render
            Canvas(modifier = Modifier.fillMaxSize()) {
                if (size.width <= 0f || size.height <= 0f) return@Canvas
                val geom = computeBackgroundViewportGeometry(
                    srcWidth = srcW,
                    srcHeight = srcH,
                    viewportWidth = size.width,
                    viewportHeight = size.height,
                    zoom = zoom,
                    rotationDegrees = rotationDegrees
                )
                val clamped = clampBackgroundPanOffset(
                    rawPan = panOffset,
                    srcWidth = srcW,
                    srcHeight = srcH,
                    viewportWidth = size.width,
                    viewportHeight = size.height,
                    zoom = zoom,
                    rotationDegrees = rotationDegrees
                )
                val cx = size.width / 2f
                val cy = size.height / 2f
                val drawW = geom.scaledWidth.roundToInt().coerceAtLeast(1)
                val drawH = geom.scaledHeight.roundToInt().coerceAtLeast(1)

                withTransform({
                    translate(left = cx + clamped.x, top = cy + clamped.y)
                    rotate(degrees = rotationDegrees, pivot = Offset.Zero)
                }) {
                    drawImage(
                        image = imageBitmap,
                        srcOffset = IntOffset.Zero,
                        srcSize = IntSize(sourceBitmap.width, sourceBitmap.height),
                        dstOffset = IntOffset((-drawW / 2f).roundToInt(), (-drawH / 2f).roundToInt()),
                        dstSize = IntSize(drawW, drawH)
                    )
                }
            }

            // Top overlay bar
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter),
                color = Color.Black.copy(alpha = 0.48f)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    IconButton(onClick = onDismiss, enabled = !isSaving) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Cancel",
                            tint = Color.White
                        )
                    }
                    Text(
                        text = "Adjust Background",
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    Spacer(modifier = Modifier.width(48.dp))
                }
            }

            // Bottom overlay controls (Set Background)
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter),
                color = Color.Black.copy(alpha = 0.56f)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "Drag to pan • Pinch to zoom • Twist to rotate",
                        fontSize = 12.sp,
                        color = Color.White.copy(alpha = 0.82f),
                        textAlign = TextAlign.Center
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    Button(
                        onClick = {
                            if (viewportSize.width > 0 && viewportSize.height > 0) {
                                onConfirmBackground(
                                    panOffset,
                                    zoom,
                                    rotationDegrees,
                                    viewportSize.width,
                                    viewportSize.height
                                )
                            }
                        },
                        enabled = !isSaving && viewportSize.width > 0 && viewportSize.height > 0,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(46.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.cyanPrimary,
                            contentColor = if (colors.isDark) colors.darkBackground else Color.White
                        )
                    ) {
                        if (isSaving) {
                            CircularProgressIndicator(
                                color = if (colors.isDark) colors.darkBackground else Color.White,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(20.dp)
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Set Background",
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp
                            )
                        }
                    }
                }
            }
        }
    }
}
