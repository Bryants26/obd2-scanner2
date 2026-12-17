package com.obdscanner.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.obdscanner.core.CodeStatus
import com.obdscanner.core.FoundCode
import com.obdscanner.core.Insight
import com.obdscanner.core.Pids
import com.obdscanner.core.Severity
import com.obdscanner.core.Units

private val Blue = Color(0xFF1565C0)

fun severityColor(s: Severity) = when (s) {
    Severity.CRITICAL -> Color(0xFFC62828)
    Severity.HIGH -> Color(0xFFEF6C00)
    Severity.MODERATE -> Color(0xFFF9A825)
    Severity.LOW -> Color(0xFF2E7D32)
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Blue)) {
                Surface(Modifier.fillMaxSize()) { App() }
            }
        }
    }
}

private fun bluetoothPermissions(): Array<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
    } else {
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

@Composable
fun App(vm: ScannerViewModel = viewModel()) {
    val context = LocalContext.current
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var permissionsGranted by remember {
        mutableStateOf(bluetoothPermissions().all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        })
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        permissionsGranted = res.values.all { it }
        if (permissionsGranted) vm.loadPairedDevices()
        else vm.message = "Bluetooth permission was denied. You can still try Demo mode."
    }
    LaunchedEffect(Unit) {
        if (permissionsGranted) vm.loadPairedDevices() else permissionLauncher.launch(bluetoothPermissions())
    }
    // Jump to the Codes tab once a scan finishes.
    LaunchedEffect(vm.result) { if (vm.result != null && tab == 0) tab = 1 }

    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        Header(vm)
        val tabs = listOf("Connect", "Codes", "Live data", "Status", "Log")
        ScrollableTabRow(selectedTabIndex = tab, edgePadding = 8.dp) {
            tabs.forEachIndexed { i, title ->
                Tab(selected = tab == i, onClick = { tab = i }, text = { Text(title) })
            }
        }
        vm.busy?.let { BusyBar(it) }
        Box(Modifier.weight(1f)) {
            when (tab) {
                0 -> ConnectScreen(vm, permissionsGranted) { permissionLauncher.launch(bluetoothPermissions()) }
                1 -> CodesScreen(vm)
                2 -> LiveScreen(vm)
                3 -> StatusScreen(vm)
                4 -> LogScreen(vm)
            }
        }
    }

    vm.message?.let { msg ->
        AlertDialog(
            onDismissRequest = { vm.message = null },
            confirmButton = { TextButton(onClick = { vm.message = null }) { Text("OK") } },
            text = { Text(msg) },
        )
    }
}

@Composable
private fun Header(vm: ScannerViewModel) {
    Row(
        Modifier.fillMaxWidth().background(Blue).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("OBD2 Scanner", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text(
                if (vm.connected) "Connected: ${vm.connectedName}" else "Not connected",
                color = Color.White.copy(alpha = 0.85f), fontSize = 13.sp,
            )
        }
        Box(Modifier.size(12.dp).background(if (vm.connected) Color(0xFF66BB6A) else Color(0xFFBDBDBD), CircleShape))
    }
}

@Composable
private fun BusyBar(text: String) {
    Row(
        Modifier.fillMaxWidth().background(Color(0xFFE3F2FD)).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        Spacer(Modifier.width(12.dp))
        Text(text, fontSize = 14.sp)
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.padding(top = 12.dp, bottom = 6.dp))
}

@Composable
private fun ConnectScreen(vm: ScannerViewModel, permissionsGranted: Boolean, requestPermissions: () -> Unit) {
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        item {
            SectionTitle("1. Choose adapter type")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ConnectionMode.entries.forEach { m ->
                    FilterChip(selected = vm.mode == m, onClick = { vm.mode = m }, label = { Text(m.label, fontSize = 13.sp) })
                }
            }
            if (vm.connected) {
                Spacer(Modifier.height(12.dp))
                Button(onClick = vm::disconnect, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF757575))) {
                    Text("Disconnect")
                }
            }
            if (!permissionsGranted && vm.mode != ConnectionMode.DEMO) {
                Spacer(Modifier.height(12.dp))
                Text("Bluetooth permission is required to find your adapter.")
                Button(onClick = requestPermissions) { Text("Grant Bluetooth permission") }
            }
        }
        when (vm.mode) {
            ConnectionMode.CLASSIC -> {
                item {
                    SectionTitle("2. Pick your paired adapter")
                    Text(
                        "Plug the adapter into the car's OBD2 port (under the dashboard, driver side) and turn the key ON. " +
                            "Pair it once in Settings > Connections > Bluetooth (PIN is usually 1234 or 0000). It is often named OBDII, OBD2 or V-LINK.",
                        fontSize = 13.sp, color = Color.DarkGray,
                    )
                    OutlinedButton(onClick = vm::loadPairedDevices, modifier = Modifier.padding(vertical = 8.dp)) { Text("Refresh paired list") }
                    if (vm.pairedDevices.isEmpty()) Text("No paired devices found.", color = Color.Gray)
                }
                items(vm.pairedDevices, key = { it.address }) { d -> DeviceRow(d) { vm.connect(d) } }
            }
            ConnectionMode.BLE -> {
                item {
                    SectionTitle("2. Scan for your BLE adapter")
                    Text(
                        "BLE adapters do NOT need pairing in Settings. Plug in, turn the key ON, then scan.",
                        fontSize = 13.sp, color = Color.DarkGray,
                    )
                    Button(
                        onClick = { if (vm.bleScanning) vm.stopBleScan() else vm.startBleScan() },
                        modifier = Modifier.padding(vertical = 8.dp),
                    ) { Text(if (vm.bleScanning) "Stop scanning" else "Scan for adapters") }
                    if (vm.bleScanning) Text("Scanning...", color = Color.Gray)
                }
                items(vm.bleDevices, key = { it.address }) { d -> DeviceRow(d) { vm.connect(d) } }
            }
            ConnectionMode.DEMO -> item {
                SectionTitle("2. Try it without a car")
                Text(
                    "Demo mode connects to a pretend car with a few problems (lean condition, misfire, catalytic converter) so you can see how the app works.",
                    fontSize = 13.sp, color = Color.DarkGray,
                )
                Button(onClick = { vm.connect(null) }, modifier = Modifier.padding(vertical = 8.dp)) { Text("Connect to demo car") }
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun DeviceRow(d: DeviceItem, onClick: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable(onClick = onClick)) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(d.name, fontWeight = FontWeight.SemiBold)
                Text(d.address, fontSize = 12.sp, color = Color.Gray)
            }
            Text("Connect", color = Blue, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun CodesScreen(vm: ScannerViewModel) {
    val context = LocalContext.current
    var confirmClear by remember { mutableStateOf(false) }
    val r = vm.result

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        item {
            Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = vm::readCodes, enabled = vm.connected && vm.busy == null) { Text("Read codes") }
                OutlinedButton(onClick = { confirmClear = true }, enabled = vm.connected && vm.busy == null) { Text("Clear") }
                OutlinedButton(onClick = { vm.shareReport(context) }, enabled = r != null) { Text("Share") }
            }
        }
        if (r == null) {
            item { Text("Connect to a vehicle to read trouble codes.", color = Color.Gray, modifier = Modifier.padding(top = 16.dp)) }
            return@LazyColumn
        }
        item { SummaryCard(vm) }
        if (r.insights.isNotEmpty()) {
            item { SectionTitle("Analysis") }
            items(r.insights) { InsightCard(it) }
        }
        item { SectionTitle("Trouble codes (${r.codes.size})") }
        items(r.codes, key = { it.code + it.status.name }) { CodeCard(it) }
        item {
            Text(
                "Information only. Have a qualified mechanic confirm before making repairs.",
                fontSize = 12.sp, color = Color.Gray, modifier = Modifier.padding(vertical = 16.dp),
            )
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear trouble codes?") },
            text = {
                Text(
                    "This turns off the Check Engine light and erases stored codes and freeze-frame data. " +
                        "It also resets the emissions readiness monitors, so the car will NOT pass an emissions inspection " +
                        "until it has been driven for several days.\n\nFor best results: engine OFF, key ON.\n\n" +
                        "Clearing codes does not fix the problem; they will return if the fault is still there."
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmClear = false; vm.clearCodes() }) { Text("Clear codes", color = Color(0xFFC62828)) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SummaryCard(vm: ScannerViewModel) {
    val r = vm.result ?: return
    val mil = r.readiness?.milOn
    Card(Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(14.dp).background(
                        when (mil) { true -> Color(0xFFEF6C00); false -> Color(0xFF2E7D32); null -> Color.Gray },
                        CircleShape,
                    )
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    when (mil) { true -> "Check Engine light: ON"; false -> "Check Engine light: OFF"; null -> "Check Engine light: unknown" },
                    fontWeight = FontWeight.Bold,
                )
            }
            val stored = r.codes.count { it.status == CodeStatus.STORED }
            val pending = r.codes.count { it.status == CodeStatus.PENDING }
            val permanent = r.codes.count { it.status == CodeStatus.PERMANENT }
            Text("$stored stored  ·  $pending pending  ·  $permanent permanent", fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp))
            r.vin?.let { Text("VIN: $it", fontSize = 13.sp, color = Color.DarkGray) }
            r.batteryVolts?.let { Text("Battery: %.1f V".format(it), fontSize = 13.sp, color = Color.DarkGray) }
        }
    }
}

@Composable
private fun SeverityBadge(s: Severity) {
    Text(
        s.label.uppercase(),
        color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold,
        modifier = Modifier.background(severityColor(s), RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
private fun InsightCard(i: Insight) {
    Card(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        colors = CardDefaults.cardColors(containerColor = severityColor(i.severity).copy(alpha = 0.10f)),
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SeverityBadge(i.severity)
                Spacer(Modifier.width(8.dp))
                Text(i.title, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            }
            Text(i.detail, fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp))
        }
    }
}

@Composable
private fun CodeCard(c: FoundCode) {
    var expanded by remember { mutableStateOf(false) }
    val info = c.info
    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable { expanded = !expanded }) {
        Row(Modifier.height(IntrinsicSize.Min)) {
            Box(Modifier.width(6.dp).fillMaxHeight().background(severityColor(info.severity)))
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(info.code, fontWeight = FontWeight.Bold, fontSize = 18.sp, fontFamily = FontFamily.Monospace)
                    Spacer(Modifier.width(8.dp))
                    SeverityBadge(info.severity)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        c.status.label, fontSize = 11.sp, color = Blue,
                        modifier = Modifier.background(Blue.copy(alpha = 0.1f), RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
                Text(info.description, fontSize = 15.sp, modifier = Modifier.padding(top = 4.dp))
                if (!expanded) {
                    Text("Tap for causes and advice", fontSize = 12.sp, color = Color.Gray, modifier = Modifier.padding(top = 4.dp))
                } else {
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    Text(info.severity.meaning, fontSize = 13.sp, color = severityColor(info.severity), fontWeight = FontWeight.SemiBold)
                    Text("${c.status.label}: ${c.status.explanation}", fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
                    Text("System: ${info.system}${if (info.manufacturerSpecific) " (manufacturer-specific)" else ""}", fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
                    Text("Likely causes", fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp))
                    info.causes.forEach { Text("•  $it", fontSize = 14.sp) }
                    Text("What to do", fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp))
                    Text(info.advice, fontSize = 14.sp)
                }
            }
        }
    }
}

@Composable
private fun LiveScreen(vm: ScannerViewModel) {
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(Modifier.padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (vm.liveRunning) {
                Button(onClick = vm::stopLive, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828))) { Text("Stop") }
            } else {
                Button(onClick = vm::startLive, enabled = vm.connected && vm.busy == null) { Text("Start live data") }
            }
            FilterChip(selected = vm.units == Units.IMPERIAL, onClick = { vm.units = Units.IMPERIAL }, label = { Text("°F / mph") })
            FilterChip(selected = vm.units == Units.METRIC, onClick = { vm.units = Units.METRIC }, label = { Text("°C / km/h") })
        }
        if (!vm.connected) Text("Connect to a vehicle first.", color = Color.Gray)
        LazyColumn {
            items(vm.livePids()) { pid ->
                val def = Pids[pid] ?: return@items
                val v = vm.liveValues[pid]
                Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(def.name, modifier = Modifier.weight(1f), fontSize = 15.sp)
                    if (v != null) {
                        val (text, unit) = def.format(v, vm.units)
                        Text(text, fontWeight = FontWeight.Bold, fontSize = 20.sp, fontFamily = FontFamily.Monospace)
                        Text(" $unit", fontSize = 13.sp, color = Color.Gray)
                    } else {
                        Text("--", color = Color.Gray, fontSize = 20.sp)
                    }
                }
                HorizontalDivider()
            }
            item {
                Text(
                    "Tip: fuel trims above +10% or below -10% point to a lean or rich condition.",
                    fontSize = 12.sp, color = Color.Gray, modifier = Modifier.padding(vertical = 12.dp),
                )
            }
        }
    }
}

@Composable
private fun StatusScreen(vm: ScannerViewModel) {
    val r = vm.result
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        item {
            SectionTitle("Vehicle")
            InfoRow("VIN", r?.vin ?: "—")
            InfoRow("Protocol", vm.protocolInfo.ifBlank { "—" })
            InfoRow("Adapter", vm.adapterInfo.ifBlank { "—" })
            InfoRow("Battery", r?.batteryVolts?.let { "%.1f V".format(it) } ?: "—")
            InfoRow("Live sensors supported", if (vm.connected) vm.livePids().size.toString() else "—")
        }
        val rd = r?.readiness
        item { SectionTitle("Emissions readiness monitors") }
        if (rd == null) {
            item { Text("Read codes to see readiness.", color = Color.Gray) }
        } else {
            item {
                Text(
                    if (rd.incomplete.isEmpty()) "All supported monitors are complete - ready for an OBD emissions test."
                    else "${rd.incomplete.size} monitor(s) not complete. Most states allow at most 1 incomplete on 2001+ vehicles.",
                    fontSize = 13.sp, color = Color.DarkGray, modifier = Modifier.padding(bottom = 6.dp),
                )
            }
            items(rd.monitors.filter { it.available }) { m ->
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    Text(m.name, modifier = Modifier.weight(1f))
                    Text(
                        if (m.complete) "Complete" else "Not complete",
                        color = if (m.complete) Color(0xFF2E7D32) else Color(0xFFEF6C00),
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
        val ff = r?.freezeFrame
        item { SectionTitle("Freeze frame") }
        if (ff == null) {
            item { Text("No freeze frame stored.", color = Color.Gray) }
        } else {
            item { Text("Conditions when ${ff.triggerCode} was set:", fontSize = 13.sp, color = Color.DarkGray) }
            items(ff.values) { (def, v) ->
                val (text, unit) = def.format(v, vm.units)
                InfoRow(def.name, "$text $unit")
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
        Text(label, modifier = Modifier.weight(1f), color = Color.DarkGray)
        Text(value, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun LogScreen(vm: ScannerViewModel) {
    var cmd by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()
    LaunchedEffect(vm.log.size) { if (vm.log.isNotEmpty()) listState.animateScrollToItem(vm.log.size - 1) }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Text(
            "Raw adapter traffic. Advanced: send ELM327 commands such as ATRV or 010C.",
            fontSize = 12.sp, color = Color.Gray, modifier = Modifier.padding(vertical = 8.dp),
        )
        LazyColumn(Modifier.weight(1f).fillMaxWidth().background(Color(0xFF263238)).padding(8.dp), state = listState) {
            items(vm.log) { Text(it, color = Color(0xFFB2FF59), fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
        }
        Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = cmd, onValueChange = { cmd = it }, singleLine = true, modifier = Modifier.weight(1f), placeholder = { Text("e.g. 0105") })
            Spacer(Modifier.width(8.dp))
            Button(onClick = { if (cmd.isNotBlank()) { vm.sendRaw(cmd); cmd = "" } }, enabled = vm.connected) { Text("Send") }
        }
    }
}
