package com.deniscerri.ytdl

import android.app.Application
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.Looper
import android.webkit.WebView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.preference.PreferenceManager
import com.deniscerri.ytdl.core.RuntimeManager
import com.deniscerri.ytdl.core.models.ExecuteException
import com.deniscerri.ytdl.database.DBManager
import com.deniscerri.ytdl.database.repository.ObserveSourcesRepository
import com.deniscerri.ytdl.services.BgUtilsPoTokenGeneratorService
import com.deniscerri.ytdl.util.ApkInstallUtil
import com.deniscerri.ytdl.util.BgUtilsPoTokenGeneratorUtil
import com.deniscerri.ytdl.util.Extensions.hasReachedEnd
import com.deniscerri.ytdl.util.FileUtil
import com.deniscerri.ytdl.util.FormatUtil
import com.deniscerri.ytdl.util.NotificationUtil
import com.deniscerri.ytdl.util.ObserveAlarmScheduler
import com.deniscerri.ytdl.util.ThemeUtil
import com.squareup.picasso.OkHttp3Downloader
import com.squareup.picasso.Picasso
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Cache
import okhttp3.OkHttpClient
import java.io.File


class App : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        initPicasso()

        val sharedPreferences =  PreferenceManager.getDefaultSharedPreferences(this@App)
        setDefaultValues()
        ThemeUtil.init(this)

        val processName = getProcessNameImpl()
        if (processName.endsWith(":incognito_process") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WebView.setDataDirectorySuffix("incognito_store")
            return
        }

        try {
            FileUtil.migrateLegacyDefaultFolders(this)
            // v1.2.0 branding: v1.1.0 persisted the old default accent ("blue")
            // on first run, so existing installs would never see the brand
            // color. Move that one value to the brand accent once; the user
            // can still pick blue again in settings afterwards.
            if (!sharedPreferences.getBoolean("branding_v120_migrated", false)) {
                sharedPreferences.edit(commit = true) {
                    if (sharedPreferences.getString("theme_accent", null) == "blue") {
                        putString("theme_accent", "purple")
                    }
                    putBoolean("branding_v120_migrated", true)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        migrateDefaultAudioFormat(sharedPreferences)

        applicationScope = CoroutineScope(SupervisorJob())
        applicationScope.launch((Dispatchers.IO)) {
            try {
                createNotificationChannels()
                initLibraries()

                val appVer = sharedPreferences.getString("version", "")!!
                if(appVer.isEmpty() || appVer != BuildConfig.VERSION_NAME){
                    sharedPreferences.edit(commit = true){
                        putString("version", BuildConfig.VERSION_NAME)
                    }
                }

                val db = DBManager.getInstance(this@App)
                val scheduler = ObserveAlarmScheduler(this@App)
                db.observeSourcesDao.getAllSources()
                    .filter { it.status == ObserveSourcesRepository.SourceStatus.ACTIVE && !it.hasReachedEnd() }
                    .forEach { scheduler.schedule(it) }         // idempotent: FLAG_UPDATE_CURRENT updates in place

            }catch (e: Exception){
                Looper.prepare().runCatching {
                    Toast.makeText(this@App, e.message, Toast.LENGTH_SHORT).show()
                }
                e.printStackTrace()
            }
        }
    }
    @Throws(ExecuteException::class)
    private fun initLibraries() {
        RuntimeManager.getInstance().init(this)
    }

    private fun setDefaultValues(){
        val SPL = 1
        val sp = PreferenceManager.getDefaultSharedPreferences(this)
        if (sp.getInt("spl", 0) != SPL) {
            PreferenceManager.setDefaultValues(this, R.xml.root_preferences, true)
            PreferenceManager.setDefaultValues(this, R.xml.downloading_preferences, true)
            PreferenceManager.setDefaultValues(this, R.xml.general_preferences, true)
            PreferenceManager.setDefaultValues(this, R.xml.processing_preferences, true)
            PreferenceManager.setDefaultValues(this, R.xml.folders_preference, true)
            PreferenceManager.setDefaultValues(this, R.xml.updating_preferences, true)
            PreferenceManager.setDefaultValues(this, R.xml.ytdlp_update_preferences, true)
            PreferenceManager.setDefaultValues(this, R.xml.gallerydl_update_preferences, true)
            PreferenceManager.setDefaultValues(this, R.xml.app_update_preferences, true)
            PreferenceManager.setDefaultValues(this, R.xml.advanced_preferences, true)
            sp.edit().putInt("spl", SPL).apply()
        }

    }

    /**
     * v1.3.0 makes mp3 the default music format. Up to v1.2.0 the old default ("", the original file) was
     * stored on first run by [setDefaultValues], so it can't be told apart from picking "Original" by hand:
     * both move to mp3, once. Any other format stays, and picking "Original" again afterwards sticks.
     */
    private fun migrateDefaultAudioFormat(sharedPreferences: SharedPreferences) {
        if (sharedPreferences.getBoolean("audio_format_v130_migrated", false)) return
        sharedPreferences.edit(commit = true) {
            if (sharedPreferences.getString("audio_format", "") in listOf("", "Default")) {
                putString("audio_format", FormatUtil.DEFAULT_AUDIO_FORMAT)
            }
            putBoolean("audio_format_v130_migrated", true)
        }
    }

    private fun createNotificationChannels() {
        val notificationUtil = NotificationUtil(this)
        notificationUtil.createNotificationChannel()
    }

    private fun initPicasso() {
        // hosts like Wikimedia answer 403 to okhttp's generic User-Agent, which blanks gallery previews
        val userAgent = "SNSDownloader/${BuildConfig.VERSION_NAME}"
        val client = OkHttpClient.Builder()
            .cache(Cache(File(cacheDir, "picasso-cache"), 50L * 1024 * 1024))
            .addInterceptor { chain ->
                val req = chain.request().newBuilder().header("User-Agent", userAgent)
                if (chain.request().url.host.endsWith("pximg.net")) req.header("Referer", "https://www.pixiv.net/")
                chain.proceed(req.build())
            }
            .build()
        runCatching { Picasso.setSingletonInstance(Picasso.Builder(this).downloader(OkHttp3Downloader(client)).build()) }
    }

    private fun getProcessNameImpl() : String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            getProcessName()
        } else {
            packageName
        }
    }

    companion object {
        private const val TAG = "App"
        private lateinit var applicationScope: CoroutineScope
        lateinit var instance: App
    }
}