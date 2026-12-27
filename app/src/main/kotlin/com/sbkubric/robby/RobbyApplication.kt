package com.sbkubric.robby

import android.app.Application
import android.content.Context
import com.sbkubric.robby.applets.module.ModuleTuning

open class RobbyApplication : Application() {

    lateinit var container: AppContainer
        private set

    protected open val moduleTuning: ModuleTuning get() = ModuleTuning.Standard

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this, moduleTuning)
        container.scheduleAlarms.follow(container.appScope)
    }
}

val Context.appContainer: AppContainer
    get() = (applicationContext as RobbyApplication).container
