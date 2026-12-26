package com.macedonga.visor.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.macedonga.visor.core.design.Visor
import com.macedonga.visor.res.*
import com.macedonga.visor.res.Res
import com.macedonga.visor.ui.VisorIcons
import com.macedonga.visor.ui.stringResource
import kotlinx.coroutines.flow.StateFlow

/** One thing Visor asks of the phone, as the phone reads it now: [steps] says how to unblock it where the phone blocks it. */
class AccessRow(val id: String, val title: String, val why: String, val granted: Boolean, val steps: String? = null)

/** The keys of the person's own Spotify app, kept by the phone. */
interface SpotifyKeys {
    var clientId: String
    var clientSecret: String
}

/** The sign-in to TIDAL: [problem] is why the last one failed. */
data class TidalState(val signedIn: Boolean = false, val busy: Boolean = false, val problem: String? = null)

/** TIDAL through the person's own app there: its Client ID, the sign-in, and how the glasses are told about it. */
interface TidalAccount {
    var clientId: String
    var asSpotify: Boolean
    val redirect: String
    val state: StateFlow<TidalState>

    fun signIn()
    fun signOut()
}

/** Everything Visor asks of the phone, in one place: what is given, why each is wanted, one tap for the rest. */
@Composable
fun PhoneAccessPage(needs: List<AccessRow>, onAllow: (AccessRow) -> Unit, spotify: SpotifyKeys, tidal: TidalAccount? = null) {
    var sheet by remember { mutableStateOf<String?>(null) }

    SettingsPage(stringResource(Res.string.topic_phone), light = 0.35f) {
        item(key = "needs") {
            Rows(
                *needs.map { need ->
                    @Composable {
                        RowFrame(need.title, onClick = null, sub = if (need.granted) null else need.steps?.let { "${need.why}\n$it" } ?: need.why) {
                            if (need.granted) {
                                Icon(VisorIcons.Check, stringResource(Res.string.access_allowed), Modifier.padding(start = 12.dp).size(20.dp), tint = Visor.colors.textSecondary)
                            } else {
                                ActionPill(stringResource(Res.string.allow), { onAllow(need) }, modifier = Modifier.padding(start = 12.dp))
                            }
                        }
                    }
                }.toTypedArray(),
            )
        }
        item(key = "spotify") {
            val id = remember(sheet) { spotify.clientId }
            val secret = remember(sheet) { spotify.clientSecret }
            Column {
                SectionLabel(stringResource(Res.string.spotify_title))
                Rows(
                    { ValueRow(stringResource(Res.string.spotify_client_id), id.ifEmpty { null }, onClick = { sheet = "id" }) },
                    { ValueRow(stringResource(Res.string.spotify_client_secret), if (secret.isEmpty()) null else "••••••", onClick = { sheet = "secret" }) },
                )
            }
        }
        if (tidal != null) item(key = "tidal") { TidalRows(tidal, sheet) { sheet = "tidal" } }
    }

    when (sheet) {
        "tidal" -> if (tidal != null) TextSheet(
            stringResource(Res.string.spotify_client_id), tidal.clientId,
            onSave = { tidal.clientId = it }, onDismiss = { sheet = null },
        )
        "id" -> TextSheet(
            stringResource(Res.string.spotify_client_id), spotify.clientId,
            onSave = { spotify.clientId = it }, onDismiss = { sheet = null },
        )
        "secret" -> TextSheet(
            stringResource(Res.string.spotify_client_secret), spotify.clientSecret,
            onSave = { spotify.clientSecret = it }, onDismiss = { sheet = null },
            secret = true, keyboard = KeyboardType.Password,
        )
    }
}

@Composable
private fun TidalRows(tidal: TidalAccount, sheet: String?, onClientId: () -> Unit) {
    val state by tidal.state.collectAsState()
    val id = remember(sheet) { tidal.clientId }
    var asSpotify by remember { mutableStateOf(tidal.asSpotify) }
    Column {
        SectionLabel(stringResource(Res.string.tidal_title))
        Rows(
            { ValueRow(stringResource(Res.string.spotify_client_id), id.ifEmpty { null }, onClick = onClientId) },
            if (id.isEmpty()) null else {
                {
                    RowFrame(stringResource(Res.string.tidal_account), onClick = null, sub = state.problem) {
                        ActionPill(
                            stringResource(
                                when {
                                    state.busy -> Res.string.tidal_waiting
                                    state.signedIn -> Res.string.tidal_sign_out
                                    else -> Res.string.tidal_sign_in
                                },
                            ),
                            { if (state.signedIn) tidal.signOut() else tidal.signIn() },
                            modifier = Modifier.padding(start = 12.dp), quiet = state.signedIn || state.busy,
                        )
                    }
                }
            },
            if (!state.signedIn) null else {
                {
                    ToggleRow(
                        stringResource(Res.string.tidal_as_spotify), asSpotify,
                        { on ->
                            asSpotify = on
                            tidal.asSpotify = on
                        },
                        sub = stringResource(Res.string.tidal_as_spotify_why),
                    )
                }
            },
        )
        if (!state.signedIn) Footnote(stringResource(Res.string.tidal_how, tidal.redirect))
    }
}
