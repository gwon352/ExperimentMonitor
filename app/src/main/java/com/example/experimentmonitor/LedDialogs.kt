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
        Column(Modifier.safeDrawingPadding().padding(10.dp).widthIn(max=580.dp).fillMaxHeight(.96f)
            .background(Ink, RoundedCornerShape(20.dp)).padding(14.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("노출 비교", style=MaterialTheme.typography.titleLarge, color=Color.White,modifier=Modifier.weight(1f))
                TextButton(onClick=dismiss) { Text("닫기") }
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Text(result.summary, color=Mint, style=MaterialTheme.typography.titleSmall)
                Text(result.diagnostic, color=Muted, style=MaterialTheme.typography.bodySmall)
                result.samples.forEachIndexed { i,sample ->
                    val picked=i==result.selected
                    Column(Modifier.fillMaxWidth().background(if(picked) Color(0xFF133A33) else Slate,
                        RoundedCornerShape(12.dp)).padding(10.dp)) {
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            Text(sample.label,color=Color.White,modifier=Modifier.weight(1f),
                                style=MaterialTheme.typography.titleSmall)
                            if(picked)Text("선택됨",color=Mint)
                        }
                        Image(sample.crop.asImageBitmap(), "표시창 ${sample.label}",
                            Modifier.fillMaxWidth().height(132.dp).padding(vertical=6.dp).background(Color.Black),
                            contentScale=ContentScale.Fit)
                        Text(sample.reading.text+sample.verify,
                            color=if(sample.verify.contains("다름"))Color(0xFFFFAD88) else Color.White,
                            style=MaterialTheme.typography.bodySmall)
                        Text(sample.stats, color=Muted,style=MaterialTheme.typography.bodySmall)
                        Text(String.format(Locale.KOREA,"영역 포화 %.1f%%  ·  녹색 %.1f%%  ·  대비 %d",
                            sample.metrics.clipped*100,sample.metrics.green*100,sample.metrics.contrast),
                            color=Muted,style=MaterialTheme.typography.bodySmall)
                    }
                }
                Text("비교 사진은 전송하지 않습니다. 획 누락과 번짐을 먼저 확인하고, 적정 노출 후보끼리 점수를 비교합니다. 점 후보는 소수점으로 확정한 값이 아닙니다.",
                    color=Muted,style=MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun ChoiceLine(labels:List<String>, selected:Int, select:(Int)->Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement=Arrangement.spacedBy(5.dp)) {
        labels.forEachIndexed { i,label ->
            val chosen=i==selected
            TextButton(onClick={select(i)},modifier=Modifier.weight(1f),contentPadding=PaddingValues(1.dp),
                shape=RoundedCornerShape(10.dp),
                colors=ButtonDefaults.textButtonColors(containerColor=if(chosen)Mint else Slate,
                    contentColor=if(chosen)Ink else Color.White)) {
                Text(label,style=MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
internal fun ExposureDialog(
    current:LedSettings,limits:SensorLimits?,trace:String?,dismiss:()->Unit,save:(LedSettings)->Unit
) {
    var choice by remember { mutableStateOf(current) }
    Dialog(onDismissRequest=dismiss,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Column(Modifier.safeDrawingPadding().padding(10.dp).widthIn(max=540.dp).fillMaxHeight(.95f)
            .background(Ink,RoundedCornerShape(20.dp)).padding(18.dp)) {
            Text("노출 설정",style=MaterialTheme.typography.titleLarge,color=Color.White)
            Spacer(Modifier.height(12.dp))
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text(if(limits==null)"수동 센서 미지원 또는 카메라 준비 중 · EV 보정 사용"
                    else "수동 제어 지원 · "+limits.description,color=Mint,style=MaterialTheme.typography.bodySmall)
                Text("표시창을 지정하면 적용됩니다.",color=Muted,style=MaterialTheme.typography.bodySmall)
                ChoiceLine(listOf("자동 탐색","EV 보정만"),if(choice.useManual)0 else 1) {
                    choice=choice.copy(useManual=it==0)
                }
                if(choice.useManual) {
                    Text("추가 촬영 ISO",color=Color.White)
                    ChoiceLine(LedSettings.isos.map { it.toString() },LedSettings.isos.indexOf(choice.iso)) {
                        choice=choice.copy(iso=LedSettings.isos[it])
                    }
                    Text("비교 촬영용 셔터 속도",color=Color.White)
                    val speeds=listOf(0)+LedSettings.speeds
                    for(group in speeds.chunked(3)) {
                        ChoiceLine(group.map { if(it==0)"전체" else "1/$it 초" },group.indexOf(choice.testSpeed)) {
                            choice=choice.copy(testSpeed=group[it])
                        }
                    }
                    Text("일반 촬영은 기본 사진을 먼저 확인하고 필요할 때만 셔터 속도를 탐색합니다. 비교 촬영에서는 선택한 속도를 시험합니다. 지원 범위를 벗어나면 가장 가까운 값으로 조정합니다.",
                        color=Muted,style=MaterialTheme.typography.bodySmall)
                } else {
                    Text("자동 노출을 기준으로 기기가 지원하는 범위에서 약 −1 EV, −2 EV를 시험합니다.",
                        color=Muted,style=MaterialTheme.typography.bodySmall)
                }
                HorizontalDivider(color=Slate)
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Text("선택 전체 + 표시창 확대",color=Color.White,modifier=Modifier.weight(1f))
                    Switch(checked=choice.pair,onCheckedChange={choice=choice.copy(pair=it)})
                }
                Text(if(choice.pair)"선택한 사진 한 장에서 전체와 표시창 확대본을 각각 저장하고 전송합니다."
                    else "선택한 전체 사진 한 장만 저장하고 전송합니다.",
                    color=Muted,style=MaterialTheme.typography.bodySmall)
                HorizontalDivider(color=Slate)
                Text("최근 LED 촬영 기록",color=Mint)
                Text(trace ?: "표시창을 지정하고 비교 촬영을 눌러 보세요.",
                    color=Muted,style=MaterialTheme.typography.bodySmall)
            }
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End) {
                TextButton(onClick=dismiss){ Text("취소") }
                Button(onClick={save(choice)}){ Text("저장") }
            }
        }
    }
}
