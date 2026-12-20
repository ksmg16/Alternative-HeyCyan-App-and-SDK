package com.fersaiyan.cyanbridge.ai.live

/** Match the selected glasses, not a random connected Bluetooth communication device. */
internal object MoyoungHandsFreePolicy {
    fun matches(inputName: String, inputAddress: String?, selectedName: String?, selectedAddress: String?): Boolean {
        val name = inputName.trim()
        val address = inputAddress?.trim().orEmpty()
        return (address.isNotBlank() && !selectedAddress.isNullOrBlank() &&
            address.equals(selectedAddress.trim(), ignoreCase = true)) ||
            (!selectedName.isNullOrBlank() && name.equals(selectedName.trim(), ignoreCase = true)) ||
            name.equals("BV300", ignoreCase = true)
    }
}
