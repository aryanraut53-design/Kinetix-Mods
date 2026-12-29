package com.kinetix.mods.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.kinetix.mods.data.*
import kotlinx.coroutines.launch

/**
 * Corporate-style full-screen OTA update experience.
 * Automatically blocks when a mandatory update is active; otherwise slides in as an overlay.
 */
@Composable
fun OtaHost(vm: MainViewModel) {
    val st by vm.otaManager.state.collectAsState()
    val visible = vm.showOtaSheet || st.shouldAutoShow

    androidx.compose.animation.AnimatedVisibility(
        visible = visible,
        modifier = Modifier.fillMaxSize().zIndex(15f),
        enter = fadeIn() + slideInVertically { it / 6 },
        exit = fadeOut() + slideOutVertically { it / 6 },
    ) {
        OtaUpdateScreen(vm, st)
    }
}

@Composable
fun OtaUpdateScreen(vm: MainViewModel, st: OtaUiState) {
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val manifest = st.manifest
    val isMandatory = st.isMandatory

    BackHandler(enabled = true) {
        if (!isMandatory) {
            vm.otaManager.dismissForSession()
            vm.showOtaSheet = false
        }
    }

    val toneColor = when (st.status) {
        OtaStatus.UP_TO_DATE, OtaStatus.READY_TO_INSTALL -> Safe
        OtaStatus.FAILED -> cs.error
        else -> cs.primary
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = cs.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding(),
        ) {
            // Top corporate bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(60.dp)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!isMandatory) {
                    IconButton({
                        vm.haptic(H.LIGHT)
                        vm.otaManager.dismissForSession()
                        vm.showOtaSheet = false
                    }) {
                        Icon(Sym.ArrowBack, "Back")
                    }
                } else {
                    Spacer(Modifier.width(12.dp))
                }
                Text(
                    "Software Update",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.ExtraBold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    st.channel.uppercase(),
                    modifier = Modifier
                        .padding(end = 10.dp)
                        .clip(CircleShape)
                        .background(if (st.channel == "beta") Caution.copy(alpha = 0.16f) else cs.primary.copy(alpha = 0.12f))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Black,
                    color = if (st.channel == "beta") Caution else cs.primary,
                    letterSpacing = 1.sp,
                )
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Spacer(Modifier.height(4.dp))

                // Hero status emblem
                Box(
                    modifier = Modifier
                        .size(104.dp)
                        .clip(RoundedCornerShape(32.dp))
                        .background(
                            Brush.linearGradient(
                                listOf(toneColor.copy(alpha = 0.22f), toneColor.copy(alpha = 0.08f))
                            )
                        )
                        .border(1.5.dp, toneColor.copy(alpha = 0.35f), RoundedCornerShape(32.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    when (st.status) {
                        OtaStatus.CHECKING -> CircularProgressIndicator(Modifier.size(44.dp), strokeWidth = 3.5.dp, color = toneColor)
                        OtaStatus.VERIFYING -> CircularProgressIndicator(Modifier.size(44.dp), strokeWidth = 3.5.dp, color = Safe)
                        OtaStatus.UP_TO_DATE -> Icon(Sym.CheckCircle, null, Modifier.size(48.dp), tint = Safe)
                        OtaStatus.READY_TO_INSTALL -> Icon(Sym.VerifiedUser, null, Modifier.size(48.dp), tint = Safe)
                        OtaStatus.FAILED -> Icon(Sym.ErrorOutline, null, Modifier.size(48.dp), tint = cs.error)
                        else -> Icon(Sym.SystemUpdate, null, Modifier.size(48.dp), tint = toneColor)
                    }
                }

                // Eyebrow + Headline
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (isMandatory && st.hasUpdate) {
                        Row(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(cs.errorContainer)
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(Sym.Lock, null, Modifier.size(12.dp), tint = cs.onErrorContainer)
                            Text("REQUIRED UPDATE", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Black, color = cs.onErrorContainer, letterSpacing = 0.8.sp)
                        }
                    }

                    AnimatedContent(st.status, label = "otaTitle") { status ->
                        Text(
                            text = when (status) {
                                OtaStatus.IDLE -> "Check for Updates"
                                OtaStatus.CHECKING -> "Checking for updates…"
                                OtaStatus.UP_TO_DATE -> "You're up to date"
                                OtaStatus.AVAILABLE -> manifest?.title?.ifEmpty { "Update Available" } ?: "Update Available"
                                OtaStatus.DOWNLOADING -> "Downloading update…"
                                OtaStatus.VERIFYING -> "Verifying integrity…"
                                OtaStatus.READY_TO_INSTALL -> "Ready to install"
                                OtaStatus.INSTALLING -> "Opening installer…"
                                OtaStatus.FAILED -> "Update interrupted"
                            },
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.ExtraBold,
                            textAlign = TextAlign.Center,
                            color = cs.onSurface,
                        )
                    }

                    Text(
                        text = when (st.status) {
                            OtaStatus.UP_TO_DATE -> "Kinetix Mods v${st.currentVersion} is the latest version on the ${st.channel} channel."
                            OtaStatus.CHECKING -> "Contacting release servers and verifying version metadata."
                            OtaStatus.VERIFYING -> "Computing SHA-256 package checksum before installation."
                            OtaStatus.READY_TO_INSTALL -> if (st.verifiedSha256) "Package verified and ready. Tap below to complete installation." else "Download complete. Tap below to install the update."
                            OtaStatus.FAILED -> st.error.ifEmpty { "Something went wrong while updating. Please retry." }
                            OtaStatus.DOWNLOADING -> "Please keep the app open while the update package downloads."
                            else -> if (manifest != null) "A new release of Kinetix Mods is available with improvements and fixes." else "Keep Kinetix Mods secure and up to date over the air."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.widthIn(max = 420.dp),
                    )
                }

                // Version comparison pill
                if (manifest != null && st.status != OtaStatus.UP_TO_DATE) {
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(cs.surfaceContainerHigh)
                            .border(1.dp, cs.outlineVariant, CircleShape)
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("v${st.currentVersion}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelLarge, color = cs.onSurfaceVariant)
                        Icon(Sym.ArrowForward, null, Modifier.size(16.dp), tint = cs.primary)
                        Text("v${manifest.version}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Black, color = cs.primary)
                    }
                }

                // Download progress & live telemetry
                AnimatedVisibility(st.status == OtaStatus.DOWNLOADING || st.status == OtaStatus.VERIFYING) {
                    val animP by animateFloatAsState(st.progress.coerceIn(0f, 1f), label = "otaProg")
                    Surface(
                        modifier = Modifier.fillMaxWidth().widthIn(max = 520.dp),
                        shape = RoundedCornerShape(22.dp),
                        color = cs.surfaceContainer,
                        border = BorderStroke(1.dp, cs.outlineVariant),
                    ) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    if (st.status == OtaStatus.VERIFYING) "Verifying SHA-256…" else "${formatOtaBytes(st.downloadedBytes)} / ${formatOtaBytes(st.totalBytes)}",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    "${(animP * 100).toInt()}%",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Black,
                                    color = cs.primary,
                                )
                            }
                            LinearWavyProgressIndicator(
                                progress = { animP },
                                modifier = Modifier.fillMaxWidth(),
                                color = if (st.status == OtaStatus.VERIFYING) Safe else cs.primary,
                            )
                            if (st.status == OtaStatus.DOWNLOADING) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(
                                        if (st.speedBytesPerSec > 0) "${formatOtaBytes(st.speedBytesPerSec)}/s" else "Connecting…",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = cs.onSurfaceVariant,
                                    )
                                    Text(
                                        formatOtaEta(st.etaSeconds),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = cs.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }

                // Release details & What's new card
                if (manifest != null && st.status != OtaStatus.UP_TO_DATE) {
                    Surface(
                        modifier = Modifier.fillMaxWidth().widthIn(max = 520.dp),
                        shape = RoundedCornerShape(24.dp),
                        color = cs.surfaceContainer,
                        border = BorderStroke(1.dp, cs.outlineVariant),
                    ) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("What's new", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold)
                                Text(
                                    buildString {
                                        if (manifest.sizeBytes > 0) append(formatOtaBytes(manifest.sizeBytes))
                                        if (manifest.sizeBytes > 0 && manifest.releaseDate.isNotBlank()) append(" · ")
                                        if (manifest.releaseDate.isNotBlank()) append(manifest.releaseDate)
                                    }.ifEmpty { manifest.source },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = cs.onSurfaceVariant,
                                )
                            }
                            HorizontalDivider(color = cs.outlineVariant)
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (manifest.resolvedNotes.isEmpty()) {
                                    Text("No release notes provided.", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                                } else {
                                    manifest.resolvedNotes.forEach { note ->
                                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
                                            Box(
                                                Modifier
                                                    .padding(top = 6.dp)
                                                    .size(6.dp)
                                                    .clip(CircleShape)
                                                    .background(cs.primary)
                                            )
                                            Text(note, style = MaterialTheme.typography.bodyMedium, color = cs.onSurface, modifier = Modifier.weight(1f))
                                        }
                                    }
                                }
                            }
                            // Provenance & integrity row
                            HorizontalDivider(color = cs.outlineVariant)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Icon(Sym.Shield, null, Modifier.size(14.dp), tint = if (manifest.sha256.isNotBlank()) Safe else cs.onSurfaceVariant)
                                    Text(
                                        if (manifest.sha256.isNotBlank()) "SHA-256 verified release" else "Signed APK via ${manifest.source}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (manifest.sha256.isNotBlank()) Safe else cs.onSurfaceVariant,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                                Text(manifest.source, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                            }
                        }
                    }
                }

                // Current build info footer card (when up to date / idle)
                if (manifest == null || st.status == OtaStatus.UP_TO_DATE) {
                    Surface(
                        modifier = Modifier.fillMaxWidth().widthIn(max = 520.dp),
                        shape = RoundedCornerShape(22.dp),
                        color = cs.surfaceContainer,
                        border = BorderStroke(1.dp, cs.outlineVariant),
                    ) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            DevSpecRow("Current version", "v${st.currentVersion} (${st.currentVersionCode})")
                            HorizontalDivider(color = cs.outlineVariant)
                            DevSpecRow("Release channel", st.channel.replaceFirstChar { it.uppercase() })
                            HorizontalDivider(color = cs.outlineVariant)
                            DevSpecRow("Last checked", formatRelativeCheck(st.lastCheckedAt))
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
            }

            // Bottom sticky action footer
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = cs.surfaceContainerLow,
                tonalElevation = 2.dp,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 14.dp)
                        .widthIn(max = 520.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    when (st.status) {
                        OtaStatus.AVAILABLE -> {
                            Button(
                                onClick = {
                                    vm.haptic(H.SELECTION)
                                    val job = scope.launch { vm.otaManager.downloadAndVerify() }
                                    vm.otaManager.attachDownloadJob(job)
                                },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Icon(Sym.RocketLaunch, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Download & Install", fontWeight = FontWeight.Bold)
                            }
                            if (!isMandatory) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(
                                        onClick = { vm.otaManager.skipCurrentVersion(); vm.showOtaSheet = false },
                                        modifier = Modifier.weight(1f),
                                    ) { Text("Skip v${manifest?.version.orEmpty()}") }
                                    TextButton(
                                        onClick = { vm.otaManager.dismissForSession(); vm.showOtaSheet = false },
                                        modifier = Modifier.weight(1f),
                                    ) { Text("Later") }
                                }
                            }
                        }

                        OtaStatus.DOWNLOADING -> {
                            OutlinedButton(
                                onClick = { vm.haptic(H.LIGHT); vm.otaManager.cancelDownload() },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
                                shapes = ButtonDefaults.shapes(),
                            ) { Text("Cancel Download", fontWeight = FontWeight.Bold) }
                        }

                        OtaStatus.VERIFYING -> {
                            Button(
                                onClick = {},
                                enabled = false,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(8.dp))
                                Text("Verifying Package…", fontWeight = FontWeight.Bold)
                            }
                        }

                        OtaStatus.READY_TO_INSTALL -> {
                            Button(
                                onClick = { vm.haptic(H.SUCCESS); vm.otaManager.installReadyUpdate() },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Icon(Sym.VerifiedUser, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(if (st.needsInstallPermission) "Grant Permission & Install" else "Install Update", fontWeight = FontWeight.Bold)
                            }
                        }

                        OtaStatus.FAILED -> {
                            Button(
                                onClick = {
                                    vm.haptic(H.SELECTION)
                                    if (st.manifest != null) {
                                        val job = scope.launch { vm.otaManager.downloadAndVerify() }
                                        vm.otaManager.attachDownloadJob(job)
                                    } else {
                                        scope.launch { vm.otaManager.check(manual = true) }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                                shapes = ButtonDefaults.shapes(),
                            ) { Text("Retry Update", fontWeight = FontWeight.Bold) }
                        }

                        else -> {
                            Button(
                                onClick = {
                                    vm.haptic(H.SELECTION)
                                    scope.launch { vm.otaManager.check(manual = true) }
                                },
                                enabled = st.status != OtaStatus.CHECKING,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                if (st.status == OtaStatus.CHECKING) {
                                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = cs.onPrimary)
                                    Spacer(Modifier.width(8.dp))
                                    Text("Checking…", fontWeight = FontWeight.Bold)
                                } else {
                                    Icon(Sym.SystemUpdate, null, Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("Check for Updates", fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DevSpecRow(label: String, value: String) {
    val cs = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = cs.onSurface)
    }
}

/**
 * Reusable corporate OTA control card for both `AboutTab` (Dev Hub) and `SettingsScreen`.
 */
@Composable
fun OtaSettingsCard(vm: MainViewModel, showAdvanced: Boolean = true, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    val st by vm.otaManager.state.collectAsState()
    val scope = rememberCoroutineScope()
    var advancedOpen by remember { mutableStateOf(false) }
    var urlDraft by remember(st.customUrl) { mutableStateOf(st.customUrl) }

    val hasUpdate = st.hasUpdate
    val badgeColor = when {
        hasUpdate -> cs.primary
        st.status == OtaStatus.UP_TO_DATE -> Safe
        st.status == OtaStatus.FAILED -> cs.error
        else -> cs.onSurfaceVariant
    }
    val badgeLabel = when {
        st.status == OtaStatus.CHECKING -> "CHECKING"
        hasUpdate && st.isMandatory -> "REQUIRED"
        hasUpdate -> "v${st.manifest?.version.orEmpty()} NEW"
        st.status == OtaStatus.UP_TO_DATE -> "UP TO DATE"
        st.status == OtaStatus.FAILED -> "ERROR"
        else -> "READY"
    }

    Surface(
        modifier = modifier.fillMaxWidth().widthIn(max = 580.dp),
        shape = RoundedCornerShape(24.dp),
        color = cs.surfaceContainer,
        border = BorderStroke(1.dp, if (hasUpdate) cs.primary.copy(alpha = 0.48f) else cs.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(badgeColor.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (st.status == OtaStatus.CHECKING) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = badgeColor)
                    } else {
                        Icon(if (st.status == OtaStatus.UP_TO_DATE) Sym.CheckCircle else Sym.SystemUpdate, null, Modifier.size(20.dp), tint = badgeColor)
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("Software Update (OTA)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = cs.onSurface)
                    Text(
                        "v${st.currentVersion} · ${formatRelativeCheck(st.lastCheckedAt)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
                Text(
                    badgeLabel,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(badgeColor.copy(alpha = 0.14f))
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Black,
                    color = badgeColor,
                    maxLines = 1,
                )
            }

            // Channel selector
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                listOf("stable" to "Stable", "beta" to "Beta").forEach { (id, label) ->
                    val sel = st.channel == id
                    FilterChip(
                        selected = sel,
                        onClick = {
                            vm.haptic(H.SELECTION)
                            vm.otaManager.setChannel(id)
                            scope.launch { vm.otaManager.check(manual = false) }
                        },
                        label = { Text(label, fontWeight = FontWeight.Bold) },
                        shape = CircleShape,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            // Primary action buttons
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                if (hasUpdate) {
                    Button(
                        onClick = { vm.haptic(H.SELECTION); vm.showOtaSheet = true },
                        modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Icon(Sym.RocketLaunch, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (st.status == OtaStatus.READY_TO_INSTALL) "Install Now" else "View Update", fontWeight = FontWeight.Bold)
                    }
                } else {
                    FilledTonalButton(
                        onClick = {
                            vm.haptic(H.SELECTION)
                            scope.launch {
                                val res = vm.otaManager.check(manual = true)
                                if (res != null) vm.showOtaSheet = true
                            }
                        },
                        enabled = st.status != OtaStatus.CHECKING,
                        modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Icon(Sym.SystemUpdate, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (st.status == OtaStatus.CHECKING) "Checking…" else "Check Updates", fontWeight = FontWeight.Bold)
                    }
                }
                OutlinedButton(
                    onClick = { vm.haptic(H.LIGHT); vm.showOtaSheet = true },
                    modifier = Modifier.heightIn(min = 44.dp),
                    shapes = ButtonDefaults.shapes(),
                ) { Text("Details") }
            }

            // Auto-check toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Auto-check on launch", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text("Silently checks every 6 hours.", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                }
                Switch(
                    checked = st.autoCheck,
                    onCheckedChange = { v -> vm.haptic(H.LIGHT); vm.otaManager.setAutoCheck(v) },
                )
            }

            if (showAdvanced) {
                HorizontalDivider(color = cs.outlineVariant)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { vm.haptic(H.LIGHT); advancedOpen = !advancedOpen }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("OTA endpoint configuration", style = MaterialTheme.typography.labelLarge, color = cs.onSurfaceVariant, fontWeight = FontWeight.SemiBold)
                    Icon(if (advancedOpen) Sym.ExpandLess else Sym.ExpandMore, null, Modifier.size(18.dp), tint = cs.onSurfaceVariant)
                }
                AnimatedVisibility(advancedOpen) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = urlDraft,
                            onValueChange = { urlDraft = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("Custom ota.json URL (optional)") },
                            placeholder = { Text("https://.../ota.json") },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    vm.otaManager.setCustomUrl(urlDraft)
                                    vm.haptic(H.SUCCESS)
                                    scope.launch { vm.otaManager.check(manual = true) }
                                },
                                modifier = Modifier.weight(1f),
                                shapes = ButtonDefaults.shapes(),
                            ) { Text("Save & Check") }
                            if (st.customUrl.isNotEmpty()) {
                                OutlinedButton(
                                    onClick = { urlDraft = ""; vm.otaManager.setCustomUrl("") },
                                    shapes = ButtonDefaults.shapes(),
                                ) { Text("Reset") }
                            }
                        }
                    }
                }
            }
        }
    }
}
