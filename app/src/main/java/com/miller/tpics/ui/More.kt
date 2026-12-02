package com.miller.tpics.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import com.miller.tpics.data.Updater
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.miller.tpics.BuildConfig
import com.miller.tpics.data.Account
import com.miller.tpics.data.Api
import com.miller.tpics.data.Auth
import com.miller.tpics.data.Db
import com.miller.tpics.data.HttpError
import com.miller.tpics.data.Prefs
import com.miller.tpics.data.Store
import com.miller.tpics.data.friendly
import com.miller.tpics.data.newId
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val DATE_FMT = DateTimeFormatter.ofPattern("d 'de' MMMM 'de' yyyy", Locale("es"))
fun dateText(ms: Long): String = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(DATE_FMT)

@Composable
fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(18.dp),
    ) {
        Text(
            title.uppercase(), style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(12.dp))
        content()
    }
}

@Composable
fun Line(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
    }
}

fun planText(a: Account, admin: Boolean): String = when {
    admin -> "Administrador"
    a.status == "suspended" -> "Suspendida"
    a.status != "active" -> "Pendiente de activación"
    a.paidUntil == 0L -> "Activa · sin vencimiento"
    a.paidUntil < System.currentTimeMillis() ->
        (if (a.isTrial) "Prueba terminada el " else "Venció el ") + dateText(a.paidUntil)
    a.isTrial -> "En prueba hasta el ${dateText(a.paidUntil)}"
    else -> "Activa · corte el ${dateText(a.paidUntil)}"
}

/* ───────────────────── Almacenamiento y plan ───────────────────── */

@Composable
fun StorageScreen() {
    val media by Store.media.collectAsState()
    val account by Store.account.collectAsState()
    val admin by Store.isAdmin.collectAsState()
    val pay by Store.paymentInfo.collectAsState()
    val live = remember(media) { media.filter { it.trashedAt == 0L } }
    val photos = live.count { !it.isVideo }
    val videos = live.count { it.isVideo }
    val bytes = remember(media) { media.sumOf { it.size } }
    val trashed = media.size - live.size

    Scaffold(containerColor = MaterialTheme.colorScheme.background, topBar = { Bar("Almacenamiento y plan") }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState())) {
            Section("Tu respaldo") {
                Text(sizeText(bytes), style = MaterialTheme.typography.headlineSmall)
                Text(
                    "ocupados en la nube", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                Line("Fotos", "$photos")
                Line("Videos", "$videos")
                Line("En la papelera", "$trashed")
            }
            Section("Tu plan") {
                Text(planText(account, admin), style = MaterialTheme.typography.titleMedium)
                if (account.plan.isNotEmpty()) Line("Plan", account.plan)
                if (!admin && pay.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(pay, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.height(10.dp))
                OutlinedButton(onClick = { Store.syncNow() }) { Text("Actualizar estado") }
            }
        }
    }
}

/* ───────────────────────────── Ajustes ───────────────────────────── */

@Composable
fun SettingsScreen() {
    val theme by Prefs.theme.collectAsState()
    val columns by Prefs.columns.collectAsState()
    val wifi by Prefs.wifiOnly.collectAsState()
    val session by Auth.session.collectAsState()
    var confirmOut by remember { mutableStateOf(false) }

    Scaffold(containerColor = MaterialTheme.colorScheme.background, topBar = { Bar("Ajustes") }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState())) {
            Section("Apariencia") {
                Text("Tema", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Sistema", "Claro", "Oscuro").forEachIndexed { i, label ->
                        FilterChip(selected = theme == i, onClick = { Prefs.setTheme(i) }, label = { Text(label) })
                    }
                }
                Spacer(Modifier.height(14.dp))
                Text("Fotos por fila", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    (3..6).forEach { n ->
                        FilterChip(selected = columns == n, onClick = { Prefs.setColumns(n) }, label = { Text("$n") })
                    }
                }
            }
            UpdateSection()
            Section("Subidas") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Subir solo con Wi-Fi", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "Evita gastar datos móviles al respaldar.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = wifi, onCheckedChange = { Prefs.setWifiOnly(it) })
                }
            }
            Section("Cuenta") {
                Text(session?.email ?: "", style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.height(10.dp))
                OutlinedButton(onClick = { confirmOut = true }) { Text("Cerrar sesión") }
            }
            Text(
                "T-Pics ${BuildConfig.VERSION_NAME}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
                modifier = Modifier.padding(24.dp),
            )
        }
    }

    if (confirmOut) {
        AlertDialog(
            onDismissRequest = { confirmOut = false },
            title = { Text("¿Cerrar sesión?") },
            text = { Text("Tus fotos siguen guardadas en la nube. Las subidas pendientes se cancelan.") },
            confirmButton = { TextButton(onClick = { confirmOut = false; signOutEverywhere() }) { Text("Cerrar sesión") } },
            dismissButton = { TextButton(onClick = { confirmOut = false }) { Text("Cancelar") } },
        )
    }
}

/* ───────────────────────────── Actualizaciones ───────────────────────────── */

@Composable
private fun UpdateSection() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val release by Updater.release.collectAsState()
    val progress by Updater.progress.collectAsState()
    var checking by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var askPermission by remember { mutableStateOf(false) }

    fun check() {
        checking = true
        message = ""
        scope.launch {
            val r = Updater.check()
            checking = false
            message = when {
                r == null -> "No se pudo revisar. Comprueba tu conexión."
                r.number <= BuildConfig.VERSION_CODE -> "Tienes la última versión."
                else -> ""
            }
        }
    }

    fun update(r: com.miller.tpics.data.Release) {
        if (!Updater.canInstall(ctx)) { askPermission = true; return }
        scope.launch {
            try {
                Updater.install(ctx, Updater.download(ctx, r))
            } catch (e: Exception) {
                message = "No se pudo descargar: ${e.friendly()}"
            }
        }
    }

    LaunchedEffect(Unit) { if (Updater.release.value == null) check() }

    Section("Actualizaciones") {
        Line("Versión instalada", BuildConfig.VERSION_NAME)
        val r = release
        if (r != null && r.number > BuildConfig.VERSION_CODE) {
            Spacer(Modifier.height(10.dp))
            Text(
                "Nueva versión disponible: 2.0.${r.number}",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            if (r.notes.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    r.notes, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 8,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(12.dp))
            val p = progress
            if (p != null) {
                androidx.compose.material3.LinearProgressIndicator(
                    progress = { p },
                    modifier = Modifier.fillMaxWidth().height(6.dp),
                )
                Spacer(Modifier.height(6.dp))
                Text("Descargando… ${(p * 100).toInt()} %", style = MaterialTheme.typography.bodySmall)
            } else {
                Button(onClick = { update(r) }, enabled = r.url.isNotEmpty()) {
                    Text(if (r.size > 0) "Descargar e instalar (${sizeText(r.size)})" else "Descargar e instalar")
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "Se instala encima de la actual: no pierdes fotos, etiquetas ni ajustes.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Spacer(Modifier.height(10.dp))
            OutlinedButton(onClick = { check() }, enabled = !checking) {
                Text(if (checking) "Buscando…" else "Buscar actualizaciones")
            }
        }
        if (message.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    if (askPermission) {
        AlertDialog(
            onDismissRequest = { askPermission = false },
            title = { Text("Permitir actualizaciones") },
            text = {
                Text(
                    "Android pedirá que permitas a T-Pics instalar apps. Activa la opción, vuelve a la app " +
                        "y toca otra vez “Descargar e instalar”. Solo se hace una vez."
                )
            },
            confirmButton = {
                TextButton(onClick = { askPermission = false; Updater.askInstallPermission(ctx) }) { Text("Ir al permiso") }
            },
            dismissButton = { TextButton(onClick = { askPermission = false }) { Text("Cancelar") } },
        )
    }
}
