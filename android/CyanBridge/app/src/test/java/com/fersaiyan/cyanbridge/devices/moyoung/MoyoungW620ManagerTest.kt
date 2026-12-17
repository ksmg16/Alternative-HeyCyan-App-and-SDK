package com.fersaiyan.cyanbridge.devices.moyoung

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MoyoungW620ManagerTest {
    @Test
    fun `required AI dialogue audio decoder is on the runtime classpath`() {
        // Native initialization is device-specific. Check the exact vendor binary API
        // without loading JNI on the JVM test runner.
        val loader = MoyoungW620Manager::class.java.classLoader
        val decoder = Class.forName("com.jieli.jl_audio_decode.opus.OpusManager", false, loader)
        val callback = Class.forName("com.jieli.jl_audio_decode.callback.OnDecodeStreamCallback", false, loader)
        assertNotNull(decoder.getConstructor())
        assertNotNull(decoder.getMethod("isDecodeStream"))
        assertNotNull(decoder.getMethod("startDecodeStream", callback))
        assertNotNull(decoder.getMethod("writeAudioStream", ByteArray::class.java))
        assertNotNull(decoder.getMethod("stopDecodeStream"))
    }

    @Test
    fun `core sdk adapter initializes without optional ota components`() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        assertNotNull(MoyoungW620Manager.getInstance(context))
    }
}
