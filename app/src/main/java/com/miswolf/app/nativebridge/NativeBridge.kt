package com.miswolf.app.nativebridge

import java.nio.ByteBuffer

object NativeBridge {
    init {
        System.loadLibrary("miswolf_native")
    }

    @JvmStatic
    external fun nativeGetFormatVersion(): Int

    @JvmStatic
    external fun nativeGetDspAlgoVersion(): Int

    @JvmStatic
    external fun nativeVerifyDirectBufferV2(
        directBuf: ByteBuffer,
        length: Int,
        expectedSourceMask: Int,
        verifyCrc32: Boolean,
    ): Int
}
