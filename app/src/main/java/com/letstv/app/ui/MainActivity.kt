package com.letstv.app.ui

import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.letstv.app.data.cast.CastVolumeGuard
import com.letstv.app.ui.screen.AddPlaylistScreen
import com.letstv.app.ui.screen.EpgManagerScreen
import com.letstv.app.ui.screen.GuideScreen
import com.letstv.app.ui.screen.HomeScreen
import com.letstv.app.ui.screen.PlayerScreen
import com.letstv.app.ui.screen.PlaylistDetailScreen
import com.letstv.app.ui.screen.RecordingSettingsScreen
import com.letstv.app.ui.screen.RecordingsScreen
import com.letstv.app.ui.screen.SettingsScreen
import com.letstv.app.ui.theme.LetsTvTheme

class MainActivity : ComponentActivity() {

    /**
     * While a Cast session is running the phone's volume rocker must not reach the receiver: the
     * Cast media session is disabled in `CastOptionsProvider` and these keys are consumed here
     * before the window or any remote-display volume provider can see them. Local playback is
     * stopped during a cast, so there is no local stream volume to adjust either.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (CastVolumeGuard.castActive && isVolumeKey(event.keyCode)) return true
        return super.dispatchKeyEvent(event)
    }

    private fun isVolumeKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
            keyCode == KeyEvent.KEYCODE_VOLUME_MUTE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        setContent {
            LetsTvTheme {
                LetsTvNavGraph()
            }
        }
    }
}

private object Routes {
    const val HOME = "home"
    const val ADD = "add"
    const val SETTINGS = "settings"
    const val RECORDING_SETTINGS = "recording-settings"
    const val RECORDINGS = "recordings"
    const val PLAYLIST = "playlist/{playlistId}"
    const val EPG = "epg/{playlistId}"
    const val GUIDE = "guide/{playlistId}"
    const val PLAYER = "player/{playlistId}/{channelId}"

    fun playlist(id: String) = "playlist/$id"
    fun epg(id: String) = "epg/$id"
    fun guide(id: String) = "guide/$id"
    fun player(playlistId: String, channelId: String) = "player/$playlistId/$channelId"
}

@Composable
fun LetsTvNavGraph() {
    val nav = rememberNavController()

    NavHost(navController = nav, startDestination = Routes.HOME) {
        composable(Routes.HOME) {
            HomeScreen(
                onOpenPlaylist = { id -> nav.navigate(Routes.playlist(id)) },
                onAddPlaylist = { nav.navigate(Routes.ADD) },
                onSettings = { nav.navigate(Routes.SETTINGS) },
            )
        }

        composable(Routes.ADD) {
            AddPlaylistScreen(
                onBack = { nav.popBackStack() },
                onCreated = { id ->
                    nav.popBackStack()
                    nav.navigate(Routes.playlist(id))
                },
            )
        }

        composable(
            route = Routes.PLAYLIST,
            arguments = listOf(navArgument("playlistId") { type = NavType.StringType }),
        ) { entry ->
            val playlistId = entry.arguments?.getString("playlistId").orEmpty()
            PlaylistDetailScreen(
                playlistId = playlistId,
                onBack = { nav.popBackStack() },
                onPlay = { channelId -> nav.navigate(Routes.player(playlistId, channelId)) },
                onGuide = { nav.navigate(Routes.guide(playlistId)) },
                onEpgSources = { nav.navigate(Routes.epg(playlistId)) },
            )
        }

        composable(
            route = Routes.EPG,
            arguments = listOf(navArgument("playlistId") { type = NavType.StringType }),
        ) { entry ->
            val playlistId = entry.arguments?.getString("playlistId").orEmpty()
            EpgManagerScreen(
                playlistId = playlistId,
                onBack = { nav.popBackStack() },
            )
        }

        composable(
            route = Routes.GUIDE,
            arguments = listOf(navArgument("playlistId") { type = NavType.StringType }),
        ) { entry ->
            val playlistId = entry.arguments?.getString("playlistId").orEmpty()
            GuideScreen(
                playlistId = playlistId,
                onBack = { nav.popBackStack() },
                onPlay = { channelId -> nav.navigate(Routes.player(playlistId, channelId)) },
            )
        }

        composable(
            route = Routes.PLAYER,
            arguments = listOf(
                navArgument("playlistId") { type = NavType.StringType },
                navArgument("channelId") { type = NavType.StringType },
            ),
        ) { entry ->
            PlayerScreen(
                playlistId = entry.arguments?.getString("playlistId").orEmpty(),
                channelId = entry.arguments?.getString("channelId").orEmpty(),
                onBack = { nav.popBackStack() },
            )
        }

        composable(Routes.SETTINGS) {
            SettingsScreen(
                onBack = { nav.popBackStack() },
                onRecordingOptions = { nav.navigate(Routes.RECORDING_SETTINGS) },
            )
        }

        composable(Routes.RECORDING_SETTINGS) {
            RecordingSettingsScreen(
                onBack = { nav.popBackStack() },
                onShowRecordings = { nav.navigate(Routes.RECORDINGS) },
            )
        }

        composable(Routes.RECORDINGS) {
            RecordingsScreen(onBack = { nav.popBackStack() })
        }
    }
}
