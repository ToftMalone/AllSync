package com.allsync.ui.screens.config

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.allsync.BuildConfig
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.MobileDataUse
import com.allsync.data.ThemeMode
import com.allsync.nav.Navigator
import com.allsync.ui.components.GroupedList
import com.allsync.ui.components.GroupedRow
import com.allsync.ui.components.GroupedRowIcon
import com.allsync.ui.components.GroupedSwitchRow
import com.allsync.ui.components.LocalToaster
import com.allsync.ui.components.PageHeader
import com.allsync.ui.components.RowChevron
import com.allsync.ui.components.RowValue
import com.allsync.ui.components.ShapedIcon
import com.allsync.ui.pages.PageColumn
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf

private enum class SettingsDialog { Theme, MobileData, About }

/**
 * Réglages (maquette `Reglages.dc.html`) : Retour → Accueil. Thème (dialogue Système / Clair / Sombre) et couleurs
 * dynamiques s'appliquent tout de suite (SPEC 10.A Q19) ; arrière-plan et notifications sont gardés dans DataStore ;
 * l'optimisation de batterie lit l'état réel du système et ouvre son réglage ; données mobiles par dialogue (Jamais /
 * Fichiers de moins de 10 Mo / Toujours). La carte « À propos » ouvre les mentions légales (SPEC 10.A Q20).
 */
@Composable
fun ReglagesScreen(vm: MainViewModel, nav: Navigator) {
    val s = AllSyncTheme.settings
    val context = LocalContext.current
    val toaster = LocalToaster.current
    var dialog by rememberSaveable { mutableStateOf<SettingsDialog?>(null) }
    var batteryIgnored by remember { mutableStateOf(isIgnoringBattery(context)) }
    // Le réglage se fait hors de l'app : on relit l'état au retour.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { batteryIgnored = isIgnoringBattery(context) }

    val themeLabels = listOf(
        ThemeMode.System to stringResource(R.string.cfg_settings_theme_system),
        ThemeMode.Light to stringResource(R.string.cfg_settings_theme_light),
        ThemeMode.Dark to stringResource(R.string.cfg_settings_theme_dark),
    )
    val mobileLabels = listOf(
        MobileDataUse.Never to stringResource(R.string.cfg_settings_mobile_never),
        MobileDataUse.SmallFiles to stringResource(R.string.cfg_settings_mobile_small),
        MobileDataUse.Always to stringResource(R.string.cfg_settings_mobile_always),
    )
    val mobileShort = when (s.mobileData) {
        MobileDataUse.Never -> stringResource(R.string.cfg_settings_mobile_never)
        MobileDataUse.SmallFiles -> stringResource(R.string.cfg_settings_mobile_small_short)
        MobileDataUse.Always -> stringResource(R.string.cfg_settings_mobile_always)
    }
    val checkSoon = stringResource(R.string.cfg_settings_check_soon)

    PageColumn {
        PageHeader.Detail(stringResource(R.string.cfg_settings_title), onBack = { nav.back() })

        Section(stringResource(R.string.cfg_settings_appearance))
        GroupedList(Modifier.padding(top = 8.dp)) {
            GroupedRow(
                0, 2, stringResource(R.string.cfg_settings_theme), height = ROW,
                leading = { GroupedRowIcon(Sym.Contrast) },
                trailing = {
                    RowValue(themeLabels.first { it.first == s.theme }.second)
                    RowChevron()
                },
                onClick = { dialog = SettingsDialog.Theme },
            )
            GroupedSwitchRow(
                1, 2, Sym.Palette, stringResource(R.string.cfg_settings_dynamic), checked = s.dynamicColor,
                onCheckedChange = { v -> vm.updateSettings { setDynamicColor(v) } },
                subtitle = stringResource(R.string.cfg_settings_dynamic_sub), height = ROW,
            )
        }

        Section(stringResource(R.string.cfg_settings_sync))
        GroupedList(Modifier.padding(top = 8.dp)) {
            GroupedSwitchRow(
                0, 3, Sym.Sync, stringResource(R.string.cfg_settings_background), checked = s.backgroundSync,
                onCheckedChange = { v -> vm.updateSettings { setBackgroundSync(v) } },
                subtitle = stringResource(R.string.cfg_settings_background_sub), height = ROW,
            )
            GroupedRow(
                1, 3, stringResource(R.string.cfg_settings_battery), height = ROW,
                subtitle = stringResource(if (batteryIgnored) R.string.cfg_settings_battery_off else R.string.cfg_settings_battery_on),
                subtitleColor = if (batteryIgnored) AllSyncTheme.storage.good else cs.onSurfaceVariant,
                leading = { GroupedRowIcon(Sym.BatteryCharging) },
                trailing = { RowChevron() },
                onClick = { openBatterySettings(context, batteryIgnored) },
            )
            GroupedRow(
                2, 3, stringResource(R.string.cfg_settings_mobile), height = ROW,
                leading = { GroupedRowIcon(Sym.SignalCellular) },
                trailing = {
                    RowValue(mobileShort)
                    RowChevron()
                },
                onClick = { dialog = SettingsDialog.MobileData },
            )
        }

        Section(stringResource(R.string.cfg_settings_notifications))
        GroupedList(Modifier.padding(top = 8.dp)) {
            GroupedSwitchRow(
                0, 1, Sym.Notifications, stringResource(R.string.cfg_settings_notify), checked = s.notifyIssues,
                onCheckedChange = { v -> vm.updateSettings { setNotifyIssues(v) } },
                subtitle = stringResource(R.string.cfg_settings_notify_sub), height = ROW,
            )
        }

        Section(stringResource(R.string.cfg_settings_about))
        AboutCard(
            onOpen = { dialog = SettingsDialog.About },
            onCheck = { toaster.show(checkSoon) },
            modifier = Modifier.padding(top = 8.dp),
        )
    }

    when (dialog) {
        SettingsDialog.Theme -> ChoiceDialog(
            stringResource(R.string.cfg_settings_theme), themeLabels, s.theme,
            onSelect = { v -> dialog = null; vm.updateSettings { setTheme(v) } },
            onDismiss = { dialog = null },
        )
        SettingsDialog.MobileData -> ChoiceDialog(
            stringResource(R.string.cfg_settings_mobile), mobileLabels, s.mobileData,
            onSelect = { v -> dialog = null; vm.updateSettings { setMobileData(v) } },
            onDismiss = { dialog = null },
        )
        SettingsDialog.About -> {
            val uri = LocalUriHandler.current
            val source = stringResource(R.string.cfg_settings_source_url)
            InfoDialog(
                title = stringResource(R.string.cfg_settings_about_title, BuildConfig.VERSION_NAME),
                text = stringResource(R.string.cfg_settings_about_text),
                onDismiss = { dialog = null },
                secondary = stringResource(R.string.cfg_settings_source) to { runCatching { uri.openUri(source) } },
            )
        }
        null -> Unit
    }
}

/** Hauteur des lignes de Réglages (maquette : 56). */
private val ROW = 56.dp

/** Titre de section : 13/20/600 `primary`, 16 dp au-dessus, 4 dp de retrait. */
@Composable
private fun Section(title: String) = ConfigSectionTitle(title, cs.primary, top = 16.dp, start = 4.dp)

/**
 * Carte « À propos » : rayon 28, `primaryContainer`, padding 12 / 12 / 12 / 16, écart 14 ; logo (carré 36 rayon 12
 * tourné de 18°, qui tourne lentement, SPEC 10.A Q5), version, et bouton blanc « Vérifier » 40 dp. Toucher la carte
 * ouvre les mentions légales.
 */
@Composable
private fun AboutCard(onOpen: () -> Unit, onCheck: () -> Unit, modifier: Modifier) {
    val haptics = AllSyncTheme.haptics
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(28.dp))
            .background(cs.primaryContainer)
            .clickable(role = Role.Button, onClick = onOpen)
            .padding(start = 16.dp, top = 12.dp, end = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
            ShapedIcon(
                Sym.Sync, RoundedCornerShape(12.dp), 36.dp, cs.primary, cs.onPrimary, 20.dp,
                angle = 18f, spinMs = 30_000,
            )
        }
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(R.string.cfg_settings_version, BuildConfig.VERSION_NAME),
                style = rf(14, 20, 600), color = cs.onPrimaryContainer, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                stringResource(R.string.cfg_settings_up_to_date),
                style = rf(12, 16), color = cs.onPrimaryContainer, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            Modifier
                .height(40.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(cs.surfaceContainerLowest)
                .clickable(role = Role.Button) { haptics.tick(); onCheck() }
                .padding(horizontal = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(stringResource(R.string.cfg_settings_check), style = rf(13, 18, 600), color = cs.onPrimaryContainer)
        }
    }
}

private fun isIgnoringBattery(context: Context): Boolean =
    context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true

/**
 * Optimisation encore active : la demande système pour AllSync ; déjà désactivée : la liste des apps (pour la
 * réactiver). Repli sur la fiche de l'app si l'écran n'existe pas.
 */
// Distribution GitHub seulement : la demande directe d'exemption est permise (brief).
@SuppressLint("BatteryLife")
private fun openBatterySettings(context: Context, ignored: Boolean) {
    val intent = if (ignored) Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    else Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${context.packageName}".toUri())
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()),
        )
    }
}
