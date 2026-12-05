package com.felcast.common

/**
 * Constantes du protocole Android Open Accessory.
 *
 * Le projecteur est l'hote USB : il bascule le telephone en mode accessoire,
 * ce qui expose de part et d'autre un tuyau bulk bidirectionnel.
 *
 * Les chaines MANUFACTURER / MODEL / VERSION doivent correspondre exactement
 * a res/xml/accessory_filter.xml cote emetteur, sinon le lancement automatique
 * de l'app au branchement ne se declenche pas.
 */
object Aoa {
    const val GOOGLE_VID = 0x18D1

    const val PID_ACCESSORY = 0x2D00
    const val PID_ACCESSORY_ADB = 0x2D01
    const val PID_AUDIO = 0x2D02
    const val PID_AUDIO_ADB = 0x2D03
    const val PID_ACCESSORY_AUDIO = 0x2D04
    const val PID_ACCESSORY_AUDIO_ADB = 0x2D05

    const val REQ_GET_PROTOCOL = 51
    const val REQ_SEND_STRING = 52
    const val REQ_START = 53

    const val STR_MANUFACTURER = 0
    const val STR_MODEL = 1
    const val STR_DESCRIPTION = 2
    const val STR_VERSION = 3
    const val STR_URI = 4
    const val STR_SERIAL = 5

    const val MANUFACTURER = "Felcast"
    const val MODEL = "FelcastReceiver"
    const val DESCRIPTION = "Felcast USB Display"
    const val VERSION = "1.0"
    const val URI = "https://felcast.local"
    const val SERIAL = "0000000001"

    /** Vrai si l'appareil a deja bascule en mode accessoire. */
    fun isAccessoryMode(vendorId: Int, productId: Int): Boolean =
        vendorId == GOOGLE_VID && productId in PID_ACCESSORY..PID_ACCESSORY_AUDIO_ADB
}
