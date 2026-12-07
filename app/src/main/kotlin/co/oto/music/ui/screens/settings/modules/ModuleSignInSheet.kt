// a module's sign-in in a sheet over its page: the library import's own browser bar, web view and apple scripts

package co.oto.music.ui.screens.settings.modules

import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import co.oto.music.R
import co.oto.music.importer.account.AccountService
import co.oto.music.module.AccountState
import co.oto.music.module.OtoModule
import co.oto.music.module.ServiceHeaders
import co.oto.music.module.ServiceIds
import co.oto.music.modules.security.ModuleUrlGuard
import co.oto.music.ui.component.PopupSheetState
import co.oto.music.ui.screens.settings.importsync.CaptureWebContent
import co.oto.music.ui.screens.settings.importsync.onSignInTick
import co.oto.music.ui.screens.settings.importsync.showBrowserSignInSheet
import co.oto.music.ui.screens.settings.importsync.spotifySignedInCookie
import co.oto.music.ui.screens.setup.onboarding.ProviderSquircle
import co.oto.music.viewmodels.ModulesViewModel

// domains belonging to mochy's own logins that a third-party module can't hijack via shared webview cookies
private val ProtectedSignInHosts = setOf(
    "google.com", "youtube.com", "googleapis.com", "discord.com", "discordapp.com",
    "spotify.com", "dropbox.com", "onedrive.live.com", "live.com", "microsoftonline.com",
    "last.fm", "libre.fm", "listenbrainz.org", "musicbrainz.org", "mochy-module-feed.mochyy.workers.dev",
)

private fun isAllowedSignInUrl(url: String, builtIn: Boolean): Boolean {
    if (!url.startsWith("https://", ignoreCase = true)) return false
    if (!ModuleUrlGuard.isSafeRemoteUrl(url)) return false
    if (builtIn) return true
    val host = runCatching { java.net.URI(url).host?.lowercase()?.trimEnd('.') }.getOrNull() ?: return false
    return ProtectedSignInHosts.none { blocked -> host == blocked || host.endsWith(".$blocked") }
}

/** opens the module's sign-in; [onDone] hears how it went once the account is in, the sheet closes itself */
fun PopupSheetState.showModuleSignInSheet(module: OtoModule, viewModel: ModulesViewModel, onDone: (AccountState) -> Unit) {
    val spec = module.signIn ?: return
    val id = module.info.id
    val builtIn = id == ServiceIds.APPLE_MUSIC || id == ServiceIds.SPOTIFY
    if (!isAllowedSignInUrl(spec.startUrl, builtIn) || spec.sessionOrigins.any { !isAllowedSignInUrl(it, builtIn) }) {
        onDone(AccountState.Expired("lol nice try"))
        return
    }
    val importService = when (id) {
        ServiceIds.APPLE_MUSIC -> AccountService.APPLE_MUSIC
        ServiceIds.SPOTIFY -> AccountService.SPOTIFY
        else -> null
    }
    showBrowserSignInSheet(
        title = { stringResource(R.string.module_sign_in_to, module.info.name) },
        icon = {
            if (importService != null) ProviderSquircle(importService, size = 38.dp) else ModuleLogo(id, module.info.name, size = 38)
        },
        startUrl = spec.startUrl,
    ) { onUrlChange, close, modifier ->
        val finish: (AccountState) -> Unit = { state ->
            close()
            onDone(state)
        }
        DisposableEffect(Unit) {
            viewModel.resetSignIn()
            onDispose { }
        }
        CaptureWebContent(
            startUrl = spec.startUrl,
            playerOrigins = spec.sessionOrigins,
            apiHosts = importService?.apiHosts.orEmpty(),
            desktopSite = spec.desktopSite,
            onHeader = { name, value, at -> viewModel.onSignInHeader(id, name, value, at, finish) },
            onTick = { view ->
                importService?.onSignInTick(
                    view,
                    onApplePageProbe = { viewModel.onApplePageProbe(id, it, finish) },
                    onCookies = { viewModel.onAppleCookies(id, it, finish) },
                )
                if (id == ServiceIds.SPOTIFY) {
                    spotifySignedInCookie()?.let { spDc ->
                        viewModel.onSignInHeader(id, ServiceHeaders.SPOTIFY_COOKIE, spDc, "https://open.spotify.com/", finish)
                    }
                }
            },
            onExit = close,
            onUrlChange = onUrlChange,
            modifier = modifier,
        )
    }
}
