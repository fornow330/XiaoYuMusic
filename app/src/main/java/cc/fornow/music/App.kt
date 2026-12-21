package cc.fornow.music

import android.app.Application
import cc.fornow.music.data.Collect
import cc.fornow.music.data.MetaStore
import cc.fornow.music.data.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class App : Application() {

    companion object {
        lateinit var self: App
            private set
        lateinit var settings: Settings
            private set
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    override fun onCreate() {
        super.onCreate()
        self = this
        settings = Settings(this)
        MetaStore.init(this)
        Collect.init(this)
    }
}
