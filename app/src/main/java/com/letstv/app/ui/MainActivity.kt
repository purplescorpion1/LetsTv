package com.letstv.app.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import com.letstv.app.di.AppModule
import com.letstv.app.ui.screen.AboutAppScreen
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
import com.letstv.app.ui.tv.TvApp
import com.letstv.app.ui.tv.TvBackBus
import com.letstv.app.ui.tv.isTelevision

class MainActivity : ComponentActivity() {

    /** TV devices get the remote-first layout; phones/tablets keep the mobile layout untouched. */
    private val tvMode: Boolean by lazy(LazyThreadSafetyMode.NONE) { isTelevision() }
    private val tvBackHandler = Handler(Looper.getMainLooper())
    private var tvBackDown = false
    private var tvBackLongFired = false
    private val tvBackLongRunnable = Runnable {
        if (tvBackDown) {
            tvBackLongFired = true
            TvBackBus.handler?.invoke(true)
        }
    }

    private fun resetTvBack() {
        tvBackHandler.removeCallbacks(tvBackLongRunnable)
        tvBackDown = false
        tvBackLongFired = false
    }

    override fun onDestroy() {
        resetTvBack()
        super.onDestroy()
    }

    /**
     * While a Cast session is running the phone's volume rocker must not reach the receiver: the
     * Cast media session is disabled in `CastOptionsProvider` and these keys are consumed here
     * before the window or any remote-display volume provider can see them. Local playback is
     * stopped during a cast, so there is no local stream volume to adjust either.
     *
     * On Android TV the Back key is tracked here so the TV layout can distinguish a short tap
     * from a two-second hold: short Back closes one overlay/panel layer, while holding Back for
     * two seconds stops a fullscreen stream (or opens it / leaves to home on the guide).
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (tvMode) {
            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> {
                        if (event.repeatCount == 0 && !tvBackDown) {
                            tvBackDown = true
                            tvBackLongFired = false
                            tvBackHandler.removeCallbacks(tvBackLongRunnable)
                            tvBackHandler.postDelayed(tvBackLongRunnable, TV_LONG_PRESS_MS)
                        }
                        return true
                    }

                    KeyEvent.ACTION_UP -> {
                        tvBackHandler.removeCallbacks(tvBackLongRunnable)
                        tvBackDown = false
                        val longAlreadyFired = tvBackLongFired
                        tvBackLongFired = false
                        if (!longAlreadyFired) {
                            val handled = TvBackBus.handler?.invoke(false) ?: false
                            if (!handled) {
                                runCatching { onBackPressedDispatcher.onBackPressed() }
                            }
                        }
                        return true
                    }
                }
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        if (CastVolumeGuard.castActive && isVolumeKey(event.keyCode)) return true
        return super.dispatchKeyEvent(event)
    }

    private fun isVolumeKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
            keyCode == KeyEvent.KEYCODE_VOLUME_MUTE

    override fun onResume() {
        super.onResume()
        // Revoking the exact-alarm permission deletes the app's alarms without a broadcast, and a
        // grant arrives while the app may be in the background. Re-arming here (and in
        // RecordingBootReceiver) keeps pending recordings armed in both directions.
        runCatching { AppModule.recordings.rescheduleAlarms() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        setContent {
            LetsTvTheme {
                if (tvMode) TvApp() else LetsTvNavGraph()
            }
        }
    }

    private companion object {
        const val TV_LONG_PRESS_MS = 2_000L
    }
}

private object Routes {
    const val HOME = "home"
    const val ADD = "add"
    const val SETTINGS = "settings"
    const val ABOUT_APP = "about-app"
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
                onAboutApp = { nav.navigate(Routes.ABOUT_APP) },
            )
        }

        composable(Routes.ABOUT_APP) {
            AboutAppScreen(onBack = { nav.popBackStack() })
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
