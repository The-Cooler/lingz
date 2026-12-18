package com.gameagent.assistant.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import com.gameagent.assistant.service.agent.TrajectoryStepRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DraftPreviewSheet(
    sessionId: String,
    initialTaskName: String,
    steps: List<TrajectoryStepRecord>,
    isCompiling: Boolean,
    onTaskNameChange: (String) -> Unit,
    onDeleteStep: (stepIndex: Int) -> Unit,
    onDeleteSession: () -> Unit,
    onCompile: (taskName: String) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var taskName by remember(sessionId) { mutableStateOf(initialTaskName) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "录制步骤预览与修剪",
                        style = MaterialTheme.typography.titleLarge
                    )
                    Text(
                        text = "共 ${steps.size} 步 · 删除误点或误触返回后再生成离线任务",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = onDismiss) {
                    Text("关闭")
                }
            }

            OutlinedTextField(
                value = taskName,
                onValueChange = {
                    taskName = it
                    onTaskNameChange(it)
                },
                label = { Text("自定义中文任务名称") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        onCompile(taskName.trim().ifEmpty { initialTaskName })
                    },
                    enabled = steps.isNotEmpty() && !isCompiling,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(if (isCompiling) "正在生成离线任务..." else "一键生成离线任务")
                }
                OutlinedButton(
                    onClick = onDeleteSession,
                    enabled = !isCompiling
                ) {
                    Text("删除草稿")
                }
            }

            HorizontalDivider()

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (steps.isEmpty()) {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "该录制草稿已没有剩余步骤，可关闭或删除草稿。",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(14.dp)
                        )
                    }
                } else {
                    steps.forEachIndexed { displayPos, step ->
                        DraftStepPreviewCard(
                            orderNumber = displayPos + 1,
                            step = step,
                            onDeleteStep = { onDeleteStep(step.stepIndex) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DraftStepPreviewCard(
    orderNumber: Int,
    step: TrajectoryStepRecord,
    onDeleteStep: () -> Unit
) {
    val actionLabel = when {
        step.actionType.equals("swipe", ignoreCase = true) -> "滑动"
        step.actionType.equals("wait", ignoreCase = true) -> "等待"
        else -> "点击"
    }

    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.primary,
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Text(
                            text = "第 $orderNumber 步",
                            color = MaterialTheme.colorScheme.onPrimary,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Text(
                            text = actionLabel,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                    if (step.isHumanCorrection) {
                        Surface(
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            shape = RoundedCornerShape(999.dp)
                        ) {
                            Text(
                                text = "人工标点纠偏",
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                }
                OutlinedButton(onClick = onDeleteStep) {
                    Text("删除误点")
                }
            }

            Text(
                text = step.userIntent.ifBlank { "执行${actionLabel}操作" },
                style = MaterialTheme.typography.bodyMedium
            )

            StepThumbnailWithMarker(step = step)
        }
    }
}

@Composable
private fun StepThumbnailWithMarker(step: TrajectoryStepRecord) {
    var decodedBitmap by remember(step.beforeImagePath) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(step.beforeImagePath) {
        decodedBitmap = withContext(Dispatchers.IO) {
            decodeSampledThumbnail(step.beforeImagePath, maxDimensionPx = 560)
        }
    }

    DisposableEffect(decodedBitmap) {
        val current = decodedBitmap
        onDispose {
            if (current != null && !current.isRecycled) {
                current.recycle()
            }
        }
    }

    val bmp = decodedBitmap
    if (bmp == null || bmp.isRecycled) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surface),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (File(step.beforeImagePath).exists()) "正在加载操作画面..." else "未找到该步骤截图",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        return
    }

    val aspectRatio = (bmp.width.toFloat() / max(1, bmp.height).toFloat()).coerceIn(0.4f, 2.4f)
    val imageBitmap = remember(bmp) { bmp.asImageBitmap() }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(aspectRatio)
            .clip(RoundedCornerShape(10.dp))
    ) {
        Image(
            bitmap = imageBitmap,
            contentDescription = "步骤操作画面缩略图",
            contentScale = ContentScale.FillBounds,
            modifier = Modifier.matchParentSize()
        )
        Canvas(modifier = Modifier.matchParentSize()) {
            val isSwipe = step.actionType.equals("swipe", ignoreCase = true)
            val startCenter = when {
                step.point != null -> Offset(
                    x = (step.point.x.coerceIn(0f, 1000f) / 1000f) * size.width,
                    y = (step.point.y.coerceIn(0f, 1000f) / 1000f) * size.height
                )
                step.targetBox != null -> Offset(
                    x = (((step.targetBox.x1 + step.targetBox.x2) / 2f) / 1000f) * size.width,
                    y = (((step.targetBox.y1 + step.targetBox.y2) / 2f) / 1000f) * size.height
                )
                else -> null
            }

            if (isSwipe && step.targetBox != null) {
                val endBox = step.endBox ?: step.targetBox
                val sx = (((step.targetBox.x1 + step.targetBox.x2) / 2f) / 1000f) * size.width
                val sy = (((step.targetBox.y1 + step.targetBox.y2) / 2f) / 1000f) * size.height
                val ex = (((endBox.x1 + endBox.x2) / 2f) / 1000f) * size.width
                val ey = (((endBox.y1 + endBox.y2) / 2f) / 1000f) * size.height
                val swipeBlue = Color(0xFF2563EB)

                drawCircle(
                    color = swipeBlue.copy(alpha = 0.28f),
                    radius = 16.dp.toPx(),
                    center = Offset(sx, sy)
                )
                drawCircle(
                    color = swipeBlue,
                    radius = 6.dp.toPx(),
                    center = Offset(sx, sy)
                )
                drawLine(
                    color = swipeBlue,
                    start = Offset(sx, sy),
                    end = Offset(ex, ey),
                    strokeWidth = 4.dp.toPx(),
                    cap = StrokeCap.Round
                )
                val angle = atan2((ey - sy).toDouble(), (ex - sx).toDouble())
                val headLen = 14.dp.toPx()
                val wingAngle = Math.toRadians(28.0)
                val p1 = Offset(
                    x = ex - (headLen * cos(angle - wingAngle)).toFloat(),
                    y = ey - (headLen * sin(angle - wingAngle)).toFloat()
                )
                val p2 = Offset(
                    x = ex - (headLen * cos(angle + wingAngle)).toFloat(),
                    y = ey - (headLen * sin(angle + wingAngle)).toFloat()
                )
                val arrowPath = Path().apply {
                    moveTo(ex, ey)
                    lineTo(p1.x, p1.y)
                    lineTo(p2.x, p2.y)
                    close()
                }
                drawPath(arrowPath, color = swipeBlue)
            } else if (startCenter != null) {
                val tapRed = Color(0xFFEF4444)
                val outerRadius = 20.dp.toPx()
                val innerRadius = 11.dp.toPx()
                drawCircle(
                    color = tapRed.copy(alpha = 0.22f),
                    radius = outerRadius,
                    center = startCenter
                )
                drawCircle(
                    color = tapRed,
                    radius = outerRadius,
                    center = startCenter,
                    style = Stroke(width = 2.5.dp.toPx())
                )
                drawCircle(
                    color = tapRed,
                    radius = innerRadius,
                    center = startCenter,
                    style = Stroke(width = 2.dp.toPx())
                )
                drawCircle(
                    color = tapRed,
                    radius = 3.5.dp.toPx(),
                    center = startCenter
                )
                val tick = 6.dp.toPx()
                drawLine(
                    color = tapRed,
                    start = Offset(startCenter.x - outerRadius - tick, startCenter.y),
                    end = Offset(startCenter.x - innerRadius, startCenter.y),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = tapRed,
                    start = Offset(startCenter.x + innerRadius, startCenter.y),
                    end = Offset(startCenter.x + outerRadius + tick, startCenter.y),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = tapRed,
                    start = Offset(startCenter.x, startCenter.y - outerRadius - tick),
                    end = Offset(startCenter.x, startCenter.y - innerRadius),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = tapRed,
                    start = Offset(startCenter.x, startCenter.y + innerRadius),
                    end = Offset(startCenter.x, startCenter.y + outerRadius + tick),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }
        }
    }
}

private fun decodeSampledThumbnail(path: String, maxDimensionPx: Int): Bitmap? {
    val file = File(path)
    if (!file.exists() || !file.isFile || file.length() <= 0L) return null
    val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
    val srcW = boundsOpts.outWidth
    val srcH = boundsOpts.outHeight
    if (srcW <= 0 || srcH <= 0) return null

    var sampleSize = 1
    while ((srcW / sampleSize) > maxDimensionPx || (srcH / sampleSize) > maxDimensionPx) {
        sampleSize *= 2
    }
    val decodeOpts = BitmapFactory.Options().apply {
        inSampleSize = sampleSize
        inPreferredConfig = Bitmap.Config.RGB_565
    }
    return BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
}
