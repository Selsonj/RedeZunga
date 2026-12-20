package com.example

import android.app.Application
import com.example.runtime.ZungaRuntime

class ZungaApplication : Application() {
    val runtime: ZungaRuntime by lazy { ZungaRuntime(this) }
}
