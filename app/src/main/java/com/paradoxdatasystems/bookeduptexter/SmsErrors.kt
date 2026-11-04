package com.paradoxdatasystems.bookeduptexter

/**
 * Plain-English text for SmsManager "sent" result codes. These strings are shown to the
 * owner in the app and sent to the server in the report, so keep them short and friendly.
 *
 * Codes are written as numbers (they are the public SmsManager.RESULT_* values) so this
 * file has no Android dependency and can be unit tested.
 */
object SmsErrors {
    const val RESULT_OK = -1 // Activity.RESULT_OK

    // Errors that don't come from Android's result code.
    const val NO_CONFIRMATION = "The phone never confirmed this text was sent"
    const val NO_PERMISSION = "Texting permission is off on the phone — turn it back on in BookedUp Texting"
    const val BAD_MESSAGE = "Missing phone number or message"
    const val COULD_NOT_START = "The phone couldn't start sending this text"
    const val PAUSED = "Not sent — sending was paused on the phone"

    fun describe(code: Int): String {
        val msg = when (code) {
            RESULT_OK -> return "Sent"
            1, 124 -> "The phone couldn't send this text"                     // GENERIC_FAILURE, RIL_GENERIC_ERROR
            2 -> "The phone's cell signal is off (airplane mode?)"             // RADIO_OFF
            3 -> "The text couldn't be prepared for sending"                   // NULL_PDU
            4 -> "No cell service"                                             // NO_SERVICE
            5, 106 -> "Android paused texting because many texts went out quickly — " +
                "check the phone for an \"Allow\" message"                     // LIMIT_EXCEEDED, RIL_REQUEST_RATE_LIMITED
            6 -> "Blocked by the phone's Fixed Dialing Numbers setting"        // FDN_CHECK_FAILURE
            7, 8 -> "Texts to short codes aren't allowed"                      // SHORT_CODE_NOT/NEVER_ALLOWED
            9, 100, 116 -> "The phone's cell connection wasn't ready"          // RADIO_NOT_AVAILABLE, RIL_RADIO_NOT_AVAILABLE, RIL_NETWORK_NOT_READY
            10, 102 -> "The carrier rejected this text"                        // NETWORK_REJECT, RIL_NETWORK_REJECT
            11, 104 -> "The phone number or message isn't valid"               // INVALID_ARGUMENTS
            12, 103, 115 -> "The phone wasn't ready to send"                   // INVALID_STATE, RIL_INVALID_STATE, RIL_INVALID_MODEM_STATE
            13, 105 -> "The phone is low on memory"                            // NO_MEMORY
            14, 107 -> "The message format isn't valid"                        // INVALID_SMS_FORMAT
            15, 21, 108, 113 -> "Android had a problem sending this text"      // SYSTEM_ERROR, INTERNAL_ERROR
            16, 111 -> "The phone's cell modem had a problem"                  // MODEM_ERROR
            17, 112 -> "The carrier's network had a problem"                   // NETWORK_ERROR
            18, 109 -> "The message has characters that couldn't be sent"      // ENCODING_ERROR
            19, 110 -> "The carrier's text setting (SMSC) is wrong on this phone" // INVALID_SMSC_ADDRESS
            20, 117 -> "The carrier didn't allow this text"                    // OPERATION_NOT_ALLOWED
            22, 118 -> "The phone was too busy to send"                        // NO_RESOURCES
            23, 119 -> "Sending was cancelled"                                 // CANCELLED
            24, 114 -> "This phone can't send this kind of text"               // REQUEST_NOT_SUPPORTED
            29, 123 -> "Texts are blocked during a call"                       // SMS_BLOCKED_DURING_EMERGENCY, RIL_BLOCKED_DUE_TO_CALL
            30, 101 -> "Couldn't send after retrying"                          // SMS_SEND_RETRY_FAILED, RIL_SMS_SEND_FAIL_RETRY
            32 -> "No default texting app is set on this phone"                // NO_DEFAULT_SMS_APP
            120 -> "No SIM card"                                               // RIL_SIM_ABSENT
            121 -> "Can't text during a call on this phone"                    // RIL_SIMULTANEOUS_SMS_AND_CALL_NOT_ALLOWED
            122 -> "The carrier blocked texting from this SIM"                 // RIL_ACCESS_BARRED
            else -> "The phone couldn't send this text"
        }
        return "$msg (code $code)"
    }
}
