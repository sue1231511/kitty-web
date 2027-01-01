package app.kitty.device

object NativeBle {
    init { System.loadLibrary("otter_ble") }

    external fun connect(address: String): String
    external fun stop(): String
    external fun disconnect(): String
    external fun status(): String
    external fun listen(port: String): String
    external fun unlisten(): String
    external fun intiface(): String
}
