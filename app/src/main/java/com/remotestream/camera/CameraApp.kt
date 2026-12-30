package com.remotestream.camera

import android.app.Application
import com.remotestream.camera.service.StreamSessionManager
import org.webrtc.PeerConnectionFactory

class CameraApp : Application() {

    val sessionManager: StreamSessionManager by lazy {
        StreamSessionManager(this)
    }

    val webRtcInitialized: Unit by lazy {
        val initOptions = PeerConnectionFactory.InitializationOptions.builder(this)
            .setEnableInternalTracer(false)
            .createInitializationOptions()
        PeerConnectionFactory.initialize(initOptions)
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    companion object {
        lateinit var instance: CameraApp
            private set
    }
}
