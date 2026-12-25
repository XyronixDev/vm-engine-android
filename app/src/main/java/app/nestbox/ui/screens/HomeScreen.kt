package app.nestbox.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import app.nestbox.ui.AppViewModel
import app.nestbox.ui.Routes
import app.nestbox.ui.components.Bar
import app.nestbox.ui.components.IconBtn
import app.nestbox.ui.components.LogoMark
import app.nestbox.ui.components.NbIcons
import app.nestbox.ui.components.StatusDot
import app.nestbox.ui.theme.Nb
import app.nestbox.ui.theme.mono
import app.nestbox.ui.theme.ui
import app.nestbox.vm.Catalog
import app.nestbox.vm.VmStatus

fun statusLabel(s: VmStatus) = when (s) {
    VmStatus.Running -> "Running"
    VmStatus.Booting -> "Starting"
    VmStatus.Killed -> "Stopped by system"
    VmStatus.Stopped -> "Powered off"
}

fun statusColor(s: VmStatus) = when (s) {
    VmStatus.Running -> Nb.Green
    VmStatus.Booting -> Nb.Amber
    VmStatus.Killed -> Nb.Amber
    VmStatus.Stopped -> Nb.PoweredOff
}

/**
 * VM Engine home: one premium dark theme (same Nb design system as every
 * other screen), one real system card, display-size selector inline,
 * Start / Enter / Restart / Power Off. No dummy buttons.
 */
@Composable
fun HomeScreen(vm: AppViewModel, nav: NavHostController) {
    val vms by vm.vms.collectAsStateWithLifecycle()
    vm.states.collectAsStateWithLifecycle().value
    vm.readiness.collectAsStateWithLifecycle().value
    val romState by vm.romState.collectAsStateWithLifecycle()
    val setupDone by vm.setupDone.collectAsStateWithLifecycle()
    val lastCrash by vm.lastCrash.collectAsStateWithLifecycle()
    val importedRom by vm.importedRom.collectAsStateWithLifecycle()
    val slimAvailable by vm.slimAvailable.collectAsStateWithLifecycle()
    val romPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) vm.importRom(uris)
    }
    val romExporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) vm.exportRom(uri)
    }
    LaunchedEffect(Unit) { vm.refreshImportedRom(); vm.refreshRomState(); vm.refreshSlimAvailable() }
    val machine = vms.firstOrNull()
    val st = machine?.let { vm.status(it) }
    val running = st == VmStatus.Running || st == VmStatus.Booting
    val readiness = machine?.let { vm.readiness(it.id) }
    // Auto-open only when 100% ready (boot + debloat + apps installed).
    var autoOpened by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    LaunchedEffect(readiness?.ready) {
        if (readiness?.ready == true && machine != null && !autoOpened) {
            autoOpened = true
            nav.navigate(Routes.run(machine.id))
        }
        if (readiness?.ready != true) autoOpened = false
    }

    Box(Modifier.fillMaxSize().background(Nb.Bg)) {
        Column(
            Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 210.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                LogoMark(48.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("VM Engine", style = ui(Nb.T13, 600, Nb.Green))
                    Text("Select System", style = ui(Nb.T28, 700, Nb.Text))
                }
                IconBtn(NbIcons.Settings, Nb.Text2) { nav.navigate(Routes.Settings) }
            }
            Text("One rooted virtual machine. All features free.", style = ui(Nb.T14, 400, Nb.Text3))

            if (lastCrash != null) {
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R20)).background(Nb.Surface)
                        .border(1.dp, Nb.Red, RoundedCornerShape(Nb.R20)).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("VM Engine crashed last time", style = ui(Nb.T15, 600, Nb.Red))
                    Text(lastCrash!!, style = ui(Nb.T12, 400, Nb.Text3))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(
                            Modifier.clip(RoundedCornerShape(Nb.R12)).background(Nb.Red)
                                .clickable { vm.shareCrashLog() }.padding(horizontal = 16.dp, vertical = 10.dp),
                        ) { Text("Share crash log", style = ui(Nb.T13, 600, Nb.Bg)) }
                        Box(
                            Modifier.clip(RoundedCornerShape(Nb.R12)).border(1.dp, Nb.Outline, RoundedCornerShape(Nb.R12))
                                .clickable { vm.dismissCrash() }.padding(horizontal = 16.dp, vertical = 10.dp),
                        ) { Text("Dismiss", style = ui(Nb.T13, 500, Nb.Text)) }
                    }
                }
            }

            // The one real system card
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R24)).background(Nb.Surface)
                    .border(1.5.dp, Nb.Accent, RoundedCornerShape(Nb.R24)).padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Box(Modifier.size(54.dp).clip(CircleShape).background(Nb.Accent), contentAlignment = Alignment.Center) {
                        Text("13", style = ui(Nb.T16, 700, Nb.OnAccent))
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            when {
                                importedRom != null -> "Imported ROM"
                                slimAvailable == true -> "Android 13.0.0 Slim"
                                else -> "Android 13.0.0"
                            }, style = ui(Nb.T16, 600, Nb.Text),
                        )
                        Text(
                            importedRom?.let { "${it.name} / ${app.nestbox.engine.rom.RomStore.mb(it.bytes)}" }
                                ?: if (slimAvailable == true) "v20260927 / 810 MB + Google core / arm64"
                                else "v20260927 / 1.25 GB / arm64",
                            style = mono(Nb.T12, 400, Nb.Text3),
                        )
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            StatusDot(if (st != null) statusColor(st) else Nb.PoweredOff, 8.dp)
                            Text(if (st != null) statusLabel(st) else "Not created yet", style = ui(Nb.T13, 500, Nb.Green))
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Root ON", "Google Play", "Max refresh").forEach {
                        Box(Modifier.clip(RoundedCornerShape(Nb.RPill)).background(Nb.AccentContainer).padding(horizontal = 11.dp, vertical = 6.dp)) {
                            Text(it, style = ui(Nb.T12, 600, Nb.Green))
                        }
                    }
                }
                if (!romState.downloaded) {
                    Box(
                        Modifier.fillMaxWidth().height(50.dp).clip(RoundedCornerShape(Nb.R16))
                            .border(1.5.dp, Nb.Accent, RoundedCornerShape(Nb.R16))
                            .clickable(enabled = !romState.downloading) { vm.downloadRom() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            if (romState.downloading) "Downloading ${(romState.progress * 100).toInt()}%"
                            else if (slimAvailable == true) "Download Slim System (810 MB + core)"
                            else "Download System (1.25 GB)",
                            style = ui(Nb.T15, 600, Nb.Green),
                        )
                    }
                }
                Box(
                    Modifier.fillMaxWidth().height(50.dp).clip(RoundedCornerShape(Nb.R16)).background(Nb.Surface2)
                        .clickable(enabled = !romState.downloading) { romPicker.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                    contentAlignment = Alignment.Center,
                ) { Text("Import ROM ZIP — Install", style = ui(Nb.T15, 600, Nb.Text)) }
                Box(
                    Modifier.fillMaxWidth().height(50.dp).clip(RoundedCornerShape(Nb.R16)).background(Nb.Surface2)
                        .clickable(enabled = !romState.downloading && (romState.downloaded || importedRom != null)) {
                            romExporter.launch("VMEngine-Android13-ROM.zip")
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (romState.downloaded || importedRom != null) "Export ROM ZIP"
                        else "Export ROM ZIP (download first)",
                        style = ui(Nb.T15, 600, if (romState.downloaded || importedRom != null) Nb.Text else Nb.Text4),
                    )
                }
                Text(
                    "Import: select a ROM zip (exported here, combined, or system + vendor) — verified, installed and started automatically. Export saves the downloaded ROM as one zip you can import anywhere.",
                    style = ui(Nb.T12, 400, Nb.Text3).copy(lineHeight = Nb.T12 * 1.4),
                )
                if (romState.downloading || romState.label.isNotBlank()) {
                    Bar(romState.progress.coerceIn(0f, 1f), Nb.Surface3, Nb.Accent, 6.dp, 3.dp)
                    if (romState.label.isNotBlank()) Text(romState.label, style = ui(Nb.T12, 400, Nb.Text3))
                }
            }

            // Display size (9:16) — inline selector, always visible on Home.
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R24)).background(Nb.Surface).padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Display Size (9:16)", style = ui(Nb.T16, 600, Nb.Text))
                Text(
                    if (machine == null) "Pick a size, then Start System. Smaller is smoother."
                    else if (running) "Applies on next restart. Smaller is smoother."
                    else "Applies when the system starts. Smaller is smoother.",
                    style = ui(Nb.T12, 400, Nb.Text3),
                )
                Catalog.resolutions.forEach { res ->
                    val selected = (machine?.res ?: "540×1200") == res
                    val label = when (res) {
                        "540×1200" -> "Smooth — recommended"
                        "720×1600" -> "Sharper"
                        else -> "Sharpest — slowest"
                    }
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R16))
                            .background(if (selected) Nb.AccentContainer else Nb.Surface2)
                            .border(1.5.dp, if (selected) Nb.Accent else Color.Transparent, RoundedCornerShape(Nb.R16))
                            .clickable { vm.setDisplaySize(res) }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            Modifier.size(22.dp).clip(CircleShape)
                                .border(2.dp, if (selected) Nb.Accent else Nb.Outline, CircleShape)
                                .background(if (selected) Nb.Accent else Color.Transparent),
                            contentAlignment = Alignment.Center,
                        ) { if (selected) Text("✓", style = ui(Nb.T12, 700, Nb.OnAccent)) }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(res, style = mono(Nb.T15, 600, Nb.Text))
                            Text(label, style = ui(Nb.T12, 400, Nb.Text3))
                        }
                    }
                }
            }

            if (setupDone["processes"] != true) {
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R20)).background(Nb.BannerBg)
                        .clickable { nav.navigate(Routes.Setup) }.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("One-time phone setup needed", style = ui(Nb.T15, 600, Nb.BannerFg))
                        Text("Tap to finish setup so the machine is not stopped.", style = ui(Nb.T13, 400, Nb.BannerSub))
                    }
                    Text("Fix ›", style = ui(Nb.T15, 600, Nb.BannerFg))
                }
            }

            if (machine != null) {
                HomeRow("Machine Settings", "Root Management · Test root · Display · Performance") {
                    nav.navigate(Routes.detail(machine.id))
                }
                HomeRow("Import App / Files", "Install APK · import files · Via Browser · Root Checker") {
                    nav.navigate(Routes.transfer(machine.id))
                }
            }
            Text(
                "Needs a 64-bit (arm64) phone with 4 GB RAM or more. First start downloads the system if needed (Wi-Fi recommended).",
                style = ui(Nb.T12, 400, Nb.Text4).copy(lineHeight = Nb.T12 * 1.4),
            )
        }

        Column(
            Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(20.dp).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (running && machine != null) {
                if (st == VmStatus.Booting) {
                    // Preparing: real stage + progress, Enter disabled until Ready.
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R16)).background(Nb.Surface)
                            .border(1.5.dp, Nb.Accent, RoundedCornerShape(Nb.R16)).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("Preparing system… ${((readiness?.pct ?: 0f) * 100).toInt()}%",
                            style = ui(Nb.T16, 700, Nb.Text))
                        Bar(readiness?.pct ?: 0f, Nb.Surface3, Nb.Accent, 6.dp, 3.dp)
                        Text(readiness?.stage ?: "Preparing system…", style = ui(Nb.T13, 400, Nb.Text3))
                        Text("Enter opens automatically when everything is ready.",
                            style = ui(Nb.T12, 400, Nb.Text4))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    val ready = st == VmStatus.Running
                    Box(
                        Modifier.weight(1f).height(58.dp).clip(RoundedCornerShape(Nb.R16))
                            .background(if (ready) Nb.Accent else Nb.Surface3)
                            .clickable(enabled = ready) { nav.navigate(Routes.run(machine.id)) },
                        contentAlignment = Alignment.Center,
                    ) { Text(if (ready) "Enter System" else "Preparing…",
                        style = ui(Nb.T16, 700, if (ready) Nb.OnAccent else Nb.Text3)) }
                    Box(
                        Modifier.weight(1f).height(58.dp).clip(RoundedCornerShape(Nb.R16)).background(Nb.Surface3)
                            .clickable { vm.restart(machine.id) },
                        contentAlignment = Alignment.Center,
                    ) { Text("Restart System", style = ui(Nb.T16, 700, Nb.Text)) }
                }
                Box(
                    Modifier.fillMaxWidth().height(54.dp).clip(RoundedCornerShape(Nb.R16))
                        .border(1.5.dp, Nb.Red, RoundedCornerShape(Nb.R16))
                        .clickable { vm.powerOff(machine.id) },
                    contentAlignment = Alignment.Center,
                ) { Text("Power Off", style = ui(Nb.T16, 700, Nb.Red)) }
            } else {
                Box(
                    Modifier.fillMaxWidth().height(58.dp).clip(RoundedCornerShape(Nb.R16)).background(Nb.Accent)
                        .clickable { vm.startSystem() },
                    contentAlignment = Alignment.Center,
                ) { Text("Start System", style = ui(Nb.T16, 700, Nb.OnAccent)) }
            }
        }
    }
}

@Composable
private fun HomeRow(title: String, sub: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R20)).background(Nb.Surface)
            .clickable(onClick = onClick).padding(18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, style = ui(Nb.T16, 600, Nb.Text))
            Text(sub, style = ui(Nb.T13, 400, Nb.Text3))
        }
        Text("›", style = ui(Nb.T24, 400, Nb.Text3))
    }
}
