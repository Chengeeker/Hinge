package com.hinge.office

import android.app.Application

class HingeApplication : Application() {
    // Use only the manager's explicit authorization flow. Providers run before onCreate.
    init { rikka.shizuku.ShizukuProvider.disableAutomaticSuiInitialization() }

    override fun onCreate() {
        super.onCreate()
        if (android.os.Build.VERSION.SDK_INT >= 34) HingeStandby.listen(this)
    }
}
