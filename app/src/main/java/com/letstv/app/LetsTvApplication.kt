package com.letstv.app

import android.app.Application
import com.letstv.app.di.AppModule

class LetsTvApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AppModule.init(this)
    }
}
