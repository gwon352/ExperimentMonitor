package com.example.experimentmonitor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.util.Locale

internal val Mint = Color(0xFF66E1BB)
internal val Ink = Color(0xFF0D1419)
internal val Slate = Color(0xFF1B2831)
internal val Muted = Color(0xFFB2C2C9)

@Composable
internal fun SelectDisplay(
    snap: Snapshot, saved: LedBox?, dismiss: () -> Unit, save: (LedBox?) -> Unit
) {
    val bitmap = snap.bitmap
    val aspect = bitmap.width.toFloat() / bitmap.height
    var box by remember(snap) {
        mutableStateOf(saved?.takeIf { it.matches(bitmap.width, bitmap.height, snap.rotation) })
    }
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Ink).safeDrawingPadding().padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text("숫자 중앙을 누르거나 표시창을 드래그하세요", color = Color.White,
                style = MaterialTheme.typography.titleSmall)
            Text("1배 기준 · 숫자와 소수점을 모두 포함하세요. 설정 사진은 전송하지 않습니다.", color = Muted,
                style = MaterialTheme.typography.bodySmall)
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(vertical = 8.dp),
                contentAlignment = Alignment.Center) {
                val w = minOf(maxWidth, maxHeight * aspect)
                Box(Modifier.size(w, w / aspect)) {
                    Image(bitmap.asImageBitmap(), "설정용 사진", Modifier.matchParentSize(),
                        contentScale = ContentScale.FillBounds)
                    Canvas(Modifier.matchParentSize().pointerInput(snap) {
                        detectTapGestures { point ->
                            box = LedBox.around(point.x / size.width, point.y / size.height, aspect, snap.rotation)
                        }
                    }.pointerInput(snap) {
                        var origin = Offset.Zero
                        detectDragGestures(
                            onDragStart = { origin = it },
                            onDrag = { change, _ ->
                                change.consume()
                                val a = origin
                                val b = change.position
                                box = LedBox(
                                    (minOf(a.x, b.x) / size.width).coerceIn(0f, 1f),
                                    (minOf(a.y, b.y) / size.height).coerceIn(0f, 1f),
                                    (maxOf(a.x, b.x) / size.width).coerceIn(0f, 1f),
                                    (maxOf(a.y, b.y) / size.height).coerceIn(0f, 1f),
                                    aspect, snap.rotation
                                )
                            }
                        )
                    }) {
                        box?.let { b ->
                            val start = Offset(b.left * size.width, b.top * size.height)
                            val area = Size((b.right - b.left) * size.width, (b.bottom - b.top) * size.height)
                            val color = if (b.valid) Mint else Color(0xFFFFAF71)
                            drawRect(Color.Black.copy(alpha = .65f), start, area, style = Stroke(4.dp.toPx()))
                            drawRect(color, start, area, style = Stroke(2.dp.toPx()))
                        }
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TextButton(onClick = dismiss) { Text("취소") }
                if (saved != null) TextButton(onClick = { save(null) }) { Text("지정 해제") }
                Button(enabled = box?.valid == true, onClick = { save(box) }) { Text("저장") }
            }
        }
    }
}

@Composable
internal fun CompareDisplay(result: LedResult, dismiss: () -> Unit) {
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxWidth(.96f).widthIn(max = 580.dp).safeDrawingPadding()
            .background(Ink, RoundedCornerShape(20.dp)).padding(16.dp)) {
            Text("노출 비교", style = MaterialTheme.typography.titleLarge, color = Color.White)
            Text(result.summary, color = Mint, modifier = Modifier.padding(vertical = 6.dp))
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                result.samples.forEachIndexed { i, sample ->
                    val picked = i == result.selected
                    Column(Modifier.fillMaxWidth().background(Slate, RoundedCornerShape(12.dp)).padding(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(sample.label, color = Color.White, modifier = Modifier.weight(1f))
                            if (picked) Text("선택됨", color = Mint)
                        }
                        Image(sample.crop.asImageBitmap(), "표시창 ${sample.label}",
                            Modifier.fillMaxWidth().heightIn(min = 52.dp, max = 150.dp)
                                .padding(vertical = 4.dp).background(Color.Black), contentScale = ContentScale.Fit)
                        Text(String.format(Locale.KOREA, "녹색 %.1f%%    포화 %.1f%%    대비 %d",
                            sample.metrics.green * 100, sample.metrics.clipped * 100, sample.metrics.contrast),
                            color = Muted, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Text("비교용 사진은 텔레그램에 보내지 않습니다. 실제 숫자와 소수점이 모두 보이는지 확인하세요.",
                color = Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 10.dp))
            Button(onClick = dismiss, modifier = Modifier.align(Alignment.End)) { Text("닫기") }
        }
    }
}
