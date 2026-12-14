package com.hinge.office

import android.app.Application

class HingeApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        if (android.os.Build.VERSION.SDK_INT >= 34) HingeStandby.listen(this)
    }
}
