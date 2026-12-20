// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.screens.onboarding

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.ui.components.BottomActions
import com.allsync.ui.components.PillButton
import com.allsync.ui.components.StepHeader
import com.allsync.ui.components.Symbol
import com.allsync.ui.components.pop
import com.allsync.ui.components.rise
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Motion
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf

/** Les autorisations demandées au premier lancement (brief + SPEC 10.A, Q10). */
private enum class Perm(val icon: String, val title: Int, val subtitle: Int) {
    /** `MANAGE_EXTERNAL_STORAGE` : la seule obligatoire, elle seule bloque « Continuer ». */
    Files(Sym.Folder, R.string.onb_perm_files, R.string.onb_perm_files_sub),

    /** `POST_NOTIFICATIONS`. */
    Notifications(Sym.Notifications, R.string.onb_perm_notifications, R.string.onb_perm_notifications_sub),

    /** Exemption d'optimisation de batterie (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`). */
    Background(Sym.BatteryCharging, R.string.onb_perm_background, R.string.onb_perm_background_sub),

    /** `ACCESS_LOCAL_NETWORK`, à partir d'Android 17 seulement (Q10 c). */
    LocalNetwork(Sym.Lan, R.string.onb_perm_local_network, R.string.onb_perm_local_network_sub),

    /** `ACCESS_FINE_LOCATION`, demandée plus tard, à l'activation de l'option qui en a besoin (Q10 d). */
    WifiName(Sym.Wifi, R.string.onb_perm_wifi, R.string.onb_perm_wifi_sub),
}

/** Ce que montre une carte : accordée, à demander, refusée (→ Réglages), ou remise à plus tard (Nom du Wi-Fi). */
private enum class PermState { Granted, Ask, Denied, Later }

/** `ACCESS_LOCAL_NETWORK` n'existe qu'à partir d'Android 17 (API 37). */
private const val LOCAL_NETWORK_SDK = 37

/**
 * Autorisations (maquette `Permissions.dc.html`) : de vraies demandes système (SPEC 10.A, Q10 a). « Continuer » →
 * Premier stockage, bloqué tant que l'accès aux fichiers n'est pas accordé (Q10 b). Une demande refusée fait place à un
 * bouton « Réglages » qui ouvre la page système concernée (Q10 e). Les états sont relus à chaque retour dans l'app.
 */
@Composable
fun PermissionsScreen(vm: MainViewModel, flow: OnboardingFlow) {
    val context = LocalContext.current
    val haptics = AllSyncTheme.haptics
    var refresh by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh++ }

    // Les autorisations déjà demandées depuis cet écran : non accordées, elles sont « refusées ».
    val asked = rememberSaveable(
        saver = listSaver<SnapshotStateList<String>, String>({ it.toList() }, { it.toMutableStateList() }),
    ) { mutableStateListOf() }
    var wifiLater by rememberSaveable { mutableStateOf(false) }

    val perms = remember {
        Perm.entries.filter { it != Perm.LocalNetwork || Build.VERSION.SDK_INT >= LOCAL_NETWORK_SDK }
    }
    val granted = remember(refresh) { perms.associateWith { it.isGranted(context) } }
    fun state(p: Perm): PermState = when {
        granted[p] == true -> PermState.Granted
        p == Perm.WifiName -> if (wifiLater) PermState.Later else PermState.Ask
        p.name in asked -> PermState.Denied
        else -> PermState.Ask
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh++ }
    val screen = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { refresh++ }

    fun request(p: Perm) {
        haptics.confirm()
        if (p.name !in asked) asked += p.name
        when (p) {
            Perm.Files -> screen.open(allFilesIntent(context), context)
            Perm.Notifications ->
                if (Build.VERSION.SDK_INT >= 33 && !context.has(Manifest.permission.POST_NOTIFICATIONS)) {
                    permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    // Autorisation déjà là (ou Android 12) mais notifications coupées : seule la page système peut les rallumer.
                    screen.open(notificationSettingsIntent(context), context)
                }
            Perm.Background -> screen.open(batteryRequestIntent(context), context)
            Perm.LocalNetwork ->
                if (Build.VERSION.SDK_INT >= LOCAL_NETWORK_SDK) permission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
            Perm.WifiName -> Unit
        }
    }

    fun openSettings(p: Perm) {
        haptics.confirm()
        val intent = when (p) {
            Perm.Files -> allFilesIntent(context)
            Perm.Notifications -> notificationSettingsIntent(context)
            Perm.Background -> Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            Perm.LocalNetwork, Perm.WifiName -> appDetailsIntent(context)
        }
        screen.open(intent, context)
    }

    val filesGranted = granted[Perm.Files] == true
    Box(Modifier.fillMaxSize()) {
        OnboardingColumn {
            StepHeader.Onboarding(step = 1, onBack = flow::back)
            StepTitle(stringResource(R.string.onb_perm_title), stringResource(R.string.onb_perm_body))
            Column(Modifier.padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                perms.forEachIndexed { i, p ->
                    PermCard(
                        perm = p,
                        state = state(p),
                        onAllow = { request(p) },
                        onSettings = { openSettings(p) },
                        onLater = {
                            haptics.tick()
                            wifiLater = true
                        },
                        modifier = Modifier.rise(i, 60),
                    )
                }
            }
        }
        BottomActions(Modifier.align(Alignment.BottomCenter)) {
            PillButton(
                stringResource(R.string.onb_continue), onClick = flow::next, modifier = Modifier.weight(1f),
                icon = Sym.ArrowForward, iconAfter = true, cta = true, enabled = filesGranted,
            )
        }
    }
}

/**
 * Une carte d'autorisation : rayon 28, padding 14 14 14 16, écart 14. À demander : fond `surfaceContainer`, pastille
 * ronde 44 `primaryContainer`. Accordée : toute la carte passe au vert (rôles du NAS) et la pastille devient un carré
 * arrondi (rayon 14) tourné de −8° ; couleurs en 250 ms emphasized (ART), forme au ressort standard, coche en `pop`.
 */
@Composable
private fun PermCard(
    perm: Perm,
    state: PermState,
    onAllow: () -> Unit,
    onSettings: () -> Unit,
    onLater: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val good = AllSyncTheme.storage.smb
    val ok = state == PermState.Granted
    val spec = tween<Color>(250, easing = Motion.Emphasized)
    val bg by animateColorAsState(if (ok) good.container else cs.surfaceContainer, spec, label = "permBg")
    val fg by animateColorAsState(if (ok) good.onContainer else cs.onSurface, spec, label = "permFg")
    val sub by animateColorAsState(if (ok) good.onContainer else cs.onSurfaceVariant, spec, label = "permSub")
    val boxBg by animateColorAsState(if (ok) good.accent else cs.primaryContainer, spec, label = "permBox")
    val boxFg by animateColorAsState(if (ok) good.onAccent else cs.onPrimaryContainer, spec, label = "permIcon")
    val corner by animateDpAsState(if (ok) 14.dp else 22.dp, Motion.standard(), label = "permCorner")
    val angle by animateFloatAsState(if (ok) -8f else 0f, Motion.standard(), label = "permAngle")

    CompositionLocalProvider(LocalContentColor provides fg) {
        Row(
            modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
                .background(bg)
                .padding(start = 16.dp, end = 14.dp, top = 14.dp, bottom = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                Box(
                    Modifier
                        .matchParentSize()
                        .graphicsLayer { rotationZ = angle }
                        .clip(RoundedCornerShape(corner))
                        .background(boxBg),
                )
                Symbol(perm.icon, size = 24.dp, filled = true, tint = boxFg, description = null)
            }
            Column(Modifier.weight(1f)) {
                Text(stringResource(perm.title), style = rf(15, 20, 600), color = fg)
                Text(
                    stringResource(perm.subtitle), Modifier.padding(top = 2.dp),
                    style = rf(12, 16), color = sub,
                )
            }
            when (state) {
                PermState.Granted -> GrantedChip(good.accent)
                PermState.Ask ->
                    if (perm == Perm.WifiName) OutlinedSmallButton(stringResource(R.string.onb_perm_later), onLater)
                    else FilledSmallButton(stringResource(R.string.onb_perm_allow), onAllow)
                PermState.Denied -> FilledSmallButton(stringResource(R.string.onb_perm_settings), onSettings)
                PermState.Later -> OutlinedSmallButton(stringResource(R.string.onb_perm_later), onLater, enabled = false)
            }
        }
    }
}

/** « Accordé » : 36 dp, rayon 18, blanc, padding 0 12 0 8, coche 18 verte à 4 dp, 13/600 couleur de la carte. */
@Composable
private fun GrantedChip(check: Color) {
    Row(
        Modifier
            .height(36.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(cs.surfaceContainerLowest)
            .padding(start = 8.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(Modifier.pop(key = true)) { Symbol(Sym.Check, size = 18.dp, tint = check, description = null) }
        Text(stringResource(R.string.onb_perm_granted), style = rf(13, 18, 600), color = LocalContentColor.current)
    }
}

/** « Autoriser » / « Réglages » : 40 dp, rayon 20, padding 0 16, `primary`, 13/600 `onPrimary`. */
@Composable
private fun FilledSmallButton(text: String, onClick: () -> Unit) {
    Box(
        Modifier
            .height(40.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(cs.primary)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, style = rf(13, 18, 600), color = cs.onPrimary, maxLines = 1) }
}

/** « Plus tard » : 40 dp, rayon 20, padding 0 14, bord 1 dp `outline`, 13/600 `onSurface`. */
@Composable
private fun OutlinedSmallButton(text: String, onClick: () -> Unit, enabled: Boolean = true) {
    val shape = RoundedCornerShape(20.dp)
    val border by animateColorAsState(
        if (enabled) cs.outline else cs.onSurface.copy(alpha = 0.12f), tween(200, easing = Motion.Emphasized), label = "laterBorder",
    )
    val fg by animateColorAsState(
        if (enabled) cs.onSurface else cs.onSurface.copy(alpha = 0.38f), tween(200, easing = Motion.Emphasized), label = "laterFg",
    )
    Box(
        Modifier
            .height(40.dp)
            .clip(shape)
            .border(1.dp, border, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, style = rf(13, 18, 600), color = fg, maxLines = 1) }
}

// ———————————————————————————————————————— Système ————————————————————————————————————————

private fun Context.has(permission: String) =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

private fun Perm.isGranted(context: Context): Boolean = when (this) {
    Perm.Files -> Environment.isExternalStorageManager()
    // Sur Android 13+, des notifications actives supposent l'autorisation accordée.
    Perm.Notifications -> NotificationManagerCompat.from(context).areNotificationsEnabled()
    Perm.Background -> context.getSystemService(PowerManager::class.java)
        ?.isIgnoringBatteryOptimizations(context.packageName) == true
    Perm.LocalNetwork -> Build.VERSION.SDK_INT < LOCAL_NETWORK_SDK || context.has(Manifest.permission.ACCESS_LOCAL_NETWORK)
    Perm.WifiName -> context.has(Manifest.permission.ACCESS_FINE_LOCATION)
}

private fun packageUri(context: Context): Uri = Uri.fromParts("package", context.packageName, null)

private fun allFilesIntent(context: Context) =
    Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, packageUri(context))

private fun notificationSettingsIntent(context: Context) =
    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)

// Distribution GitHub seulement : la demande directe d'exemption est permise (brief).
@SuppressLint("BatteryLife")
private fun batteryRequestIntent(context: Context) =
    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri(context))

private fun appDetailsIntent(context: Context) =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri(context))

/** Ouvre [intent] ; si l'appareil n'a pas cette page, la fiche de l'app dans les réglages. */
private fun ManagedActivityResultLauncher<Intent, ActivityResult>.open(intent: Intent, context: Context) {
    try {
        launch(intent)
    } catch (_: ActivityNotFoundException) {
        runCatching { launch(appDetailsIntent(context)) }
    }
}
