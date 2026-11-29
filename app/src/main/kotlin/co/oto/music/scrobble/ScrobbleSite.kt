package co.oto.music.scrobble

import androidx.datastore.preferences.core.Preferences
import co.oto.music.BuildConfig
import co.oto.music.constants.EnableLastFMScrobblingKey
import co.oto.music.constants.EnableLibreFmScrobblingKey
import co.oto.music.constants.EnableListenBrainzScrobblingKey
import co.oto.music.constants.LastFMSessionKey
import co.oto.music.constants.LastFMUsernameKey
import co.oto.music.constants.LibreFmSessionKey
import co.oto.music.constants.LibreFmUsernameKey
import co.oto.music.constants.ListenBrainzTokenKey
import co.oto.music.constants.ListenBrainzUsernameKey
import com.music.lastfm.Audioscrobbler

// the services oto scrobbles to, each carrying its settings keys, profile links and api client
enum class ScrobbleSite(
    val label: String,
    val sessionKey: Preferences.Key<String>,
    val usernameKey: Preferences.Key<String>,
    val enabledKey: Preferences.Key<Boolean>,
    val authMode: ScrobbleAuthMode,
    private val profilePage: String,
    val signUpUrl: String,
    val tokenUrl: String?,
    val backend: ScrobbleBackend,
) {
    LASTFM(
        label = "Last.fm",
        sessionKey = LastFMSessionKey,
        usernameKey = LastFMUsernameKey,
        enabledKey = EnableLastFMScrobblingKey,
        authMode = ScrobbleAuthMode.PASSWORD,
        profilePage = "https://www.last.fm/user/",
        signUpUrl = "https://www.last.fm/join",
        tokenUrl = null,
        backend = AudioscrobblerBackend(
            Audioscrobbler(
                apiRoot = "https://ws.audioscrobbler.com/2.0/",
                apiKey = BuildConfig.LASTFM_API_KEY,
                secret = BuildConfig.LASTFM_SECRET,
            ),
        ),
    ),
    LIBREFM(
        label = "Libre.fm",
        sessionKey = LibreFmSessionKey,
        usernameKey = LibreFmUsernameKey,
        enabledKey = EnableLibreFmScrobblingKey,
        authMode = ScrobbleAuthMode.PASSWORD,
        profilePage = "https://libre.fm/user/",
        signUpUrl = "https://libre.fm/register.php",
        tokenUrl = null,
        backend = AudioscrobblerBackend(
            Audioscrobbler(
                apiRoot = "https://libre.fm/2.0/",
                apiKey = BuildConfig.LIBREFM_API_KEY,
                secret = BuildConfig.LIBREFM_SECRET,
                signsInWithToken = true,
            ),
        ),
    ),
    LISTENBRAINZ(
        label = "ListenBrainz",
        sessionKey = ListenBrainzTokenKey,
        usernameKey = ListenBrainzUsernameKey,
        enabledKey = EnableListenBrainzScrobblingKey,
        authMode = ScrobbleAuthMode.TOKEN,
        profilePage = "https://listenbrainz.org/user/",
        signUpUrl = "https://listenbrainz.org/login/",
        tokenUrl = "https://listenbrainz.org/settings/",
        backend = ListenBrainzClient(),
    );

    fun profileUrl(username: String) = profilePage + username
}
