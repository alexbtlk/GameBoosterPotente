package com.example.gameboost.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.example.gameboost.core.guard.CommandGuard
import com.example.gameboost.data.BindingRepository
import com.example.gameboost.data.ProfileRepository
import com.example.gameboost.di.ApplicationScope
import com.example.gameboost.domain.engine.ActivationReport
import com.example.gameboost.domain.engine.ProfileEngine
import com.example.gameboost.domain.model.GameBinding
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class AppEntry(val pkg: String, val label: String)

@HiltViewModel
class GamesViewModel @Inject constructor(
    @ApplicationContext ctx: Context,
    private val bindings: BindingRepository,
    private val profiles: ProfileRepository,
    private val engine: ProfileEngine,
    @ApplicationScope private val appScope: CoroutineScope,
) : ViewModel() {

    val profileList = profiles.all()
    val bound = bindings.observe().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val apps: List<AppEntry> = run {
        val pm = ctx.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        pm.queryIntentActivities(intent, 0)
            .map { AppEntry(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
            .filter { it.pkg !in CommandGuard.PROTECTED_PACKAGES }
            .distinctBy { it.pkg }
            .sortedBy { it.label.lowercase() }
    }

    private val _message = MutableStateFlow("")
    val message: StateFlow<String> = _message.asStateFlow()

    fun toggle(app: AppEntry, on: Boolean) {
        viewModelScope.launch {
            if (on) bindings.upsert(GameBinding(app.pkg, app.label, profileList.first().id))
            else bindings.remove(app.pkg)
        }
    }

    fun setProfile(b: GameBinding, profileId: String) {
        viewModelScope.launch { bindings.upsert(b.copy(profileId = profileId)) }
    }

    fun activateNow(b: GameBinding) {
        appScope.launch {
            val p = profiles.get(b.profileId) ?: return@launch
            _message.value = when (val r = engine.activate(p, b.packageName)) {
                is ActivationReport.Active ->
                    "Aplicado: ${r.applied.joinToString()}" + if (r.skipped.isNotEmpty()) "\nOmitido: ${r.skipped.joinToString("; ")}" else ""
                is ActivationReport.Aborted -> "Abortado: ${r.reason}"
                is ActivationReport.Rejected -> "Rechazado: ${r.reason}"
            }
        }
    }
}

@Composable
fun GamesScreen(vm: GamesViewModel = hiltViewModel()) {
    val bound by vm.bound.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    var query by remember { mutableStateOf("") }
    val shown = vm.apps.filter { it.label.contains(query, true) || it.pkg.contains(query, true) }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 16.dp)) {
                OutlinedTextField(query, { query = it }, label = { Text("Buscar app") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                if (message.isNotBlank()) Text(message)
            }
        }
        items(shown, key = { it.pkg }) { app ->
            val b = bound.firstOrNull { it.packageName == app.pkg }
            Section(app.label) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    Text(app.pkg, style = androidx.compose.material3.MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    Switch(checked = b != null, onCheckedChange = { vm.toggle(app, it) })
                }
                if (b != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        vm.profileList.forEach { p ->
                            FilterChip(selected = b.profileId == p.id, onClick = { vm.setProfile(b, p.id) }, label = { Text(p.name) })
                        }
                    }
                    Button(onClick = { vm.activateNow(b) }) { Text("Activar ahora (manual)") }
                }
            }
        }
    }
}
