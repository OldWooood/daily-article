package com.deatrg.dailyarticle

import android.app.Application
import android.content.Context
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import com.deatrg.dailyarticle.data.Http
import java.io.File

/**
 * 应用入口：进程启动第一时间安装 OkHttp 磁盘缓存（早于任何 Activity/ViewModel 请求，
 * 消除“安装缓存”与“首次请求”的时序耦合）。
 *
 * 同时作为 Coil 的 [SingletonImageLoader.Factory]：图片与文本请求共用 [Http.sharedClient]
 * 的连接池、磁盘缓存与拦截器，避免两套独立缓存和默认 UA 被源站防盗链拦截。
 */
class DailyArticleApp : Application(), SingletonImageLoader.Factory {

    override fun onCreate() {
        super.onCreate()
        Http.installCache(File(cacheDir, "http"))
    }

    override fun newImageLoader(context: Context): ImageLoader {
        return ImageLoader.Builder(context.applicationContext)
            .components { add(OkHttpNetworkFetcherFactory(callFactory = { Http.sharedClient() })) }
            .crossfade(true)
            .build()
    }
}
