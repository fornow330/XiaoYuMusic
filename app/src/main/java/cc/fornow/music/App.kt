package cc.fornow.music

import android.app.Application
import cc.fornow.music.data.Collect
import cc.fornow.music.data.LastPlay
import cc.fornow.music.data.MetaStore
import cc.fornow.music.data.PlayCount
import cc.fornow.music.data.Recent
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
        // 这个 scope 里跑的基本都是"延迟后落盘"（Collect / MetaStore 的合并写），
        // 真实磁盘写放在 Default（只有 CPU 核数个线程）上会和补全任务抢线程
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    override fun onCreate() {
        super.onCreate()
        self = this
        settings = Settings(this)
        MetaStore.init(this)
        Collect.init(this)
        Recent.init(this)
        LastPlay.init(this)
        PlayCount.init(this)
        cc.fornow.music.util.Covers.init(this)
        cc.fornow.music.util.Themer.load(this)
    }
}
