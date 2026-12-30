package com.letstv.app.di

import android.content.Context
import com.letstv.app.data.cast.CastController
import com.letstv.app.data.local.AppStorage
import com.letstv.app.data.local.BackupManager
import com.letstv.app.data.local.PlayerPreferences
import com.letstv.app.data.local.RecordingPreferences
import com.letstv.app.data.recording.RecordingManager
import com.letstv.app.data.remote.InMemoryCookieJar
import com.letstv.app.data.remote.M3uParser
import com.letstv.app.data.remote.PlaylistLoader
import com.letstv.app.data.remote.StalkerClient
import com.letstv.app.data.remote.XmltvParser
import com.letstv.app.data.remote.XtreamClient
import com.letstv.app.data.repository.EpgRepository
import com.letstv.app.data.repository.PlaylistRepository
import com.letstv.app.ui.components.LogoCache
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Manual dependency graph. One process-wide instance, initialised from Application.onCreate().
 * No annotation processing, no reflection — the whole graph is visible in one file.
 */
object AppModule {

    private lateinit var appContext: Context
    private lateinit var httpClient: OkHttpClient
    private lateinit var loader: PlaylistLoader

    lateinit var playlists: PlaylistRepository
        private set
    lateinit var epg: EpgRepository
        private set

    lateinit var playerPreferences: PlayerPreferences
        private set
    lateinit var recordingPreferences: RecordingPreferences
        private set
    lateinit var backup: BackupManager
        private set
    lateinit var recordings: RecordingManager
        private set

    @Synchronized
    fun init(context: Context) {
        if (::playlists.isInitialized) return
        appContext = context.applicationContext
        AppStorage.init(appContext)
        LogoCache.register()
        playerPreferences = PlayerPreferences(appContext)
        recordingPreferences = RecordingPreferences(appContext)

        httpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(45, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .cookieJar(InMemoryCookieJar())
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        loader = PlaylistLoader(appContext, httpClient)
        val m3uParser = M3uParser()
        val xmltvParser = XmltvParser()
        val xtreamClient = XtreamClient(loader)
        val stalkerClient = StalkerClient(loader)

        val epgRepository = EpgRepository(loader, xmltvParser, stalkerClient)
        epg = epgRepository
        playlists = PlaylistRepository(loader, m3uParser, xtreamClient, stalkerClient, epgRepository)
        val recordingManager = RecordingManager(appContext, recordingPreferences)
        recordings = recordingManager
        recordingManager.initialize()
        backup = BackupManager(appContext, epg, playerPreferences, recordingPreferences, recordingManager)
    }

    fun context(): Context = appContext

    fun httpClient(): OkHttpClient = httpClient

    private var castController: CastController? = null

    @Synchronized
    fun cast(): CastController = castController ?: CastController(appContext, httpClient).also {
        castController = it
    }
}
