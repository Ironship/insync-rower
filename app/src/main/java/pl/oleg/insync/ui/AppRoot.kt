package pl.oleg.insync.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import pl.oleg.insync.UiState
import pl.oleg.insync.map.MapController

@Composable
fun AppRoot(s: UiState, a: CockpitActions) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val context = LocalContext.current
    val mapController = remember { MapController(context.applicationContext) }
    DisposableEffect(Unit) {
        onDispose { mapController.dispose() }
    }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (tab == 0) {
                CockpitScreen(s, a)
            } else {
                MapScreen(s, mapController)
            }
        }
        NavigationBar {
            NavigationBarItem(
                selected = tab == 0,
                onClick = { tab = 0 },
                icon = { NavGlyph(gauge = true) },
                label = { Text("Kokpit") },
            )
            NavigationBarItem(
                selected = tab == 1,
                onClick = { tab = 1 },
                icon = { NavGlyph(gauge = false) },
                label = { Text("Mapa") },
            )
        }
    }
}

@Composable
private fun NavGlyph(gauge: Boolean) {
    val color = LocalContentColor.current
    Canvas(Modifier.size(24.dp)) {
        val sw = 2.dp.toPx()
        if (gauge) {
            val arcSize = Size(18.dp.toPx(), 18.dp.toPx())
            drawArc(
                color = color,
                startAngle = 200f,
                sweepAngle = 140f,
                useCenter = false,
                topLeft = Offset(3.dp.toPx(), 5.dp.toPx()),
                size = arcSize,
                style = Stroke(width = sw, cap = StrokeCap.Round),
            )
            drawLine(
                color = color,
                start = Offset(12.dp.toPx(), 15.dp.toPx()),
                end = Offset(16.dp.toPx(), 9.dp.toPx()),
                strokeWidth = sw,
                cap = StrokeCap.Round,
            )
            drawCircle(color = color, radius = 1.5.dp.toPx(), center = Offset(12.dp.toPx(), 15.dp.toPx()))
        } else {
            val cx = 12.dp.toPx()
            val cy = 9.dp.toPx()
            val r = 5.dp.toPx()
            drawCircle(color = color, radius = r, center = Offset(cx, cy), style = Stroke(width = sw))
            drawCircle(color = color, radius = 1.6.dp.toPx(), center = Offset(cx, cy))
            drawLine(
                color = color,
                start = Offset(cx - 3.2.dp.toPx(), cy + 3.8.dp.toPx()),
                end = Offset(cx, 21.dp.toPx()),
                strokeWidth = sw,
                cap = StrokeCap.Round,
            )
            drawLine(
                color = color,
                start = Offset(cx + 3.2.dp.toPx(), cy + 3.8.dp.toPx()),
                end = Offset(cx, 21.dp.toPx()),
                strokeWidth = sw,
                cap = StrokeCap.Round,
            )
        }
    }
}
