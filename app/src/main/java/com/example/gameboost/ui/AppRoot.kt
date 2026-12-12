package com.example.gameboost.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier

private val TABS = listOf("Inicio" to "🏠", "Juegos" to "🎮", "Medición" to "📊", "Lab" to "🧪", "Seguro" to "🛟")

@Composable
fun AppRoot(startTab: Int = 0) {
    var tab by rememberSaveable { mutableIntStateOf(startTab) }
    Scaffold(
        bottomBar = {
            NavigationBar {
                TABS.forEachIndexed { i, (label, emoji) ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = { tab = i },
                        icon = { Text(emoji) },
                        label = { Text(label) },
                    )
                }
            }
        },
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (tab) {
                0 -> HomeScreen()
                1 -> GamesScreen()
                2 -> DiagnosticsScreen()
                3 -> LabScreen()
                else -> SafeModeScreen()
            }
        }
    }
}
