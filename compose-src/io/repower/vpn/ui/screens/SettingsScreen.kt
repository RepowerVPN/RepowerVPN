package io.repower.vpn.ui.screens

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.repower.vpn.AppViewModel
import io.repower.vpn.UpdateState
import io.repower.vpn.core.AlwaysOnVpn
import io.repower.vpn.core.Str
import io.repower.vpn.core.ProtoIcons
import io.repower.vpn.ui.components.AssetIcon
import io.repower.vpn.ui.components.PlayChip
import io.repower.vpn.ui.components.PlaySwitchRow
import io.repower.vpn.ui.icons.AppIcons
import io.repower.vpn.ui.theme.PlayBlue
import io.repower.vpn.ui.theme.PlayBackground
import io.repower.vpn.ui.theme.PlayText
import io.repower.vpn.ui.theme.PlayRed
import io.repower.vpn.ui.theme.PlayBlueSoft
import io.repower.vpn.ui.theme.PlayTextSub

/**
 * Settings — every row does something: sub-screen, toggle or action.
 *
 * The page is split into small sections on purpose: each section collects only the
 * state it needs, so a change in one area (for example the core update status)
 * never re-composes the whole screen.
 */
@Composable
fun SettingsScreen(vm: AppViewModel, onNavigate: (String) -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .background(PlayBackground),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                Str["settings_title"],
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                color = PlayText,
                modifier = Modifier.weight(1f),
            )
            AssetIcon(ProtoIcons.APP, "R", 40.dp, 4.dp)
        }

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
        ) {
            SettingsGeneral(vm, onNavigate)
            SettingsTelegram(vm, onNavigate)
            SettingsSelfDriving(vm, onNavigate)
            SettingsNetwork(vm, onNavigate)
            SettingsPrivacy(vm)
            SettingsCore(vm)
            SettingsAbout()

            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun SettingsGeneral(vm: AppViewModel, onNavigate: (String) -> Unit) {
    val lang by vm.lang.collectAsStateWithLifecycle()
    val themeMode by vm.themeMode.collectAsStateWithLifecycle()
    val autoReconnect by vm.autoReconnect.collectAsStateWithLifecycle()

    SectionHeader(Str["sec_general"])
    SettingsRow(
        AppIcons.Language,
        Str["language"],
        Str.available.firstOrNull { it.first == lang }?.second ?: lang,
    ) { onNavigate("lang") }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text(
            Str["theme"],
            fontSize = 15.sp,
            color = PlayText,
        )
        Spacer(Modifier.height(6.dp))
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            PlayChip(Str["theme_light"], themeMode == "light", selectable = true) { vm.setThemeMode("light") }
            PlayChip(Str["theme_dark"], themeMode == "dark", selectable = true) { vm.setThemeMode("dark") }
            PlayChip(Str["theme_auto"], themeMode == "auto", selectable = true) { vm.setThemeMode("auto") }
        }
    }
    PlaySwitchRow(
        Str["auto_reconnect"],
        Str["auto_reconnect_hint"],
        autoReconnect,
    ) { vm.setAutoReconnect(it) }
}

@Composable
private fun SettingsTelegram(vm: AppViewModel, onNavigate: (String) -> Unit) {
    val tgProxyOn by vm.tgProxyOn.collectAsStateWithLifecycle()

    SectionHeader(Str["sec_telegram"])
    PlaySwitchRow(
        Str["tg_proxy"],
        Str["tg_proxy_hint"],
        tgProxyOn,
    ) { vm.setTgProxyOn(it) }
    SettingsRow(AppIcons.Proxy, Str["tg_proxy_open"], Str["tg_proxy_open_hint"]) {
        onNavigate("tgproxy")
    }
}

@Composable
private fun SettingsSelfDriving(vm: AppViewModel, onNavigate: (String) -> Unit) {
    val profiles by vm.memoryProfiles.collectAsStateWithLifecycle()
    val trust by vm.trust.collectAsStateWithLifecycle()

    SectionHeader(Str["sec_selfdriving"])
    SettingsRow(
        AppIcons.Memory,
        Str["nm_title"],
        "${profiles.size} ${Str["nm_row_sub"]}",
    ) { onNavigate("memory") }
    SettingsRow(AppIcons.Doctor, Str["doctor_title"], Str["doctor_row_sub"]) {
        onNavigate("doctor")
    }
    SettingsRow(
        AppIcons.Trust,
        Str["trust_title"],
        trust.report?.let { "${it.score}/100" } ?: Str["trust_row_sub"],
    ) { onNavigate("trust") }
}

@Composable
private fun SettingsNetwork(vm: AppViewModel, onNavigate: (String) -> Unit) {
    val context = LocalContext.current
    val bypass by vm.bypass.collectAsStateWithLifecycle()

    SectionHeader(Str["sec_network"])
    var vpnState by remember { mutableStateOf(AlwaysOnVpn.read(context)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) vpnState = AlwaysOnVpn.read(context)
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    val killStatus = when {
        vpnState.forUs && vpnState.lockdown -> Str["trust_kill_pass"]
        vpnState.forUs -> Str["trust_kill_lockdown_off"]
        vpnState.alwaysOn -> "${Str["trust_kill_other"]} (${vpnState.owner})"
        else -> Str["trust_kill_off"]
    }
    SettingsRow(AppIcons.Shield, Str["always_on_kill"], killStatus) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
    SettingsRow(
        AppIcons.Apps,
        Str["per_app_bypass"],
        "${Str["per_app_bypass_hint"]} (${bypass.size})",
    ) { onNavigate("bypass") }
    SettingsRow(AppIcons.Bolt, Str["log_title"], null) { onNavigate("log") }
}

@Composable
private fun SettingsPrivacy(vm: AppViewModel) {
    val context = LocalContext.current
    val updateState by vm.updateState.collectAsStateWithLifecycle()
    val updateUrl by vm.updateUrl.collectAsStateWithLifecycle()
    var confirmClear by remember { mutableStateOf(false) }
    val summary = updateStatusText(updateState).takeIf { it.isNotBlank() }

    SectionHeader(Str["sec_privacy"])
    SettingsRow(AppIcons.Backup, Str["backup"], Str["backup_hint"]) {
        vm.say(if (vm.backupToClipboard()) Str["backup_done"] else Str["restore_invalid"])
    }
    SettingsRow(AppIcons.Restore, Str["restore"], Str["restore_hint"]) {
        vm.say(if (vm.restoreFromClipboard()) Str["restore_done"] else Str["restore_invalid"])
    }
    SettingsRow(AppIcons.Update, Str["check_update"], summary?.let { Str.localizeDigits(it) }) {
        vm.checkUpdate()
    }
    val st = updateState.status
    val hasAction = st in setOf(
        "available", "install_permission", "download_delta", "download_full", "delta_fallback",
        "installing", "confirm_install", "install_started", "install_cancelled", "install_failed",
        "failed", "timeout", "busy",
    )
    if (hasAction) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
        ) {
            if (st == "available" || st == "install_permission") {
                if (updateState.versionName.isNotBlank()) {
                    Text(
                        Str.localizeDigits("${Str["update_new"]} ${updateState.versionName}"),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = PlayText,
                    )
                }
                val modeLabel = if (updateState.mode == "delta") Str["update_delta_label"] else Str["update_full_label"]
                val sizeText = updateSizeLine(updateState)
                if (sizeText.isNotBlank()) {
                    Spacer(Modifier.height(3.dp))
                    Text(
                        Str.localizeDigits("$modeLabel • $sizeText"),
                        fontSize = 12.sp,
                        color = PlayTextSub,
                        lineHeight = 18.sp,
                    )
                }
            }
            if (st == "download_delta" || st == "download_full" || st == "delta_fallback") {
                val progress = updateState.progress.coerceIn(0, 100)
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { progress / 100f },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                    color = PlayBlue,
                    trackColor = PlayBlueSoft,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    Str.localizeDigits("${Str["update_progress"]}: $progress%"),
                    fontSize = 12.sp,
                    color = PlayTextSub,
                )
                if (summary != null) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        Str.localizeDigits(summary),
                        fontSize = 12.sp,
                        color = PlayTextSub,
                        lineHeight = 18.sp,
                    )
                }
            } else if (summary != null && st != "available" && st != "install_permission") {
                Spacer(Modifier.height(3.dp))
                Text(
                    Str.localizeDigits(summary),
                    fontSize = 12.sp,
                    color = if (st in setOf("failed", "timeout", "install_failed", "install_cancelled")) PlayRed else PlayTextSub,
                    lineHeight = 18.sp,
                )
            }
            if (updateState.notes.isNotBlank() && (st == "available" || st == "install_permission")) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "${Str["update_notes"]}: ${updateState.notes}",
                    fontSize = 12.sp,
                    color = PlayTextSub,
                    lineHeight = 18.sp,
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (st == "available") {
                    PlayChip(Str["update_download_install"], true) { vm.installUpdate() }
                }
                if (st == "install_permission") {
                    PlayChip(Str["update_continue_install"], true) { vm.installUpdate() }
                }
                if (st in setOf("failed", "timeout", "install_failed", "install_cancelled")) {
                    PlayChip(Str["update_retry"], true) { vm.checkUpdate() }
                }
                PlayChip(Str["update_open"], false) {
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, android.net.Uri.parse(updateUrl))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                }
            }
        }
    }
    SettingsRow(AppIcons.Delete, Str["clear_data"], Str["clear_data_hint"]) {
        confirmClear = true
    }
    if (confirmClear) {
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                Str["delete_confirm"],
                fontSize = 14.sp,
                color = PlayText,
                modifier = Modifier.weight(1f),
            )
            PlayChip(Str["yes"], true) {
                vm.clearData()
                confirmClear = false
                vm.say(Str["clear_done"])
            }
            Spacer(Modifier.width(8.dp))
            PlayChip(Str["no"], false) { confirmClear = false }
        }
    }
}

private fun updateStatusText(state: UpdateState): String = when (state.status) {
    "checking" -> Str["update_checking"]
    "available" -> if (state.versionName.isBlank()) Str["update_new"] else "${Str["update_new"]} ${state.versionName}"
    "up_to_date" -> Str["update_latest"]
    "busy" -> Str["update_busy"]
    "timeout" -> Str["update_timeout"]
    "failed" -> Str["update_failed"]
    "download_delta" -> Str["update_downloading_delta"]
    "download_full" -> Str["update_downloading_full"]
    "delta_fallback" -> Str["update_delta_fallback"]
    "installing" -> Str["update_installing"]
    "install_permission" -> Str["update_permission"]
    "confirm_install" -> Str["update_confirm_install"]
    "install_started" -> Str["update_done"]
    "install_cancelled" -> Str["update_cancelled"]
    "install_failed" -> Str["update_install_failed"]
    else -> ""
}

private fun formatUpdateSize(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val mb = bytes / (1024.0 * 1024.0)
    return Str.localizeDigits(String.format(java.util.Locale.US, "%.1f MB", mb))
}

private fun updateSizeLine(state: UpdateState): String {
    if (state.downloadSize <= 0L) return ""
    val dl = formatUpdateSize(state.downloadSize)
    return if (state.mode == "delta" && state.fullSize > 0L) {
        "${Str["update_size_label"]}: $dl (${Str["update_full_label"]}: ${formatUpdateSize(state.fullSize)})"
    } else {
        "${Str["update_size_label"]}: $dl"
    }
}

@Composable
private fun SettingsCore(vm: AppViewModel) {
    val coreState by vm.core.collectAsStateWithLifecycle()

    SectionHeader(Str["core_update"])
    Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        PlayChip(Str["core_update_all"], false) { vm.checkCoreUpdates() }
    }
    listOf("vless", "vmess", "trojan", "shadowsocks").forEach { p ->
        val st = coreState[p]
        SettingsRow(
            coreIcon(p),
            p.uppercase(),
            if (st == null) {
                Str["core_not_checked"]
            } else {
                Str[st.statusKey] + (if (st.version > 0) " v${st.version}" else "")
            },
        ) { vm.updateCore(p) }
    }
}

@Composable
private fun SettingsAbout() {
    SectionHeader(Str["about"])
    SettingsRow(AppIcons.Cloud, Str["version"], "${io.repower.vpn.AppViewModel.APP_VERSION} (Compose)")
}

/** Every core-update row gets its own icon. */
private fun coreIcon(p: String): ImageVector = when (p) {
    "vless" -> AppIcons.CoreVless
    "vmess" -> AppIcons.CoreVmess
    "trojan" -> AppIcons.CoreTrojan
    else -> AppIcons.CoreShadowsocks
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        title,
        fontSize = 14.sp,
        fontWeight = FontWeight.SemiBold,
        // same colour as the other titles of the screen - the blue was only readable
        // in the light theme
        color = PlayText,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 6.dp),
    )
}

@Composable
fun SettingsRow(
    icon: ImageVector,
    title: String,
    subtitle: String?,
    onClick: (() -> Unit)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) {
                    Modifier.clickable(role = Role.Button) { onClick() }
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(PlayBlueSoft),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = PlayBlue,
                modifier = Modifier.size(20.dp),
            )
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, color = PlayText)
            if (subtitle != null) {
                Spacer(Modifier.height(2.dp))
                Text(subtitle, fontSize = 12.sp, color = PlayTextSub)
            }
        }
        if (onClick != null) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = PlayTextSub,
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

