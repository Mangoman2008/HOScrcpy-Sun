package ui.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.weight
import androidx.compose.material.Text
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowDraggableArea
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState

fun main() = application {
    val state = rememberWindowState(
        width = 440.dp,
        height = 900.dp,
        position = WindowPosition(200.dp, 80.dp)
    )
    Window(
        onCloseRequest = ::exitApplication,
        state = state,
        title = "多屏协同",
        undecorated = true,
        transparent = true,
        resizable = false
    ) {
        Column(Modifier.fillMaxSize().background(Color.White)) {
            WindowDraggableArea {
                Row(
                    Modifier.fillMaxWidth().height(40.dp).background(Color.White),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("  ▣  多屏协同", color = Color(0xFF2B2F38), fontSize = 13.sp)
                    Spacer(Modifier.weight(1f))
                    Text("☰   —   □   ✕  ", color = Color(0xFF4A4F5A), fontSize = 13.sp)
                }
            }
            Box(
                Modifier.weight(1f).fillMaxWidth().background(Color(0xFFE9EDF7)),
                contentAlignment = Alignment.Center
            ) {
                Text("画面区域（Compose 原型）\n拖标题栏移动", color = Color(0xFF5B6577), fontSize = 14.sp)
            }
            Row(
                Modifier.fillMaxWidth().height(50.dp).background(Color.White),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("◁", fontSize = 20.sp, color = Color(0xFF3C414B))
                Text("○", fontSize = 20.sp, color = Color(0xFF3C414B))
                Text("□", fontSize = 20.sp, color = Color(0xFF3C414B))
            }
        }
    }
}