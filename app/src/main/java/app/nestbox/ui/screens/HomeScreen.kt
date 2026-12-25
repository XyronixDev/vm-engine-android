package app.nestbox.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import app.nestbox.ui.AppViewModel
import app.nestbox.ui.Routes
import app.nestbox.ui.components.Bar
import app.nestbox.ui.components.IconBtn
import app.nestbox.ui.components.NbIcons
import app.nestbox.vm.VmStatus

fun statusLabel(s: VmStatus) = when (s) {
    VmStatus.Running -> "Running"
    VmStatus.Booting -> "Starting"
    VmStatus.Killed -> "Stopped by system"
    VmStatus.Stopped -> "Powered off"
}

fun statusColor(s: VmStatus) = when (s) {
    VmStatus.Running -> Color(0xFF12B76A)
    VmStatus.Booting -> Color(0xFFF79009)
    VmStatus.Killed -> Color(0xFFF79009)
    VmStatus.Stopped -> Color(0xFF9CA3AF)
}

private val Green = Color(0xFF12B76A)
private val Ink = Color(0xFF111827)
private val Sub = Color(0xFF6B7280)
private val Line = Color(0xFFE5E7EB)

/** X8-style clean English Select System screen: one real system, no dummy list. */
@Composable
fun HomeScreen(vm: AppViewModel, nav: NavHostController) {
    val vms by vm.vms.collectAsStateWithLifecycle()
    vm.states.collectAsStateWithLifecycle().value
    val romState by vm.romState.collectAsStateWithLifecycle()
    val setupDone by vm.setupDone.collectAsStateWithLifecycle()
    val lastCrash by vm.lastCrash.collectAsStateWithLifecycle()
    val importedRom by vm.importedRom.collectAsStateWithLifecycle()
    val slimAvailable by vm.slimAvailable.collectAsStateWithLifecycle()
    val romPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) vm.importRom(uris)
    }
    LaunchedEffect(Unit) { vm.refreshImportedRom(); vm.refreshRomState(); vm.refreshSlimAvailable() }
    val machine = vms.firstOrNull()
    val st = machine?.let { vm.status(it) }

    Box(Modifier.fillMaxSize().background(Color.White)) {
        Column(
            Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 190.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("VM Engine", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Text("Select System", color = Ink, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                }
                IconBtn(NbIcons.Settings, Sub) { nav.navigate(Routes.Settings) }
            }
            Text("One rooted virtual machine. All features free.", color = Sub, fontSize = 14.sp)

            if (lastCrash != null) {
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFFFEF3F2))
                        .border(1.dp, Color(0xFFFECDCA), RoundedCornerShape(14.dp)).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("VM Engine crashed last time", color = Color(0xFFB42318), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(lastCrash!!, color = Sub, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(
                            Modifier.clip(RoundedCornerShape(10.dp)).background(Color(0xFFB42318))
                                .clickable { vm.shareCrashLog() }.padding(horizontal = 14.dp, vertical = 9.dp),
                        ) { Text("Share crash log", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold) }
                        Box(
                            Modifier.clip(RoundedCornerShape(10.dp)).border(1.dp, Line, RoundedCornerShape(10.dp))
                                .clickable { vm.dismissCrash() }.padding(horizontal = 14.dp, vertical = 9.dp),
                        ) { Text("Dismiss", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.Medium) }
                    }
                }
            }

            // The one real ROM card
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color(0xFFF9FAFB))
                    .border(1.5.dp, Green, RoundedCornerShape(16.dp)).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.size(48.dp).clip(CircleShape).background(Green), contentAlignment = Alignment.Center) {
                        Text("13", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            when {
                                importedRom != null -> "Imported ROM"
                                slimAvailable == true -> "Android 13.0.0 Slim"
                                else -> "Android 13.0.0"
                            }, color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            importedRom?.let { "${it.name} / ${app.nestbox.engine.rom.RomStore.mb(it.bytes)}" }
                                ?: if (slimAvailable == true) "v20260927 / 810 MB + Google core / arm64"
                                else "v20260927 / 1.25 GB / arm64",
                            color = Sub, fontSize = 13.sp,
                        )
                        Text(if (st != null) statusLabel(st) else "Not created yet", color = Green, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                    Box(Modifier.size(22.dp).clip(CircleShape).border(2.dp, Green, CircleShape).background(Green))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Root ON", "Google Play", "Max refresh").forEach {
                        Box(Modifier.clip(RoundedCornerShape(999.dp)).background(Color(0xFFECFDF3)).padding(horizontal = 10.dp, vertical = 5.dp)) {
                            Text(it, color = Color(0xFF067647), fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                }
                if (!romState.downloaded) {
                    Box(
                        Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(12.dp))
                            .border(1.dp, Green, RoundedCornerShape(12.dp))
                            .clickable(enabled = !romState.downloading) { vm.downloadRom() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            if (romState.downloading) "Downloading ${(romState.progress * 100).toInt()}%"
                            else if (slimAvailable == true) "Download Slim System (810 MB + core)"
                            else "Download System (1.25 GB)",
                            color = Green, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                Box(
                    Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(12.dp))
                        .border(1.dp, Line, RoundedCornerShape(12.dp))
                        .clickable(enabled = !romState.downloading) { romPicker.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("Import ROM from Storage", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
                Text(
                    "One combined zip (system.img + vendor.img) or the system + vendor zips together. Verified before use; no download needed.",
                    color = Sub, fontSize = 12.sp,
                )
                if (romState.downloading || romState.label.isNotBlank()) {
                    Bar(romState.progress.coerceIn(0f, 1f), Line, Green, 6.dp, 3.dp)
                    if (romState.label.isNotBlank()) Text(romState.label, color = Sub, fontSize = 12.sp)
                }
            }

            if (setupDone["processes"] != true) {
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFFFFF7E6))
                        .clickable { nav.navigate(Routes.Setup) }.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("One-time phone setup needed", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        Text("Tap to finish setup so the machine is not stopped.", color = Sub, fontSize = 13.sp)
                    }
                    Text("Fix ›", color = Color(0xFFB54708), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            if (machine != null) {
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFFF9FAFB))
                        .border(1.dp, Line, RoundedCornerShape(14.dp))
                        .clickable { nav.navigate(Routes.detail(machine.id)) }.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Machine Settings", color = Ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        Text("Root Management · Test root · Display · Performance", color = Sub, fontSize = 13.sp)
                    }
                    Text("›", color = Sub, fontSize = 22.sp)
                }
            }
            if (machine != null) {
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFFF9FAFB))
                        .border(1.dp, Line, RoundedCornerShape(14.dp))
                        .clickable { nav.navigate(Routes.transfer(machine.id)) }.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Import App / Files", color = Ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        Text("Install APK · import files · Via Browser · Root Checker", color = Sub, fontSize = 13.sp)
                    }
                    Text("›", color = Sub, fontSize = 22.sp)
                }
            }
            Text(
                "Needs a 64-bit (arm64) phone with 4 GB RAM or more. First start downloads the system if needed (Wi-Fi recommended).",
                color = Sub, fontSize = 12.sp,
            )
        }
        Column(
            Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(20.dp).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val running = st == VmStatus.Running || st == VmStatus.Booting
            if (running && machine != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(
                        Modifier.weight(1f).height(56.dp).clip(RoundedCornerShape(14.dp)).background(Color(0xFF0A9D2E))
                            .clickable { nav.navigate(Routes.run(machine.id)) },
                        contentAlignment = Alignment.Center,
                    ) { Text("Enter System", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                    Box(
                        Modifier.weight(1f).height(56.dp).clip(RoundedCornerShape(14.dp)).background(Color(0xFF175CD3))
                            .clickable {
                                vm.restart(machine.id)
                                nav.navigate(Routes.run(machine.id))
                            },
                        contentAlignment = Alignment.Center,
                    ) { Text("Restart System", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                }
                Box(
                    Modifier.fillMaxWidth().height(52.dp).clip(RoundedCornerShape(14.dp))
                        .border(1.5.dp, Color(0xFFD92D20), RoundedCornerShape(14.dp))
                        .clickable { vm.powerOff(machine.id) },
                    contentAlignment = Alignment.Center,
                ) { Text("Power Off", color = Color(0xFFD92D20), fontSize = 16.sp, fontWeight = FontWeight.Bold) }
            } else {
                Box(
                    Modifier.fillMaxWidth().height(56.dp).clip(RoundedCornerShape(14.dp)).background(Color(0xFF0A9D2E))
                        .clickable {
                            val id = vm.startSystem()
                            nav.navigate(Routes.run(id))
                        },
                    contentAlignment = Alignment.Center,
                ) { Text("Start System", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold) }
            }
        }
    }
}
