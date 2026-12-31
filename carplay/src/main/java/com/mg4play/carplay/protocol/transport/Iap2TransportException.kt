package com.mg4play.carplay.protocol.transport

import java.io.IOException

/** Typed transport exception for iAP2 control sessions over Bluetooth RFCOMM or AirPlay iAP tunnel. */
open class Iap2TransportException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause) {
    class TimedOut(message: String, cause: Throwable? = null) : Iap2TransportException(message, cause)
    class Closed(message: String, cause: Throwable? = null) : Iap2TransportException(message, cause)
}
