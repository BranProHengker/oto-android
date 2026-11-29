package co.oto.music.ui.screens.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import co.oto.music.ui.component.AppSwitch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import co.oto.music.R
import co.oto.music.constants.CrossmixTestToolsKey
import co.oto.music.constants.ForcePlaybackKey
import co.oto.music.constants.ShowStreamSourceToastKey
import co.oto.music.constants.ForceYtBackdropBlur1500Key
import co.oto.music.constants.HapticFocus
import co.oto.music.constants.HapticFocusKey
import co.oto.music.constants.HapticSensitivity
import co.oto.music.constants.MusicHapticsEnabledKey
import co.oto.music.constants.MusicHapticsSensitivityKey
import co.oto.music.constants.SetupCompletedKey
import co.oto.music.ui.component.SettingsGroup
import co.oto.music.ui.component.SettingsGroupStyle
import co.oto.music.ui.component.SubSettingsScaffold
import co.oto.music.ui.component.SettingsItem
import co.oto.music.utils.dataStore
import co.oto.music.utils.rememberEnumPreference
import co.oto.music.utils.rememberPreference
import co.oto.music.constants.SimulateForkKey
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExperimentalSettingsScreen(navController: NavController) {
    val (musicHapticsEnabled, onMusicHapticsEnabledChange) = rememberPreference(MusicHapticsEnabledKey, defaultValue = false)
    val (musicHapticsSensitivity, onMusicHapticsSensitivityChange) = rememberEnumPreference(MusicHapticsSensitivityKey, defaultValue = HapticSensitivity.MEDIUM)
    val (hapticFocus, onHapticFocusChange) = rememberEnumPreference(HapticFocusKey, defaultValue = HapticFocus.VIBE)
    val (showBigDiscStyles, onShowBigDiscStylesChange) = rememberPreference(
        co.oto.music.constants.ShowBigDiscStylesKey,
        defaultValue = false,
    )
    val (forceRecap, onForceRecapChange) = rememberPreference(
        co.oto.music.constants.ForceMonthlyRecapKey,
        defaultValue = false,
    )
    val (forceYtBackdropBlur1500, onForceYtBackdropBlur1500Change) = rememberPreference(
        ForceYtBackdropBlur1500Key,
        defaultValue = false,
    )

    val (crossmixTestTools, onCrossmixTestToolsChange) = rememberPreference(
        CrossmixTestToolsKey,
        defaultValue = false,
    )
    val crossmixTools = crossmixTestItems(isVisible = crossmixTestTools)
    val (sourceBanner, onSourceBannerChange) = rememberPreference(ShowStreamSourceToastKey, defaultValue = false)
    val (forcePlayback, onForcePlaybackChange) = rememberPreference(ForcePlaybackKey, defaultValue = false)
    val (simulateFork, onSimulateForkChange) = rememberPreference(SimulateForkKey, defaultValue = false)
    val (streamBackend, onStreamBackendChange) = rememberEnumPreference(
        co.oto.music.constants.StreamBackendKey,
        defaultValue = co.oto.music.constants.StreamBackend.INNERTUBEX,
    )
    val streamBackendTitle = stringResource(R.string.experimental_stream_backend)
    // off by default: the whole app stays upright until the wide layout is ready
    val (landscapeUnlocked, onLandscapeUnlockedChange) = rememberPreference(
        co.oto.music.constants.LandscapeUnlockedKey,
        defaultValue = false,
    )
    val unlockLandscapeTitle = stringResource(R.string.experimental_unlock_landscape)

    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    var showRewarp by remember { mutableStateOf(false) }

    SubSettingsScaffold(
        title = stringResource(R.string.experimental_settings_title),
        onBack = { navController.navigateUp() },
    ) {
            SettingsGroup(
                style = SettingsGroupStyle.Grouped,
                items = buildList {
                    add(
                        SettingsItem(
                            title = { Text(unlockLandscapeTitle) },
                            highlightKey = unlockLandscapeTitle,
                            descriptionText = stringResource(R.string.experimental_unlock_landscape_desc),
                            detail = stringResource(R.string.experimental_unlock_landscape_detail),
                            icon = painterResource(R.drawable.screen_rotation),
                            iconShape = androidx.compose.foundation.shape.CircleShape,
                            onClick = { onLandscapeUnlockedChange(!landscapeUnlocked) },
                            trailingContent = {
                                AppSwitch(checked = landscapeUnlocked, onCheckedChange = onLandscapeUnlockedChange)
                            }
                        )
                    )
                    add(
                        SettingsItem(
                            title = { Text(stringResource(R.string.experimental_import_sync_title)) },
                            highlightKey = "Import & sync",
                            descriptionText = stringResource(R.string.experimental_import_sync_desc),
                            icon = painterResource(R.drawable.sync),
                            iconShape = androidx.compose.foundation.shape.CircleShape,
                            onClick = { navController.navigate(co.oto.music.ui.screens.settings.importsync.ImportSyncRoute) }
                        )
                    )
                    add(
                        SettingsItem(
                            title = { Text(stringResource(R.string.experimental_crossmix_tools_title)) },
                            highlightKey = "Crossmix test tools",
                            descriptionText = stringResource(R.string.experimental_crossmix_tools_desc),
                            detail = stringResource(R.string.experimental_crossmix_tools_detail),
                            icon = painterResource(R.drawable.graphic_eq),
                            iconShape = androidx.compose.foundation.shape.CircleShape,
                            onClick = { onCrossmixTestToolsChange(!crossmixTestTools) },
                            trailingContent = {
                                AppSwitch(
                                    checked = crossmixTestTools,
                                    onCheckedChange = onCrossmixTestToolsChange,
                                )
                            }
                        )
                    )
                    crossmixTools.forEach { add(it.copy(isSubOption = true)) }
                    add(
                        SettingsItem(
                            title = { Text(stringResource(R.string.experimental_show_stream_source_title)) },
                            highlightKey = "Show where songs play from",
                            descriptionText = stringResource(R.string.experimental_show_stream_source_desc),
                            detail = stringResource(R.string.experimental_show_stream_source_detail),
                            icon = painterResource(R.drawable.info),
                            iconShape = androidx.compose.foundation.shape.CircleShape,
                            onClick = { onSourceBannerChange(!sourceBanner) },
                            trailingContent = {
                                AppSwitch(checked = sourceBanner, onCheckedChange = onSourceBannerChange)
                            }
                        )
                    )
                    add(
                        SettingsItem(
                            title = { Text(streamBackendTitle) },
                            highlightKey = streamBackendTitle,
                            description = {
                                Text(
                                    stringResource(
                                        when (streamBackend) {
                                            co.oto.music.constants.StreamBackend.INNERTUBEX -> R.string.experimental_stream_backend_innertubex
                                            co.oto.music.constants.StreamBackend.CLASSIC -> R.string.experimental_stream_backend_classic
                                        }
                                    )
                                )
                            },
                            detail = stringResource(R.string.experimental_stream_backend_detail),
                            icon = painterResource(R.drawable.key),
                            iconShape = androidx.compose.foundation.shape.CircleShape,
                            onClick = {
                                onStreamBackendChange(
                                    when (streamBackend) {
                                        co.oto.music.constants.StreamBackend.INNERTUBEX -> co.oto.music.constants.StreamBackend.CLASSIC
                                        co.oto.music.constants.StreamBackend.CLASSIC -> co.oto.music.constants.StreamBackend.INNERTUBEX
                                    }
                                )
                            }
                        )
                    )
                    add(
                        SettingsItem(
                            title = { Text(stringResource(R.string.experimental_force_playback_title)) },
                            highlightKey = "Force playback",
                            descriptionText = stringResource(R.string.experimental_force_playback_desc),
                            detail = stringResource(R.string.experimental_force_playback_detail),
                            icon = painterResource(R.drawable.play),
                            iconShape = androidx.compose.foundation.shape.CircleShape,
                            onClick = { onForcePlaybackChange(!forcePlayback) },
                            trailingContent = {
                                AppSwitch(checked = forcePlayback, onCheckedChange = onForcePlaybackChange)
                            }
                        )
                    )
                    add(
                        SettingsItem(
                            title = { Text(stringResource(R.string.experimental_simulate_fork_title)) },
                            highlightKey = "Pretend to be a fork",
                            descriptionText = stringResource(R.string.experimental_simulate_fork_desc),
                            icon = painterResource(R.drawable.lock),
                            iconShape = androidx.compose.foundation.shape.CircleShape,
                            onClick = { onSimulateForkChange(!simulateFork) },
                            trailingContent = {
                                AppSwitch(checked = simulateFork, onCheckedChange = onSimulateForkChange)
                            }
                        )
                    )
                    add(
                        SettingsItem(
                            title = { Text(stringResource(R.string.experimental_force_yt_blur_title)) },
                            highlightKey = "Force 1500 px YouTube blur",
                            descriptionText = stringResource(R.string.experimental_force_yt_blur_desc),
                            icon = painterResource(R.drawable.tune),
                            iconShape = androidx.compose.foundation.shape.CircleShape,
                            onClick = { onForceYtBackdropBlur1500Change(!forceYtBackdropBlur1500) },
                            trailingContent = {
                                AppSwitch(
                                    checked = forceYtBackdropBlur1500,
                                    onCheckedChange = onForceYtBackdropBlur1500Change,
                                )
                            }
                        )
                    )
                    add(
                        SettingsItem(
                            title = { Text(stringResource(R.string.experimental_force_recap_title)) },
                            highlightKey = "Force show monthly recap",
                            descriptionText = stringResource(R.string.experimental_force_recap_desc),
                            detail = stringResource(R.string.experimental_force_recap_detail),
                            icon = painterResource(R.drawable.history),
                            iconShape = androidx.compose.foundation.shape.CircleShape,
                            onClick = { onForceRecapChange(!forceRecap) },
                            trailingContent = {
                                AppSwitch(
                                    checked = forceRecap,
                                    onCheckedChange = onForceRecapChange,
                                )
                            }
                        )
                    )
                    add(
                        SettingsItem(
                            title = { Text(stringResource(R.string.experimental_rewarp_title)) },
                            highlightKey = "Rewarp",
                            descriptionText = stringResource(R.string.experimental_rewarp_desc),
                            detail = stringResource(R.string.experimental_rewarp_detail),
                            icon = painterResource(R.drawable.ic_mochy_mark),
                            iconShape = androidx.compose.foundation.shape.CircleShape,
                            onClick = { showRewarp = true },
                        )
                    )
                    add(
                        SettingsItem(
                            title = { Text(stringResource(R.string.experimental_big_disc_title)) },
                            highlightKey = "Big disc cover styles",
                            descriptionText = stringResource(R.string.experimental_big_disc_desc),
                            icon = painterResource(R.drawable.album),
                            iconShape = androidx.compose.foundation.shape.CircleShape,
                            onClick = { onShowBigDiscStylesChange(!showBigDiscStyles) },
                            trailingContent = {
                                AppSwitch(
                                    checked = showBigDiscStyles,
                                    onCheckedChange = onShowBigDiscStylesChange,
                                )
                            }
                        )
                    )
                    add(
                        SettingsItem(
                            title = { Text(stringResource(R.string.experimental_music_haptics_title)) },
                            highlightKey = "Music haptics",
                            descriptionText = stringResource(R.string.experimental_music_haptics_desc),
                            icon = painterResource(R.drawable.music_note),
                            iconShape = androidx.compose.foundation.shape.CircleShape,
                            onClick = { onMusicHapticsEnabledChange(!musicHapticsEnabled) },
                            trailingContent = {
                                AppSwitch(checked = musicHapticsEnabled, onCheckedChange = onMusicHapticsEnabledChange)
                            }
                        )
                    )
                    add(
                        SettingsItem(
                            title = { Text(stringResource(R.string.experimental_haptic_sensitivity_title)) },
                            description = {
                                Text(
                                    when (musicHapticsSensitivity) {
                                        HapticSensitivity.LOW -> stringResource(R.string.experimental_haptic_sensitivity_low)
                                        HapticSensitivity.MEDIUM -> stringResource(R.string.experimental_haptic_sensitivity_medium)
                                        HapticSensitivity.HIGH -> stringResource(R.string.experimental_haptic_sensitivity_high)
                                    }
                                )
                            },
                            icon = painterResource(R.drawable.sliders),
                            iconShape = androidx.compose.foundation.shape.CircleShape,
                            enabled = musicHapticsEnabled,
                            onClick = {
                                onMusicHapticsSensitivityChange(
                                    when (musicHapticsSensitivity) {
                                        HapticSensitivity.LOW -> HapticSensitivity.MEDIUM
                                        HapticSensitivity.MEDIUM -> HapticSensitivity.HIGH
                                        HapticSensitivity.HIGH -> HapticSensitivity.LOW
                                    }
                                )
                            }
                        )
                    )
                    add(
                        SettingsItem(
                            title = { Text(stringResource(R.string.experimental_haptic_focus_title)) },
                            description = {
                                Text(
                                    when (hapticFocus) {
                                        HapticFocus.BALANCE -> stringResource(R.string.experimental_haptic_focus_balance)
                                        HapticFocus.VOCAL -> stringResource(R.string.experimental_haptic_focus_vocal)
                                        HapticFocus.VIBE -> stringResource(R.string.experimental_haptic_focus_vibe)
                                        HapticFocus.BASS -> stringResource(R.string.experimental_haptic_focus_bass)
                                    }
                                )
                            },
                            icon = painterResource(R.drawable.equalizer),
                            iconShape = androidx.compose.foundation.shape.CircleShape,
                            enabled = musicHapticsEnabled,
                            onClick = {
                                onHapticFocusChange(
                                    when (hapticFocus) {
                                        HapticFocus.BALANCE -> HapticFocus.VOCAL
                                        HapticFocus.VOCAL -> HapticFocus.VIBE
                                        HapticFocus.VIBE -> HapticFocus.BASS
                                        HapticFocus.BASS -> HapticFocus.BALANCE
                                    }
                                )
                            }
                        )
                    )
                    add(
                        SettingsItem(
                            title = { Text(stringResource(R.string.experimental_cipher_title)) },
                            highlightKey = "Cipher",
                            descriptionText = stringResource(R.string.experimental_cipher_desc),
                            icon = painterResource(R.drawable.key),
                            iconShape = androidx.compose.foundation.shape.CircleShape,
                            onClick = { navController.navigate("cipher_settings") }
                        )
                    )
                    add(
                        SettingsItem(
                            title = { Text(stringResource(R.string.experimental_playback_diagnostics_title)) },
                            highlightKey = "Playback diagnostics",
                            descriptionText = stringResource(R.string.experimental_playback_diagnostics_desc),
                            icon = painterResource(R.drawable.info),
                            iconShape = androidx.compose.foundation.shape.CircleShape,
                            onClick = { navController.navigate("playback_diagnostics") }
                        )
                    )
                    add(
                        SettingsItem(
                            title = { Text(stringResource(R.string.experimental_repeat_setup_title)) },
                            highlightKey = "Repeat initial setup",
                            descriptionText = stringResource(R.string.experimental_repeat_setup_desc),
                            icon = painterResource(R.drawable.restore),
                            iconShape = androidx.compose.foundation.shape.CircleShape,
                            onClick = {
                                coroutineScope.launch {
                                    context.dataStore.updateData { prefs ->
                                        prefs.toMutablePreferences().apply {
                                            set(SetupCompletedKey, false)
                                        }
                                    }
                                }
                            }
                        )
                    )
                }
            )
    }

    if (showRewarp) {
        co.oto.music.ui.screens.recap.RewarpStoryHost(onClosed = { showRewarp = false }, anytime = true)
    }
}
