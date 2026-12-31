package sk.tvhclient.android

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.background
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.filled.Info
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import sk.tvhclient.shared.Tvh
import sk.tvhclient.shared.api.ConnectionResult
import sk.tvhclient.shared.model.TvhServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

// Settings screens (extracted from MainActivity.kt for readability).

@Composable
internal fun SettingsCategory(
    label: String,
    focusRequester: androidx.compose.ui.focus.FocusRequester? = null,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    subtitle: String? = null,
    badge: String? = null,
    chipBgL: Long = 0xFFE0F2EF, chipFgL: Long = 0xFF0F8A63,
    chipBgD: Long = 0xFF0F2E22, chipFgD: Long = 0xFF7FE3BF,
    onClick: () -> Unit
) {
    if (isModernUi() && icon != null) {
        // Modern mode: a card with a coloured icon chip, a subtitle and a badge
        val cs = MaterialTheme.colorScheme
        val light = isLightTheme()
        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 5.dp)
                .clip(androidx.compose.foundation.shape.RoundedCornerShape(18.dp))
                .background(if (light) cs.surfaceContainerLowest else cs.surfaceContainer)
                .border(1.dp, cs.outlineVariant, androidx.compose.foundation.shape.RoundedCornerShape(18.dp))
                .dpadFocusable(androidx.compose.foundation.shape.RoundedCornerShape(18.dp))
                .then(
                    if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier
                )
                .clickable { onClick() }
                .padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(46.dp)
                    .clip(androidx.compose.foundation.shape.RoundedCornerShape(13.dp))
                    .background(Color(if (light) chipBgL else chipBgD)),
                contentAlignment = Alignment.Center
            ) {
                androidx.compose.material3.Icon(
                    icon, contentDescription = null,
                    tint = Color(if (light) chipFgL else chipFgD),
                    modifier = Modifier.size(24.dp)
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    label,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = cs.onSurface,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                if (subtitle != null) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (badge != null) {
                Spacer(Modifier.width(8.dp))
                Box(
                    Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(13.dp))
                        .background(if (light) cs.surfaceContainer else cs.surfaceContainerHigh)
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        badge,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = cs.onSurfaceVariant, maxLines = 1
                    )
                }
            }
            Text(
                "  \u203A",
                style = MaterialTheme.typography.titleMedium,
                color = cs.onSurfaceVariant.copy(alpha = 0.6f)
            )
        }
        return
    }
    Box(
        Modifier
            .fillMaxWidth()
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
            .dpadFocusable()
            .then(
                if (focusRequester != null)
                    Modifier.focusRequester(focusRequester)
                else Modifier
            )
            .clickable { onClick() }
            .padding(vertical = 16.dp, horizontal = 8.dp)
    ) {
        Text(label, style = MaterialTheme.typography.titleMedium)
    }
}

/**
 * A modern-mode settings group: a teal small-caps heading + a card
 * in which the rows are separated by a subtle line (used by M318 in subcategories).
 * In classic it renders just the content without a frame (fallback for shared use).
 */
@Composable
internal fun SettingsGroup(
    title: String? = null,
    classicTitle: Boolean = false,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit
) {
    if (!isModernUi()) {
        // Classic: no frame; a heading only where it originally was (classicTitle);
        // a 16dp gap after the group keeps the original rhythm of the list
        if (classicTitle && title != null) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(8.dp))
        }
        Column(content = content)
        Spacer(Modifier.height(16.dp))
        return
    }
    val cs = MaterialTheme.colorScheme
    val light = isLightTheme()
    if (title != null) {
        Text(
            title.uppercase(),
            Modifier.padding(start = 4.dp, top = 14.dp, bottom = 6.dp),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.2.sp,
            color = cs.primary
        )
    }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(bottom = 10.dp)
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(18.dp))
            .background(if (light) cs.surfaceContainerLowest else cs.surfaceContainer)
            .border(1.dp, cs.outlineVariant, androidx.compose.foundation.shape.RoundedCornerShape(18.dp))
            // M336: smooth change of the card height (e.g. when a switch reveals a note)
            .animateContentSize(animationSpec = androidx.compose.animation.core.tween(180))
            .padding(horizontal = 14.dp, vertical = 6.dp),
        content = content
    )
}

/** Row separation in SettingsGroup: a subtle line in modern mode, the original 16dp gap in classic. */
@Composable
internal fun SettingsGroupDivider() {
    if (!isModernUi()) {
        Spacer(Modifier.height(16.dp))
        return
    }
    Box(
        Modifier.fillMaxWidth().height(1.dp)
            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
    )
}

/**
 * A row with a switch: in modern mode the name (+ an optional description) on the left and a Switch
 * on the right; in classic the original layout of Switch + text (and the description underneath).
 */
@Composable
internal fun SettingsSwitchRow(
    label: String,
    note: String? = null,
    checked: Boolean,
    onChange: (Boolean) -> Unit
) {
    // M367: the only focusable/clickable element is the WHOLE row (dpad frame + OK
    // toggles, touch anywhere on the row). The inner Switch is display-only
    // (onCheckedChange = null -> not focusable), otherwise on TV it would steal D-pad
    // focus and the outer frame would never appear.
    if (isModernUi()) {
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .dpadFocusable()
                .clickable { onChange(!checked) }
        ) {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 8.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        label,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (note != null) {
                        Text(
                            note,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Spacer(Modifier.width(10.dp))
                Switch(checked = checked, onCheckedChange = null)
            }
        }
        return
    }
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .dpadFocusable()
            .clickable { onChange(!checked) }
    ) {
        Column(Modifier.padding(vertical = 4.dp, horizontal = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = checked, onCheckedChange = null)
                Spacer(Modifier.width(8.dp))
                Text(label)
            }
            if (note != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

// --- General: language + autostart ---
@Composable
internal fun AppearanceSettings(ctx: android.content.Context) {
    SettingsGroup(null) {
    // Interface mode: classic / modern
    var uiMode by remember { mutableStateOf(UiModePref.get(ctx)) }
    val uiModeLabel: @Composable (String) -> String = { v ->
        when (v) {
            UiModePref.MODERN -> stringResource(R.string.ui_mode_modern)
            else -> stringResource(R.string.ui_mode_classic)
        }
    }
    DropdownField(
        label = stringResource(R.string.ui_mode_title),
        value = uiMode,
        options = UiModePref.options,
        optionLabel = uiModeLabel,
        onSelect = { v ->
            uiMode = v
            UiModePref.set(ctx, v)
            TabController.settingsDirty.value = true
        }
    )
    SettingsGroupDivider()

    // Clock format: automatic (system) / 24 hour / 12 hour (M423)
    var clock by remember { mutableStateOf(ClockPref.get(ctx)) }
    val clockLabel: @Composable (String) -> String = { v ->
        when (v) {
            ClockPref.H24 -> stringResource(R.string.clock_24)
            ClockPref.H12 -> stringResource(R.string.clock_12)
            else -> stringResource(R.string.clock_auto)
        }
    }
    DropdownField(
        label = stringResource(R.string.clock_title),
        value = clock,
        options = ClockPref.options,
        optionLabel = clockLabel,
        onSelect = { v ->
            clock = v
            ClockPref.set(ctx, v)
            TabController.settingsDirty.value = true
        }
    )
    SettingsGroupDivider()

    // M430-fix: overlay when switching channels (CH+/CH-); off (default)
    // = a compact zapping bar with the picon, number, programme and progress.
    // M434-fix: TV/leanback only — a phone has no CH+/CH- buttons, the preference would
    // control nothing there.
    if (ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)) {
        var zapOv by remember { mutableStateOf(ZapOverlayPref.get(ctx)) }
        SettingsSwitchRow(
            label = stringResource(R.string.zap_overlay_title),
            note = stringResource(R.string.zap_overlay_note),
            checked = zapOv,
            onChange = { on ->
                zapOv = on
                ZapOverlayPref.set(ctx, on)
                TabController.settingsDirty.value = true
            }
        )
        SettingsGroupDivider()
    }

    // App theme: automatic (system) / light / dark
    var theme by remember { mutableStateOf(ThemePref.get(ctx)) }
    val themeLabel: @Composable (String) -> String = { v ->
        when (v) {
            ThemePref.LIGHT -> stringResource(R.string.theme_light)
            ThemePref.DARK -> stringResource(R.string.theme_dark)
            else -> stringResource(R.string.theme_auto)
        }
    }
    DropdownField(
        label = stringResource(R.string.theme_title),
        value = theme,
        options = ThemePref.options,
        optionLabel = themeLabel,
        onSelect = { v ->
            theme = v
            ThemePref.set(ctx, v)
            TabController.settingsDirty.value = true
        }
    )
    SettingsGroupDivider()

    // Player theme (separate from the app theme)
    var playerTheme by remember { mutableStateOf(PlayerThemePref.get(ctx)) }
    val playerThemeLabel: @Composable (String) -> String = { v ->
        when (v) {
            PlayerThemePref.LIGHT -> stringResource(R.string.theme_light)
            PlayerThemePref.DARK -> stringResource(R.string.theme_dark)
            else -> stringResource(R.string.player_theme_follow_app)   // M717
        }
    }
    DropdownField(
        label = stringResource(R.string.player_theme_title),
        value = playerTheme,
        options = PlayerThemePref.options,
        optionLabel = playerThemeLabel,
        onSelect = { v ->
            playerTheme = v
            PlayerThemePref.set(ctx, v)
            TabController.settingsDirty.value = true
        }
    )
    // M875: the clock in the corner of the picture while watching
    SettingsGroupDivider()
    run {
        var clock by remember { mutableStateOf(PlayerClockPref.get(ctx)) }
        SettingsSwitchRow(
            label = stringResource(R.string.player_clock_title),
            note = stringResource(R.string.player_clock_note),
            checked = clock,
            onChange = { on ->
                clock = on
                PlayerClockPref.set(ctx, on)
            }
        )
    }

    // Solid backdrop for the player info bar — TV only, in modern mode
    // (there is no such overlay on a phone, so it is not shown there). Off by default.
    val isTvDevice = ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
    if (isModernUi() && isTvDevice) {
        SettingsGroupDivider()
        var overlaySolid by remember { mutableStateOf(ModernOverlayPref.isSolidBg(ctx)) }
        SettingsSwitchRow(
            label = stringResource(R.string.overlay_solid_bg),
            note = stringResource(R.string.overlay_solid_bg_desc),
            checked = overlaySolid,
            onChange = { on ->
                overlaySolid = on
                ModernOverlayPref.setSolidBg(ctx, on)
                TabController.settingsDirty.value = true
            }
        )
    }

    SettingsGroupDivider()
    // Picon (channel logo) background — Default / Transparent / colour swatches.
    // Controllable by D-pad (TV) and by touch (phone), applies everywhere via piconBackground().
    val light = isLightTheme()
    val piconSel = PiconBgPref.stateOf(ctx).value
    Text(
        stringResource(R.string.picon_bg_title),
        style = MaterialTheme.typography.bodyLarge,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface
    )
    Text(
        stringResource(R.string.picon_bg_desc),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(top = 10.dp)
    ) {
        PiconBgPref.options.forEach { v ->
            val selected = piconSel == v
            val fill = when (v) {
                PiconBgPref.DEFAULT -> if (light) Color(0xFFA2A8B4) else Color(0xFF353B47)
                PiconBgPref.TRANSPARENT -> Color.Transparent
                else -> runCatching { Color(android.graphics.Color.parseColor(v)) }.getOrDefault(Color.Gray)
            }
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(end = 12.dp)
            ) {
                Box(
                    Modifier
                        .size(64.dp, 46.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(fill)
                        .border(
                            if (selected) 3.dp else 1.dp,
                            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                            RoundedCornerShape(10.dp)
                        )
                        .dpadFocusable(RoundedCornerShape(10.dp))
                        .clickable {
                            PiconBgPref.set(ctx, v)
                            TabController.settingsDirty.value = true
                        }
                )
                if (v == PiconBgPref.DEFAULT || v == PiconBgPref.TRANSPARENT) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        stringResource(
                            if (v == PiconBgPref.DEFAULT) R.string.picon_bg_default
                            else R.string.picon_bg_transparent
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
    }
    // M605: the TV channels tile opens the list first (TV only)
    if (ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)) {
        SettingsGroup(stringResource(R.string.tile_list_group), classicTitle = true) {
            // M723 (issue #14): three-way — play / play + list over it / the list screen only
            var tileMode by remember { mutableStateOf(TileListPref.mode(ctx)) }
            val tileLabel: @Composable (String) -> String = { v ->
                when (v) {
                    TileListPref.LIST -> stringResource(R.string.tile_mode_list)
                    TileListPref.ONLY -> stringResource(R.string.tile_mode_only)
                    else -> stringResource(R.string.tile_mode_play)
                }
            }
            DropdownField(
                label = stringResource(R.string.tile_mode_title),
                value = tileMode,
                options = TileListPref.options,
                optionLabel = tileLabel,
                onSelect = { v -> tileMode = v; TileListPref.set(ctx, v) }
            )
            Text(
                stringResource(R.string.tile_mode_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.dpadReadable().padding(horizontal = 8.dp, vertical = 4.dp)
            )
            // M822: background refresh of the favourites row on the Android TV home screen —
            // off by default, see TvHomeRefreshPref (only where the row exists)
            if (TvHomeChannel.supported(ctx)) {
                SettingsGroupDivider()
                var bgRefresh by remember { mutableStateOf(TvHomeRefreshPref.get(ctx)) }
                SettingsSwitchRow(
                    label = stringResource(R.string.tv_home_refresh_title),
                    note = stringResource(R.string.tv_home_refresh_note),
                    checked = bgRefresh,
                    onChange = { v -> bgRefresh = v; TvHomeRefreshPref.set(ctx, v) }
                )
            }
        }
    }
    // M602: radio numbering from 1
    SettingsGroup(stringResource(R.string.tab_radio), classicTitle = true) {
        var fromOne by remember { mutableStateOf(RadioNumberingPref.get(ctx)) }
        SettingsSwitchRow(
            label = stringResource(R.string.radio_number_title),
            note = stringResource(R.string.radio_number_note),
            checked = fromOne,
            onChange = { v -> fromOne = v; RadioNumberingPref.set(ctx, v) }
        )
    }
}

@Composable
internal fun GeneralSettings(ctx: android.content.Context) {
    SettingsGroup(stringResource(R.string.language)) {
    var lang by remember { mutableStateOf(LocaleHelper.getLang(ctx)) }
    DropdownField(
        label = stringResource(R.string.language),
        value = lang,
        options = listOf("", "in", "cs", "de", "en", "es", "fr", "hr", "it", "hu", "nl", "pl", "pt", "ro", "sk", "sl", "vi", "tr", "el", "bg", "ru", "sr", "uk", "ur", "ar", "fa", "hi", "bn", "th", "ko", "zh", "ja"),
        optionLabel = {
            when (it) {
                "sk" -> "Slovenčina"
                "cs" -> "Čeština"
                "en" -> "English"
                "de" -> "Deutsch"
                "es" -> "Español"
                "fr" -> "Français"
                "it" -> "Italiano"
                "hu" -> "Magyar"
                "nl" -> "Nederlands"
                "pl" -> "Polski"
                "pt" -> "Português"
                "ro" -> "Română"
                "ru" -> "Русский"
                "uk" -> "Українська"
                "zh" -> "中文"
                "hi" -> "हिन्दी"
                "ja" -> "日本語"
                "ko" -> "한국어"
                "tr" -> "Türkçe"
                "vi" -> "Tiếng Việt"
                "ar" -> "العربية"
                "in" -> "Bahasa Indonesia"
                "bn" -> "বাংলা"
                "el" -> "Ελληνικά"
                "fa" -> "فارسی"
                "sr" -> "Српски"
                "hr" -> "Hrvatski"
                "bg" -> "Български"
                "sl" -> "Slovenščina"
                "ur" -> "اردو"
                "th" -> "ไทย"
                else -> stringResource(R.string.lang_system)
            }
        },
        onSelect = {
            if (it != lang) {
                lang = it
                LocaleHelper.setLang(ctx, it)
                (ctx as? android.app.Activity)?.recreate()
            }
        }
    )
    }
    SettingsGroup("EPG") {

    // EPG: how many days back the app remembers (local cache) and how many forward it loads
    var epgBack by remember { mutableStateOf(EpgRangePref.daysBack(ctx)) }
    DropdownField(
        label = stringResource(R.string.epg_days_back_title),
        value = epgBack.toString(),
        options = EpgRangePref.dayOptions,
        optionLabel = { it },
        onSelect = { v ->
            val n = v.toIntOrNull() ?: epgBack
            epgBack = n
            EpgRangePref.setBack(ctx, n)
            TabController.settingsDirty.value = true
        }
    )
    SettingsGroupDivider()

    var epgFwd by remember { mutableStateOf(EpgRangePref.daysForward(ctx)) }
    DropdownField(
        label = stringResource(R.string.epg_days_forward_title),
        value = epgFwd.toString(),
        options = EpgRangePref.dayOptions,
        optionLabel = { it },
        onSelect = { v ->
            val n = v.toIntOrNull() ?: epgFwd
            epgFwd = n
            EpgRangePref.setForward(ctx, n)
            TabController.settingsDirty.value = true
        }
    )
    SettingsGroupDivider()

    // M828: "Search on ČSFD / IMDb" buttons in the detail of a programme and of a recording —
    // off by default, see ProgrammeSearchPref
    val searchLinks = ProgrammeSearchPref.stateOf(ctx)
    SettingsSwitchRow(
        label = stringResource(R.string.set_search_links_title),
        note = stringResource(R.string.set_search_links_note),
        checked = searchLinks.value,
        onChange = { v -> ProgrammeSearchPref.set(ctx, v) }
    )
    }
    // M702 (issue #18): the confirmation questions can be switched off
    SettingsGroup(stringResource(R.string.set_grp_confirm)) {
        val exitQ = ConfirmPref.exitAppState(ctx)
        SettingsSwitchRow(
            label = stringResource(R.string.confirm_exit_app),
            note = stringResource(R.string.confirm_exit_app_note),
            checked = exitQ.value,
            onChange = { v -> ConfirmPref.setExitApp(ctx, v) }
        )
        val stopQ = ConfirmPref.stopPlaybackState(ctx)
        SettingsSwitchRow(
            label = stringResource(R.string.confirm_stop_playback),
            note = stringResource(R.string.confirm_stop_playback_note),
            checked = stopQ.value,
            onChange = { v -> ConfirmPref.setStopPlayback(ctx, v) }
        )
    }

    fun requestOverlay() {
        if (!Settings.canDrawOverlays(ctx)) {
            val i = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + ctx.packageName)
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { ctx.startActivity(i) }.isFailure) {
                runCatching {
                    ctx.startActivity(
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
        }
    }
    // M434-fix2: Autostart on TV/leanback only — boot-into-app and waking
    // the box are TV things, a phone should not launch the app at start-up.
    if (ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK))
    SettingsGroup(stringResource(R.string.set_grp_autostart)) {
    var autostart by remember { mutableStateOf(AutostartPref.isEnabled(ctx)) }
    SettingsSwitchRow(
        label = stringResource(R.string.autostart_enable),
        checked = autostart,
        onChange = { on ->
            autostart = on; AutostartPref.setEnabled(ctx, on)
            TabController.settingsDirty.value = true
            if (on) requestOverlay()
        }
    )
    var autostartWake by remember { mutableStateOf(AutostartPref.isWakeEnabled(ctx)) }
    SettingsSwitchRow(
        label = stringResource(R.string.autostart_wake),
        checked = autostartWake,
        onChange = { on ->
            autostartWake = on; AutostartPref.setWakeEnabled(ctx, on)
            TabController.settingsDirty.value = true
            if (on) requestOverlay()
            // M716: keeps the app from being frozen in the background (Android 14+), only while on
            if (on) WakeKeeperService.ensure(ctx) else WakeKeeperService.stop(ctx)
        }
    )
    // M494: resume where the user left off (live channel / recording)
    var resumeLast by remember { mutableStateOf(ResumeLastPref.get(ctx)) }
    SettingsSwitchRow(
        label = stringResource(R.string.resume_last_enable),
        checked = resumeLast,
        onChange = { on -> resumeLast = on; ResumeLastPref.set(ctx, on) }
    )
    Text(
        stringResource(R.string.resume_last_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Text(
        stringResource(R.string.autostart_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    }
}

// --- M802: Archive — its own section (timers, the archive's options, downloads) ---
@Composable
internal fun ArchiveSettings(ctx: android.content.Context) {
    // M696: recording rules (timers) — off by default, see TimersPref
    SettingsGroup(stringResource(R.string.set_grp_recordings)) {
        val timers = TimersPref.stateOf(ctx)
        SettingsSwitchRow(
            label = stringResource(R.string.timers_enable),
            note = stringResource(R.string.timers_enable_note),
            checked = timers.value,
            onChange = { v -> TimersPref.set(ctx, v) }
        )
    }
    // M796: everything about the archive in one group (by profile, pages, the position on the server)
    SettingsGroup(stringResource(R.string.dvr_archive)) {
        // M707 (issue #18): "By profile" in the archive — off by default, see ArchiveProfilePref
        val byProfile = ArchiveProfilePref.stateOf(ctx)
        SettingsSwitchRow(
            label = stringResource(R.string.set_archive_by_profile),
            note = stringResource(R.string.set_archive_by_profile_note),
            checked = byProfile.value,
            onChange = { v -> ArchiveProfilePref.set(ctx, v) }
        )
        // MXD1: "By folder" in the archive — off by default, see ArchiveFolderPref
        val byFolder = ArchiveFolderPref.stateOf(ctx)
        SettingsSwitchRow(
            label = stringResource(R.string.arch_folders_title),
            note = stringResource(R.string.arch_folders_note),
            checked = byFolder.value,
            onChange = { v -> ArchiveFolderPref.set(ctx, v) }
        )
        // the loaded archive of the active server came without file paths: the view cannot be offered
        if (byFolder.value && ArchiveFolderPref.noPaths(Tvh.store.active()?.id)) {
            Text(
                stringResource(R.string.arch_folders_nopaths),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }
        // M935: genres of films and series looked up on IMDb — off by default, see ImdbGenresPref
        val imdbGenres = ImdbGenresPref.stateOf(ctx)
        SettingsSwitchRow(
            label = stringResource(R.string.set_imdb_genres_title),
            note = stringResource(R.string.set_imdb_genres_note),
            checked = imdbGenres.value,
            onChange = { v -> ImdbGenresPref.set(ctx, v) }
        )
        // M792: the archive by pages — "All" by default, see ArchivePagePref
        val perPage = ArchivePagePref.stateOf(ctx)
        DropdownField(
            label = stringResource(R.string.arch_page_title),
            value = perPage.value,
            options = ArchivePagePref.options,
            optionLabel = { v -> if (v == ArchivePagePref.ALL) stringResource(R.string.dvr_all) else v },
            onSelect = { v -> ArchivePagePref.set(ctx, v) }
        )
        Text(
            stringResource(R.string.arch_page_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        )
        // M798 (issue #44): commercial breaks known from Comskip — see CommSkipPref
        var comm by remember { mutableStateOf(CommSkipPref.get(ctx)) }
        DropdownField(
            label = stringResource(R.string.comm_title),
            value = comm,
            options = CommSkipPref.options,
            optionLabel = { v ->
                when (v) {
                    CommSkipPref.OFF -> stringResource(R.string.comm_off)
                    CommSkipPref.AUTO -> stringResource(R.string.comm_auto)
                    else -> stringResource(R.string.comm_mark)
                }
            },
            onSelect = { v -> comm = v; CommSkipPref.set(ctx, v) }
        )
        Text(
            stringResource(R.string.comm_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        )
        // M918 (issue #112): what opening a partly watched recording does — see ResumePref
        var resumeMode by remember { mutableStateOf(ResumePref.get(ctx)) }
        DropdownField(
            label = stringResource(R.string.resume_mode_title),
            value = resumeMode,
            options = ResumePref.options,
            optionLabel = { v ->
                when (v) {
                    ResumePref.AUTO -> stringResource(R.string.resume_mode_auto)
                    ResumePref.START -> stringResource(R.string.resume_mode_start)
                    else -> stringResource(R.string.resume_mode_ask)
                }
            },
            onSelect = { v -> resumeMode = v; ResumePref.set(ctx, v) }
        )
        Text(
            stringResource(R.string.resume_mode_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        )
        // M796 (issue #27): the resume position shared through the server — see PlayPosSync
        var posSync by remember { mutableStateOf(PlayPosSync.enabled(ctx)) }
        SettingsSwitchRow(
            label = stringResource(R.string.playpos_sync_title),
            note = stringResource(R.string.playpos_sync_note),
            checked = posSync,
            onChange = { v -> posSync = v; PlayPosSync.setEnabled(ctx, v) }
        )
    }
    // M802 (issue #36): recordings downloaded to the device — see DownloadPref / DownloadStore
    SettingsGroup(stringResource(R.string.dl_downloads)) {
        val dlOn = DownloadPref.enabledState(ctx)
        SettingsSwitchRow(
            label = stringResource(R.string.dl_setting_title),
            note = stringResource(R.string.dl_setting_note),
            checked = dlOn.value,
            onChange = { v -> DownloadPref.setEnabled(ctx, v) }
        )
        if (dlOn.value) {
            val vols = remember { DownloadPref.volumes(ctx) }
            if (vols.size > 1) {
                var dir by remember { mutableStateOf(DownloadPref.chosen(ctx)) }
                DropdownField(
                    label = stringResource(R.string.dl_storage),
                    value = dir,
                    options = vols.map { it.absolutePath },
                    optionLabel = { v ->
                        val idx = vols.indexOfFirst { it.absolutePath == v }
                        val free = runCatching { vols[idx].usableSpace }.getOrDefault(0L)
                        (if (idx <= 0) stringResource(R.string.dl_storage_internal) else stringResource(R.string.dl_storage_external)) +
                            " \u00B7 " + stringResource(R.string.dl_free, DownloadStore.fmtSize(free))
                    },
                    onSelect = { v -> dir = v; DownloadPref.setDir(ctx, v) }
                )
                Text(
                    stringResource(R.string.dl_storage_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
            var wifi by remember { mutableStateOf(DownloadPref.wifiOnly(ctx)) }
            SettingsSwitchRow(
                label = stringResource(R.string.dl_wifi_title),
                note = stringResource(R.string.dl_wifi_note),
                checked = wifi,
                onChange = { v -> wifi = v; DownloadPref.setWifiOnly(ctx, v) }
            )
        }
    }
}

// --- Playback: default audio tracks ---
@Composable
internal fun PlaybackSettings(ctx: android.content.Context) {
    // M880: the player choice lives here (it was under Advanced) — first in the section
    SettingsGroup(stringResource(R.string.set_grp_player)) {
    // M867: the playback engine for live TV (libVLC / ExoPlayer) and the return to libVLC on an error
    run {
        var eng by remember { mutableStateOf(PlayerEnginePref.live(ctx)) }
        val engLabel: @Composable (String) -> String = { v ->
            if (v == PlayerEnginePref.EXO) stringResource(R.string.player_engine_exo)
            else stringResource(R.string.player_engine_vlc)
        }
        DropdownField(
            label = stringResource(R.string.player_engine_live_title),
            value = eng,
            options = PlayerEnginePref.options,
            optionLabel = engLabel,
            onSelect = { v ->
                eng = v
                PlayerEnginePref.setLive(ctx, v)
                TabController.settingsDirty.value = true
            }
        )
        // M876: recordings and the archive (experimental, libVLC by default)
        var dvrEng by remember { mutableStateOf(PlayerEnginePref.dvr(ctx)) }
        DropdownField(
            label = stringResource(R.string.player_engine_dvr_title),
            value = dvrEng,
            options = PlayerEnginePref.options,
            optionLabel = engLabel,
            onSelect = { v ->
                dvrEng = v
                PlayerEnginePref.setDvr(ctx, v)
                TabController.settingsDirty.value = true
            }
        )
        Text(
            stringResource(R.string.player_engine_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.dpadReadable().padding(horizontal = 8.dp, vertical = 4.dp)
        )
        var fb by remember { mutableStateOf(PlayerEnginePref.fallback(ctx)) }
        SettingsSwitchRow(
            label = stringResource(R.string.player_engine_fallback_title),
            note = stringResource(R.string.player_engine_fallback_note),
            checked = fb,
            onChange = { on ->
                fb = on
                PlayerEnginePref.setFallback(ctx, on)
                TabController.settingsDirty.value = true
            }
        )
    }
    }
    SettingsGroup(stringResource(R.string.audio_pref_title), classicTitle = true) {
    var audio by remember {
        mutableStateOf(AudioPref.get(ctx).let { l -> List(3) { l.getOrNull(it) ?: "" } })
    }
    fun setSlot(i: Int, code: String) {
        val list = audio.toMutableList()
        list[i] = code
        audio = list
        AudioPref.set(ctx, list)
        TabController.settingsDirty.value = true
    }
    val audioLabels: @Composable (String) -> String = { code ->
        AudioPref.options.firstOrNull { it.first == code }?.second ?: "—"
    }
    val audioOptions = AudioPref.options.map { it.first }
    DropdownField(stringResource(R.string.audio_pref_1), audio[0], audioOptions, audioLabels) { setSlot(0, it) }
    SettingsGroupDivider()
    DropdownField(stringResource(R.string.audio_pref_2), audio[1], audioOptions, audioLabels) { setSlot(1, it) }
    SettingsGroupDivider()
    DropdownField(stringResource(R.string.audio_pref_3), audio[2], audioOptions, audioLabels) { setSlot(2, it) }
    }

    // M772: subtitles — automatic switch-on with a language priority, remembered per programme
    SettingsGroup(stringResource(R.string.sub_pref_title), classicTitle = true) {
        var subAuto by remember { mutableStateOf(SubtitlePref.autoOn(ctx)) }
        var subLangs by remember {
            mutableStateOf(SubtitlePref.langs(ctx).let { l -> List(3) { l.getOrNull(it) ?: "" } })
        }
        var subRemember by remember { mutableStateOf(SubtitlePref.remember(ctx)) }
        var remembered by remember { mutableStateOf(SubtitleMemory.count(ctx)) }
        val subLabels: @Composable (String) -> String = { code ->
            AudioPref.options.firstOrNull { it.first == code }?.second ?: "—"
        }
        val subOptions = AudioPref.options.map { it.first }
        fun setSubSlot(i: Int, code: String) {
            val list = subLangs.toMutableList()
            list[i] = code
            subLangs = list
            SubtitlePref.setLangs(ctx, list)
            TabController.settingsDirty.value = true
        }
        SettingsSwitchRow(
            label = stringResource(R.string.sub_auto_title),
            note = stringResource(R.string.sub_auto_note),
            checked = subAuto,
            onChange = { on ->
                subAuto = on
                SubtitlePref.setAutoOn(ctx, on)
                TabController.settingsDirty.value = true
            }
        )
        // the language rows stay usable while the switch is off, only dimmed (they do nothing then)
        val dim = if (subAuto) 1f else 0.45f
        val slotLabels = listOf(R.string.sub_pref_1, R.string.sub_pref_2, R.string.sub_pref_3)
        for (i in 0 until 3) {
            SettingsGroupDivider()
            androidx.compose.foundation.layout.Box(Modifier.alpha(dim)) {
                DropdownField(stringResource(slotLabels[i]), subLangs[i], subOptions, subLabels) { setSubSlot(i, it) }
            }
        }
        SettingsGroupDivider()
        SettingsSwitchRow(
            label = stringResource(R.string.sub_remember_title),
            note = stringResource(R.string.sub_remember_note),
            checked = subRemember,
            onChange = { on ->
                subRemember = on
                SubtitlePref.setRemember(ctx, on)
                TabController.settingsDirty.value = true
            }
        )
        OutlinedButton(
            onClick = { SubtitleMemory.clear(ctx); remembered = 0 },
            enabled = remembered > 0,
            modifier = Modifier.padding(top = 8.dp, bottom = 4.dp)
        ) {
            Text(stringResource(R.string.sub_forget, remembered))
        }
    }

    // Default screen rotation in the player — makes no sense on TV/STB, hide it
    val isTvDev = remember { isTvUiMode(ctx) }   // M679
    SettingsGroup(stringResource(R.string.set_grp_video)) {
    run {
        // MPEG-2 (SD) in software for a sharp, deinterlaced picture (Dream Player's default)
        var mpeg2 by remember { mutableStateOf(Mpeg2SoftwarePref.get(ctx)) }
        SettingsSwitchRow(
            label = stringResource(R.string.mpeg2_sw_title),
            note = stringResource(R.string.mpeg2_sw_note),
            checked = mpeg2,
            onChange = { on ->
                mpeg2 = on
                Mpeg2SoftwarePref.set(ctx, on)
                TabController.settingsDirty.value = true
            }
        )
    }
    // M777: TV boxes choose the display refresh rate ("automatic", the former AFR, by default — M778).
    // Phones keep the AFR switch (M348: Surface.setFrameRate, the system switches smoothly).
    run {
        if (isTvDev) {
            var rate by remember { mutableStateOf(DisplayRatePref.get(ctx)) }
            DropdownField(
                label = stringResource(R.string.disp_rate_title),
                value = rate,
                options = DisplayRatePref.options,
                optionLabel = { v ->
                    when (v) {
                        DisplayRatePref.AUTO -> stringResource(R.string.disp_rate_auto)
                        DisplayRatePref.OFF -> stringResource(R.string.disp_rate_off)
                        else -> "$v Hz"
                    }
                },
                onSelect = { v ->
                    rate = v
                    DisplayRatePref.set(ctx, v)
                    TabController.settingsDirty.value = true
                }
            )
            Text(
                stringResource(R.string.disp_rate_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
            )
        } else {
            var afr by remember { mutableStateOf(AfrPref.get(ctx)) }
            SettingsSwitchRow(
                label = stringResource(R.string.afr_title),
                note = stringResource(R.string.afr_note_phone),   // M788: what the switch does on a phone
                checked = afr,
                onChange = { on ->
                    afr = on
                    AfrPref.set(ctx, on)
                    TabController.settingsDirty.value = true
                }
            )
        }
    }
    if (!isTvDev && !isAutomotive(ctx)) {   // M894: a car screen has one fixed orientation
        SettingsGroupDivider()   // M788: between the two rows only — it used to close the group with a line
        var orient by remember { mutableStateOf(OrientationPref.get(ctx)) }
        val orientLabel: @Composable (String) -> String = { v ->
            when (v) {
                OrientationPref.PORTRAIT -> stringResource(R.string.orient_portrait)
                OrientationPref.LANDSCAPE -> stringResource(R.string.orient_landscape)
                else -> stringResource(R.string.orient_auto)
            }
        }
        DropdownField(
            label = stringResource(R.string.orient_title),
            value = orient,
            options = OrientationPref.options,
            optionLabel = orientLabel,
            onSelect = { v ->
                orient = v
                OrientationPref.set(ctx, v)
                TabController.settingsDirty.value = true
            }
        )
    }

    // Audio output — deals with drifting / delayed audio. PASSTHROUGH
    // (direct transport) sends the audio straight to the TV/AVR (fixes sync on some boxes).
    // M441: shown on a phone too. Since M436 the default is PCM (hard-coded
    // setAudioOutputDevice("pcm")), previously a phone got AUTO = libVLC
    // detection. Without this option a phone user would have no way out of the
    // default if it did not suit them. PASSTHROUGH makes no sense on a phone, but
    // AUTO/STEREO do — and nothing breaks if someone picks it.
    }
    SettingsGroup(stringResource(R.string.set_grp_sound)) {
    run {
        var aout by remember { mutableStateOf(AudioOutputPref.get(ctx)) }
        val aoutLabel: @Composable (String) -> String = { v ->
            when (v) {
                AudioOutputPref.PASSTHROUGH -> stringResource(R.string.audio_out_passthrough)
                AudioOutputPref.PCM -> "PCM"
                AudioOutputPref.STEREO -> "Stereo"
                else -> stringResource(R.string.orient_auto)
            }
        }
        DropdownField(
            label = stringResource(R.string.audio_out_title),
            value = aout,
            // M788: direct transport is for a TV / AV receiver over HDMI — not offered on a phone
            // (it stays in the list for whoever has it selected)
            options = if (isTvDev) AudioOutputPref.options
                else AudioOutputPref.options.filter { it != AudioOutputPref.PASSTHROUGH || aout == AudioOutputPref.PASSTHROUGH },
            optionLabel = aoutLabel,
            onSelect = { v ->
                aout = v
                AudioOutputPref.set(ctx, v)
                TabController.settingsDirty.value = true
            }
        )
    }

    // Audio output (phone) — with drifting / delayed audio that
    // grows over time, try switching to OpenSL ES (different latency handling).
    if (!isTvDev) {
        var amod by remember { mutableStateOf(AudioModulePref.get(ctx)) }
        val amodLabel: @Composable (String) -> String = { v ->
            when (v) {
                AudioModulePref.OPENSLES -> "OpenSL ES"
                else -> stringResource(R.string.orient_auto)
            }
        }
        DropdownField(
            label = stringResource(R.string.audio_module_title),   // M788: both rows were called "Audio output"
            value = amod,
            options = AudioModulePref.options,
            optionLabel = amodLabel,
            onSelect = { v ->
                amod = v
                AudioModulePref.set(ctx, v)
                TabController.settingsDirty.value = true
            }
        )
        Text(
            stringResource(R.string.audio_module_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
        )
    }

    }
    SettingsGroup(stringResource(R.string.set_grp_behavior)) {
    // Automatic PiP mode (only devices with PiP support - phones/tablets)
    if (ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE) &&
        !isAutomotive(ctx)) {
        var autoPip by remember { mutableStateOf(AutoPipPref.get(ctx)) }
        SettingsSwitchRow(
            label = stringResource(R.string.auto_pip_title),
            checked = autoPip,
            onChange = { on ->
                autoPip = on
                AutoPipPref.set(ctx, on)
                TabController.settingsDirty.value = true
            }
        )
    }

    // M623: radio plays in the background (phone and TV) — leaving the player (screen off,
    // lock, home screen, another app) does not pause the radio. Not in a car (Android Automotive OS):
    // there the radio stops with the player when driving starts.
    if (!isAutomotive(ctx)) {
        var radioBg by remember { mutableStateOf(RadioBackgroundPref.get(ctx)) }
        SettingsSwitchRow(
            label = stringResource(R.string.radio_bg_title),
            note = stringResource(R.string.radio_bg_note),
            checked = radioBg,
            onChange = { on ->
                radioBg = on
                RadioBackgroundPref.set(ctx, on)
                TabController.settingsDirty.value = true
            }
        )
    }

    // Choice for an archived channel in the player (live / from the start) — TV/box only
    if (isTvDev) {
        SettingsGroupDivider()
        var archiveChoice by remember { mutableStateOf(ArchiveChoicePref.get(ctx)) }
        SettingsSwitchRow(
            label = stringResource(R.string.archive_choice_title),
            note = stringResource(R.string.archive_choice_note),
            checked = archiveChoice,
            onChange = { on ->
                archiveChoice = on
                ArchiveChoicePref.set(ctx, on)
                TabController.settingsDirty.value = true
            }
        )
    }

    // M606: pick the DVR profile for every recording (off by default)
    SettingsGroupDivider()
    var dvrAsk by remember { mutableStateOf(DvrAskPref.get(ctx)) }
    SettingsSwitchRow(
        label = stringResource(R.string.dvr_ask_title),
        note = stringResource(R.string.dvr_ask_note),
        checked = dvrAsk,
        onChange = { on ->
            dvrAsk = on
            DvrAskPref.set(ctx, on)
            TabController.settingsDirty.value = true
        }
    )

    // Timeshift (pause/seek of live TV) — only with an HTSP connection (9982); makes no sense with HTTP
    val htspMode = remember { sk.tvhclient.shared.Tvh.store.active()?.connectionMode == "htsp" }
    if (htspMode) {
        SettingsGroupDivider()
        var timeshift by remember { mutableStateOf(TimeshiftPref.get(ctx)) }
        SettingsSwitchRow(
            label = stringResource(R.string.ts_enable_title),
            note = stringResource(R.string.ts_enable_note),
            checked = timeshift,
            onChange = { on ->
                timeshift = on
                TimeshiftPref.set(ctx, on)
                TabController.settingsDirty.value = true
            }
        )
        // timeshift jump settings (only meaningful with timeshift on)
        if (timeshift) TimeshiftTuningSettings(ctx)
    }

    }
}

// --- Playlist: parental lock (PIN) ---
@Composable
internal fun ParentalSettings(ctx: android.content.Context) {
    var lockEnabled by remember { mutableStateOf(ParentalLock.isEnabled(ctx)) }
    var pinStage by remember { mutableStateOf(0) }
    var firstPin by remember { mutableStateOf("") }
    // M737 (audit K2): with the lock on, turning it off, changing the PIN, the grace window or what
    // the PIN protects needs the CURRENT PIN — until now anyone could do it whenever "Settings" was
    // not among the protected things. Settings opened through the PIN gate count as verified.
    var verified by remember {
        mutableStateOf(!(ParentalLock.isEnabled(ctx) && ParentalLock.hasPin(ctx)) || ParentalLock.protectSettings(ctx))
    }
    var guarded by remember { mutableStateOf<(() -> Unit)?>(null) }
    val guard: (() -> Unit) -> Unit = { action ->
        if (verified || !(ParentalLock.isEnabled(ctx) && ParentalLock.hasPin(ctx))) action() else guarded = action
    }
    SettingsGroup("PIN") {
    SettingsSwitchRow(
        label = stringResource(R.string.plock_enable),
        checked = lockEnabled,
        onChange = { on ->
            TabController.settingsDirty.value = true
            if (on) {
                if (ParentalLock.hasPin(ctx)) {
                    ParentalLock.setEnabled(ctx, true); lockEnabled = true
                } else pinStage = 1
            } else guard {
                ParentalLock.setEnabled(ctx, false); lockEnabled = false
            }
        }
    )
    OutlinedButton(
        onClick = { guard { firstPin = ""; pinStage = 1 } },
        modifier = Modifier.padding(top = 4.dp)
    ) {
        Text(
            if (ParentalLock.hasPin(ctx)) stringResource(R.string.plock_change_pin)
            else stringResource(R.string.plock_set_pin)
        )
    }

    // PIN entry method
    SettingsGroupDivider()
    var pinInput by remember { mutableStateOf(ParentalLock.pinInput(ctx)) }
    DropdownField(
        label = stringResource(R.string.plock_pin_input_title),
        value = pinInput,
        options = listOf("picker", "keyboard"),
        optionLabel = { v ->
            if (v == "keyboard") stringResource(R.string.plock_pin_input_keyboard)
            else stringResource(R.string.plock_pin_input_picker)
        },
        onSelect = { v ->
            pinInput = v
            ParentalLock.setPinInput(ctx, v)
            TabController.settingsDirty.value = true
        }
    )

    // Window after unlocking (until the PIN is asked for again)
    SettingsGroupDivider()
    val graceOpts = listOf("0", "5", "10", "30", "60", "120")
    var grace by remember { mutableStateOf(ParentalLock.graceMinutes(ctx).toString()) }
    val graceLabel: @Composable (String) -> String = { v ->
        when (v) {
            "0" -> stringResource(R.string.plock_grace_always)
            "60" -> stringResource(R.string.dur_hours, 1)   // M740: translated units
            "120" -> stringResource(R.string.dur_hours, 2)
            else -> stringResource(R.string.dur_min, v.toIntOrNull() ?: 0)
        }
    }
    DropdownField(
        label = stringResource(R.string.plock_grace_title),
        value = grace,
        options = graceOpts,
        optionLabel = graceLabel,
        onSelect = { v -> guard {
            grace = v
            ParentalLock.setGraceMinutes(ctx, v.toIntOrNull() ?: ParentalLock.DEFAULT_GRACE_MIN)
            TabController.settingsDirty.value = true
        } }
    )

    }
    // What the PIN protects
    SettingsGroup(stringResource(R.string.plock_scope_title), classicTitle = true) {
    var protCh by remember { mutableStateOf(ParentalLock.protectChannels(ctx)) }
    SettingsSwitchRow(
        label = stringResource(R.string.plock_scope_channels),
        checked = protCh,
        onChange = { v -> guard { protCh = v; ParentalLock.setProtectChannels(ctx, v); TabController.settingsDirty.value = true } }
    )
    var protSet by remember { mutableStateOf(ParentalLock.protectSettings(ctx)) }
    SettingsSwitchRow(
        label = stringResource(R.string.plock_scope_settings),
        checked = protSet,
        onChange = { v -> guard { protSet = v; ParentalLock.setProtectSettings(ctx, v); TabController.settingsDirty.value = true } }
    )
    }

    guarded?.let { action ->
        PinDialog(
            title = stringResource(R.string.plock_enter),
            onDismiss = { guarded = null },
            onComplete = { pin ->
                if (ParentalLock.checkPin(ctx, pin)) { verified = true; guarded = null; action(); true } else false
            }
        )
    }

    if (pinStage == 1) {
        PinDialog(
            title = stringResource(R.string.plock_enter_new),
            onDismiss = { pinStage = 0 },
            onComplete = { pin -> firstPin = pin; pinStage = 2; true }
        )
    } else if (pinStage == 2) {
        PinDialog(
            title = stringResource(R.string.plock_confirm),
            onDismiss = { pinStage = 0; firstPin = "" },
            onComplete = { pin ->
                if (pin == firstPin) {
                    ParentalLock.setPin(ctx, pin)
                    ParentalLock.setEnabled(ctx, true); lockEnabled = true
                    pinStage = 0; firstPin = ""; true
                } else { firstPin = ""; pinStage = 1; true }
            }
        )
    }
}

// --- Servers: server list + backup/restore ---
@Composable
internal fun ServersSettings(
    vm: ServersViewModel,
    servers: List<TvhServer>,
    activeId: String?,
    onAdd: () -> Unit,
    onEdit: (TvhServer) -> Unit,
    /** M888: a phone with a server and a camera can send a server to a TV; null = no such button. */
    onSendToTv: (() -> Unit)? = null,
    restoreEditId: String? = null,
    restoreEditFocus: androidx.compose.ui.focus.FocusRequester? = null,
    addFocus: androidx.compose.ui.focus.FocusRequester? = null
) {
    if (servers.isEmpty()) {
        Text(stringResource(R.string.no_servers))
        Spacer(Modifier.height(16.dp))
    } else {
        servers.forEach { server ->
            ServerRow(
                server = server,
                isActive = server.id == activeId,
                onSelect = { vm.setActive(server.id) },
                onEdit = { onEdit(server) },
                onDelete = { vm.delete(server.id) },
                editFocusRequester = if (server.id == restoreEditId) restoreEditFocus else null
            )
            Spacer(Modifier.height(8.dp))
        }
    }
    Spacer(Modifier.height(12.dp))
    Button(
        onClick = onAdd,
        modifier = (if (addFocus != null) Modifier.focusRequester(addFocus) else Modifier)
            .fillMaxWidth()
    ) {
        Text(stringResource(R.string.add_server))
    }
    if (onSendToTv != null) {   // M888
        Spacer(Modifier.height(8.dp))
        androidx.compose.material3.OutlinedButton(onClick = onSendToTv, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.pair_send_btn))
        }
    }
    Spacer(Modifier.height(24.dp))
    SettingsGroup(stringResource(R.string.backup_section), classicTitle = true) {
    BackupControls(onImported = { vm.refresh() })
    }
}

// --- Information: app version + active server ---
@Composable
internal fun RemoteSettings(
    ctx: android.content.Context,
    servers: List<TvhServer>,
    activeId: String?
) {
    // M596: switch the channel with a single OK (modern and classic mode)
    SettingsGroup(stringResource(R.string.one_ok_title), classicTitle = true) {
        var oneOk by remember { mutableStateOf(OneOkPref.get(ctx)) }
        SettingsSwitchRow(
            label = stringResource(R.string.one_ok_enable),
            note = stringResource(R.string.one_ok_note),
            checked = oneOk,
            onChange = { v -> oneOk = v; OneOkPref.set(ctx, v) }
        )
    }
    // M717 (issue #24): first OK = controls, the next OK = channel list (classic mode)
    SettingsGroup(stringResource(R.string.ok_controls_title), classicTitle = true) {
        var okFirst by remember { mutableStateOf(OkControlsFirstPref.get(ctx)) }
        SettingsSwitchRow(
            label = stringResource(R.string.ok_controls_enable),
            note = stringResource(R.string.ok_controls_note),
            checked = okFirst,
            onChange = { v -> okFirst = v; OkControlsFirstPref.set(ctx, v) }
        )
    }
}

@Composable
internal fun InfoSettings(
    ctx: android.content.Context,
    servers: List<TvhServer>,
    activeId: String?,
    onOpenDoc: (LegalDoc) -> Unit
) {
    val lang = remember { LocaleHelper.getLang(ctx) }
    val version = remember {
        runCatching {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
        }.getOrNull() ?: "?"
    }
    SettingsGroup(null) {
    // M395: on TV the information block is a focusable card — otherwise the D-pad jumps straight
    // to Documents, the content scrolls away and the information at the top cannot be read.
    // M395-fix2: invisible focus (dpadReadable) — the block does not look clickable,
    // but the D-pad can land on it and it scrolls into view
    Column(
        Modifier
            .fillMaxWidth()
            .dpadReadable()
            .padding(8.dp)
    ) {
    Text(
        // M401: versioning is now semver only (1.0.0) — the build number is not shown
        stringResource(R.string.info_app_version) + ": " + version +
            (if (BuildConfig.BUILD_DATE.isNotBlank()) " \u2022 " + BuildConfig.BUILD_DATE else ""),   // M935
        style = MaterialTheme.typography.bodyLarge
    )
    Spacer(Modifier.height(12.dp))
    val active = servers.firstOrNull { it.id == activeId }
    if (active != null) {
        var tvhSw by remember(active.id) { mutableStateOf<String?>(null) }
        var tvhApi by remember(active.id) { mutableStateOf<String?>(null) }
        LaunchedEffect(active.id) {
            withContext(Dispatchers.IO) {
                when (val r = Tvh.testConnection(active)) {
                    is ConnectionResult.Success -> {
                        tvhSw = r.info.swVersion ?: "?"
                        val proto = if (active.connectionMode == "htsp") "HTSP v" else "v"
                        tvhApi = proto + (r.info.apiVersion ?: 0)
                    }
                    else -> { tvhSw = "?"; tvhApi = "?" }
                }
            }
        }
        val labelStyle = MaterialTheme.typography.bodyMedium
        val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
        Text(stringResource(R.string.info_active_server), style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(4.dp))
        Text(stringResource(R.string.field_name) + ": " + active.name, style = labelStyle, color = labelColor)
        Text(stringResource(R.string.field_host) + ": " + active.host, style = labelStyle, color = labelColor)
        Text(stringResource(R.string.field_port) + ": " + active.port +
            if (active.useHttps) " (HTTPS)" else "", style = labelStyle, color = labelColor)
        Text(stringResource(R.string.field_conn_mode) + ": " + active.connectionMode.uppercase(),
            style = labelStyle, color = labelColor)
        Text(stringResource(R.string.info_tvh_version) + ": " + (tvhSw ?: "\u2026"),
            style = labelStyle, color = labelColor)
        Text(stringResource(R.string.info_api_version) + ": " + (tvhApi ?: "\u2026"),
            style = labelStyle, color = labelColor)
    } else {
        Text(stringResource(R.string.no_servers))
    }
    }

    }
    SettingsGroup(stringResource(R.string.set_grp_docs)) {
    InfoLinkRow(stringResource(R.string.privacy_policy)) { onOpenDoc(LegalText.privacy(lang)) }
    Spacer(Modifier.height(8.dp))
    InfoLinkRow(stringResource(R.string.terms_of_use)) { onOpenDoc(LegalText.terms(lang)) }
    }

}

/**
 * M724: Settings → Advanced — the settings that normally need no change (a wrong value spoils the
 * picture or slows playback down) and the diagnostics, collected from Playback, Remote control and
 * Information. The stored keys are untouched, only the place in the settings changed.
 */
@Composable
internal fun AdvancedSettings(ctx: android.content.Context) {
    val isTvDev = remember { isTvUiMode(ctx) }
    SettingsGroup(null) {
        Text(
            stringResource(R.string.set_adv_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.dpadReadable().padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }
    // --- player: decoder, deinterlacing, buffer, AFR delay ---
    SettingsGroup(stringResource(R.string.set_grp_player)) {
    run {
        var hw by remember { mutableStateOf(HwDecodePref.get(ctx)) }
        val hwLabel: @Composable (String) -> String = { v ->
            when (v) {
                HwDecodePref.DECODE -> stringResource(R.string.hw_decode_decode)
                HwDecodePref.OFF -> stringResource(R.string.hw_decode_off)
                else -> stringResource(R.string.orient_auto)
            }
        }
        DropdownField(
            label = stringResource(R.string.hw_decode_title),
            value = hw,
            options = HwDecodePref.options,
            optionLabel = hwLabel,
            onSelect = { v ->
                hw = v
                HwDecodePref.set(ctx, v)
                TabController.settingsDirty.value = true
            }
        )
        Text(
            stringResource(R.string.hw_decode_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.dpadReadable().padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }
    SettingsGroupDivider()
    // Deinterlacing — removes comb bands (combing) on interlaced DVB
    // video in fast shots. AUTO deinterlaces only when needed.
    // M406: network buffer size — bigger = more resilient on wifi/mobile (fewer stutters)
    run {
        var buf by remember { mutableStateOf(BufferPref.get(ctx)) }
        val bufLabel: @Composable (String) -> String = { v ->
            when (v) {
                BufferPref.SMALL -> stringResource(R.string.buf_small)
                BufferPref.LARGE -> stringResource(R.string.buf_large)
                else -> stringResource(R.string.buf_medium)
            }
        }
        DropdownField(
            label = stringResource(R.string.buf_title),
            value = buf,
            options = BufferPref.options,
            optionLabel = bufLabel,
            onSelect = { v ->
                buf = v
                BufferPref.set(ctx, v)
                TabController.settingsDirty.value = true
            }
        )
        Text(
            stringResource(R.string.buf_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.dpadReadable().padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }
    // M754: HTSP live over the loopback HTTP bridge (experimental, off by default)
    SettingsGroupDivider()
    run {
        var bridge by remember { mutableStateOf(HtspHttpBridgePref.get(ctx)) }
        SettingsSwitchRow(
            label = stringResource(R.string.htsp_bridge_title),
            note = stringResource(R.string.htsp_bridge_note),
            checked = bridge,
            onChange = { on ->
                bridge = on
                HtspHttpBridgePref.set(ctx, on)
                TabController.settingsDirty.value = true
            }
        )
    }
    SettingsGroupDivider()

    var deint by remember { mutableStateOf(DeinterlacePref.get(ctx)) }
    val deintLabel: @Composable (String) -> String = { v ->
        when (v) {
            DeinterlacePref.OFF -> stringResource(R.string.track_off)
            DeinterlacePref.BOB -> "Bob"
            DeinterlacePref.YADIF -> "Yadif"
            DeinterlacePref.YADIF2X -> "Yadif (2x)"
            DeinterlacePref.X -> "X"
            else -> stringResource(R.string.orient_auto)
        }
    }
    DropdownField(
        label = stringResource(R.string.deint_title),
        value = deint,
        options = DeinterlacePref.options,
        optionLabel = deintLabel,
        onSelect = { v ->
            deint = v
            DeinterlacePref.set(ctx, v)
            TabController.settingsDirty.value = true
        }
    )
    // M751: interlaced HD channels through VLC's deinterlacer (opt-in) + what to do about combs
    SettingsGroupDivider()
    run {
        var smooth by remember { mutableStateOf(InterlacedSmoothPref.get(ctx)) }
        SettingsSwitchRow(
            label = stringResource(R.string.interlaced_smooth_title),
            note = stringResource(R.string.interlaced_smooth_note),
            checked = smooth,
            onChange = { on ->
                smooth = on
                InterlacedSmoothPref.set(ctx, on)
                TabController.settingsDirty.value = true
            }
        )
    }
    CombsHelpCard()

    if (isTvDev && DisplayRatePref.get(ctx) == DisplayRatePref.AUTO) {   // M777: only the automatic mode switches during playback
        SettingsGroupDivider()
        run {
            var afrDelay by remember { mutableStateOf(AfrDelayPref.get(ctx)) }
            DropdownField(
                label = stringResource(R.string.afr_delay_title),
                value = afrDelay.toString(),
                options = AfrDelayPref.options.map { it.toString() },
                optionLabel = { v ->
                    if (v == "0") stringResource(R.string.sleep_off) else "$v s"
                },
                onSelect = { v ->
                    afrDelay = v.toIntOrNull() ?: 2
                    AfrDelayPref.set(ctx, afrDelay)
                    TabController.settingsDirty.value = true
                }
            )
        }
    }
    }
    // --- display: stream details in the info window, key codes ---
    SettingsGroup(stringResource(R.string.set_grp_display)) {
        var streamInfo by remember { mutableStateOf(StreamInfoPref.get(ctx)) }
        SettingsSwitchRow(
            label = stringResource(R.string.stream_info_title),
            note = stringResource(R.string.stream_info_note),
            checked = streamInfo,
            onChange = { v -> streamInfo = v; StreamInfoPref.set(ctx, v) }
        )
        if (isTvDev) {
            SettingsGroupDivider()
            var on by remember { mutableStateOf(RemoteDebugPref.isEnabled(ctx)) }
            SettingsSwitchRow(
                label = stringResource(R.string.remote_debug_enable),
                note = stringResource(R.string.remote_debug_note),
                checked = on,
                onChange = { v -> on = v; RemoteDebugPref.setEnabled(ctx, v) }
            )
            // M821: experimental system TV input (TIF probe) — off by default, TV only
            SettingsGroupDivider()
            var tvInput by remember { mutableStateOf(TvInputPref.get(ctx)) }
            SettingsSwitchRow(
                label = stringResource(R.string.tv_input_title),
                note = stringResource(R.string.tv_input_note),
                checked = tvInput,
                onChange = { v ->
                    tvInput = v
                    TvInputPref.set(ctx, v)
                    TvInputProbe.onSettingChanged(ctx, v)
                }
            )
        }
    }
    // Diagnostic log (M353) — show / send / clear
    SettingsGroup(stringResource(R.string.set_grp_diag)) {
    // M448: detailed player log — for diagnosing stuttering/freezing
    run {
        var vlcVerbose by remember { mutableStateOf(VlcVerbosePref.get(ctx)) }
        SettingsSwitchRow(
            label = stringResource(R.string.vlc_verbose_title),
            note = stringResource(R.string.vlc_verbose_note),
            checked = vlcVerbose,
            onChange = { on ->
                vlcVerbose = on
                VlcVerbosePref.set(ctx, on)
                if (!on) PlayerLogCapture.clear(ctx)   // M736: the detailed log is not kept once diagnosing is over
                TabController.settingsDirty.value = true
            }
        )
    }
        var logText by remember { mutableStateOf(CrashLogger.readText(ctx)) }
        var hasPlayerLog by remember { mutableStateOf(PlayerLogCapture.exists(ctx)) }   // M730
        val hasLog = logText.isNotBlank() || hasPlayerLog
        Text(
            stringResource(R.string.diag_note),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.dpadReadable()   // M395-fix2: readable to the end with the D-pad
                .padding(horizontal = 8.dp, vertical = 6.dp)
        )
        // M399: visible errors from decoding server responses (otherwise the records
        // were silently discarded and e.g. the Archive was empty without any trace)
        if (sk.tvhclient.shared.api.TvhApi.decodeFailCount > 0) {
            Text(
                stringResource(
                    R.string.diag_decode,
                    sk.tvhclient.shared.api.TvhApi.decodeFailCount,
                    sk.tvhclient.shared.api.TvhApi.lastDecodeError ?: "?"
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.dpadReadable()
                    .padding(horizontal = 8.dp, vertical = 6.dp)
            )
        }
        // MXS3: free the memory (GC) and measure it — shown here, written to the log and to logcat.
        // MXM2: above the log (it used to be under up to 4000 characters of it — about 24 presses of
        // DOWN on a TV remote)
        run {
            val memScope = androidx.compose.runtime.rememberCoroutineScope()
            var memText by remember { mutableStateOf<String?>(null) }
            var memBusy by remember { mutableStateOf(false) }
            Spacer(Modifier.height(8.dp))
            // MXM2: the running measurement shows on the button itself (a few seconds on a box)
            InfoLinkRow(stringResource(R.string.diag_mem_measure) + (if (memBusy) " \u2026" else "")) {
                if (!memBusy) {
                    memBusy = true
                    memText = "\u2026"
                    memScope.launch {
                        try {
                            memText = withContext(Dispatchers.IO) { MemStat.measure(ctx) }
                            // the log entry is written on the log's own thread; read it a moment later
                            kotlinx.coroutines.delay(300)
                            logText = withContext(Dispatchers.IO) { CrashLogger.readText(ctx) }
                        } finally {
                            memBusy = false
                        }
                    }
                }
            }
            memText?.let { t ->
                Text(
                    t,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .dpadReadable()
                        .padding(horizontal = 8.dp)
                        .clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                        .padding(10.dp)
                )
            }
        }
        if (hasLog) {
            InfoLinkRow(stringResource(R.string.diag_send)) { CrashLogReporter.share(ctx) }
            Spacer(Modifier.height(8.dp))
            InfoLinkRow(stringResource(R.string.diag_clear)) {
                CrashLogger.clear(ctx); PlayerLogCapture.clear(ctx); logText = ""; hasPlayerLog = false   // M730
            }
            Spacer(Modifier.height(8.dp))
            if (hasPlayerLog) {   // M730: the player log is attached to the e-mail, not shown here
                Text(
                    stringResource(R.string.diag_player_log_note),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                )
            }
            // MXM2: the newest entries first — the oldest 4000 characters were entries from months
            // ago and a new one (the memory measurement, the connection slot) never showed.
            // "Send log" still shares the whole file.
            val logShown = remember(logText) { CrashLogger.newestFirst(logText, 4000) }
            Text(
                logShown,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .dpadReadable()   // M395-fix2: a long log can be read to the end with the D-pad
                    .padding(horizontal = 8.dp)
                    .clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                    .padding(10.dp)
            )
        } else {
            Text(
                stringResource(R.string.diag_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
            )
        }
    }
    SettingsGroup(stringResource(R.string.set_grp_maintenance)) {
    // M272: manual refresh of the channel list, EPG and picons — clears the cache and downloads afresh.
    val reloadDone = stringResource(R.string.reload_data_done)
    OutlinedButton(onClick = {
        val srv = sk.tvhclient.shared.Tvh.store.active()
        LivePlaylist.clearEpg()
        LivePlaylist.channels = emptyList()
        if (srv != null) EpgCache.clearLive(ctx, srv.id)
        PiconImageLoader.clearCache(ctx, srv)
        TabController.dataReload.value++
        android.widget.Toast.makeText(ctx, reloadDone, android.widget.Toast.LENGTH_SHORT).show()
    }) {
        Text(stringResource(R.string.reload_data_title))
    }
    Spacer(Modifier.height(8.dp))
    Text(
        stringResource(R.string.reload_data_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    }
}

@Composable
private fun InfoLinkRow(label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
            .dpadFocusable()
            .clickable { onClick() }
            .padding(vertical = 14.dp, horizontal = 8.dp)
    ) {
        Text(label, style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary)
    }
}

/**
 * M751: a short explanation of interlacing combs (and of stutter on weak devices) right under the
 * decoder options. Focusable with a visible frame, so a remote can move onto it and the list
 * scrolls it into view; it does nothing on OK.
 */
@Composable
private fun CombsHelpCard() {
    val cs = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    androidx.compose.foundation.layout.Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 8.dp)
            .dpadFocusable(shape)
            .background(cs.secondaryContainer.copy(alpha = 0.45f), shape)
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            androidx.compose.material3.Icon(
                androidx.compose.material.icons.Icons.Filled.Info, contentDescription = null,
                tint = cs.primary, modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                stringResource(R.string.combs_help_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            stringResource(
                R.string.combs_help_msg,
                stringResource(R.string.interlaced_smooth_title),
                stringResource(R.string.hw_decode_title),
                stringResource(R.string.hw_decode_decode),
                stringResource(R.string.deint_title)
            ),
            style = MaterialTheme.typography.bodySmall,
            color = cs.onSurfaceVariant
        )
        Spacer(Modifier.height(6.dp))
        Text(
            stringResource(
                R.string.stutter_help_msg,
                stringResource(R.string.field_conn_mode),
                stringResource(R.string.conn_http)
            ),
            style = MaterialTheme.typography.bodySmall,
            color = cs.onSurfaceVariant
        )
    }
}


/**
 * Settings of the timeshift jumps: engaged from the start, the timeshift navigation mode (remote
 * keys) with its cursor step and the delay before the jump is sent, libVLC's buffer on the timeshift
 * path, the clean jump, dropping the old position on a jump (continuous mode) and the timing log.
 * See TimeshiftTuningPref.
 */
@Composable
private fun TimeshiftTuningSettings(ctx: android.content.Context) {
    val note: @Composable (Int) -> Unit = { res ->
        Text(
            stringResource(res),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }
    SettingsGroupDivider()
    var auto by remember { mutableStateOf(TimeshiftTuningPref.autoStart(ctx)) }
    SettingsSwitchRow(
        label = stringResource(R.string.ts_auto_title),
        note = stringResource(R.string.ts_auto_note),
        checked = auto,
        onChange = { on ->
            auto = on
            TimeshiftTuningPref.setAutoStart(ctx, on)
            TabController.settingsDirty.value = true
        }
    )

    // the navigation mode is about the modern TV overlay: only offered there
    if (isTvUiMode(ctx) && isModernUi()) {
        SettingsGroupDivider()
        var nav by remember { mutableStateOf(TimeshiftTuningPref.navModeSetting(ctx)) }
        SettingsSwitchRow(
            label = stringResource(R.string.ts_nav_title),
            note = stringResource(R.string.ts_nav_note),
            checked = nav,
            onChange = { on ->
                nav = on
                TimeshiftTuningPref.setNavMode(ctx, on)
                TabController.settingsDirty.value = true
            }
        )

        // the cursor step and the delay only matter in the navigation mode
        if (nav) {
        SettingsGroupDivider()
        var step by remember { mutableStateOf(TimeshiftTuningPref.stepSec(ctx).toString()) }
        DropdownField(
            label = stringResource(R.string.ts_step_title),
            value = step,
            options = TimeshiftTuningPref.stepOptions,
            optionLabel = { v -> stringResource(R.string.ts_seconds_fmt, v.toIntOrNull() ?: 0) },
            onSelect = { v ->
                step = v
                TimeshiftTuningPref.setStepSec(ctx, v)
                TabController.settingsDirty.value = true
            }
        )
        note(R.string.ts_step_note)

        SettingsGroupDivider()
        var delayMs by remember { mutableStateOf(TimeshiftTuningPref.commitDelayMs(ctx).toString()) }
        DropdownField(
            label = stringResource(R.string.ts_delay_title),
            value = delayMs,
            options = TimeshiftTuningPref.delayOptions,
            optionLabel = { v -> stringResource(R.string.ts_ms_fmt, v.toIntOrNull() ?: 0) },
            onSelect = { v ->
                delayMs = v
                TimeshiftTuningPref.setCommitDelayMs(ctx, v)
                TabController.settingsDirty.value = true
            }
        )
        note(R.string.ts_delay_note)
        }
    }

    SettingsGroupDivider()
    var buf by remember { mutableStateOf(TimeshiftTuningPref.playerBuffer(ctx)) }
    DropdownField(
        label = stringResource(R.string.ts_buf_title),
        value = buf,
        options = TimeshiftTuningPref.bufferOptions,
        optionLabel = { v ->
            when (v) {
                TimeshiftTuningPref.BUF_MINIMAL -> stringResource(R.string.ts_buf_minimal)
                TimeshiftTuningPref.BUF_REDUCED -> stringResource(R.string.ts_buf_reduced)
                else -> stringResource(R.string.ts_buf_auto)
            }
        },
        onSelect = { v ->
            buf = v
            TimeshiftTuningPref.setPlayerBuffer(ctx, v)
            TabController.settingsDirty.value = true
        }
    )
    note(R.string.ts_buf_note)

    SettingsGroupDivider()
    var clean by remember { mutableStateOf(TimeshiftTuningPref.cleanJumps(ctx)) }
    SettingsSwitchRow(
        label = stringResource(R.string.ts_clean_title),
        note = stringResource(R.string.ts_clean_note),
        checked = clean,
        onChange = { on ->
            clean = on
            TimeshiftTuningPref.setCleanJumps(ctx, on)
            TabController.settingsDirty.value = true
        }
    )

    // dropping the old data only matters for the continuous mode (a clean jump always does it)
    if (!clean) {
    SettingsGroupDivider()
    var flush by remember { mutableStateOf(TimeshiftTuningPref.flushOnSeek(ctx)) }
    SettingsSwitchRow(
        label = stringResource(R.string.ts_flush_title),
        note = stringResource(R.string.ts_flush_note),
        checked = flush,
        onChange = { on ->
            flush = on
            TimeshiftTuningPref.setFlushOnSeek(ctx, on)
            TabController.settingsDirty.value = true
        }
    )
    }

    SettingsGroupDivider()
    var log by remember { mutableStateOf(TimeshiftTuningPref.seekLog(ctx)) }
    SettingsSwitchRow(
        label = stringResource(R.string.ts_log_title),
        note = stringResource(R.string.ts_log_note),
        checked = log,
        onChange = { on ->
            log = on
            TimeshiftTuningPref.setSeekLog(ctx, on)
        }
    )
}
