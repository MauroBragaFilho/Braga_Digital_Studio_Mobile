package com.bragastudio.mobile.camera.usb.ptp

/** DeviceInfo (resposta do GetDeviceInfo). */
data class PtpDeviceInfo(
    val standardVersion: Int,
    val vendorExtensionId: Long,
    val vendorExtensionVersion: Int,
    val vendorExtensionDesc: String,
    val functionalMode: Int,
    val operations: List<Int>,
    val events: List<Int>,
    val properties: List<Int>,
    val captureFormats: List<Int>,
    val imageFormats: List<Int>,
    val manufacturer: String,
    val model: String,
    val deviceVersion: String,
    val serialNumber: String,
) {
    fun supports(operation: Int): Boolean = operation in operations

    companion object {
        fun parse(data: ByteArray): PtpDeviceInfo {
            val r = PtpReader(data)
            return PtpDeviceInfo(
                standardVersion = r.u16(),
                vendorExtensionId = r.u32(),
                vendorExtensionVersion = r.u16(),
                vendorExtensionDesc = r.string(),
                functionalMode = r.u16(),
                operations = r.u16Array(),
                events = r.u16Array(),
                properties = r.u16Array(),
                captureFormats = r.u16Array(),
                imageFormats = r.u16Array(),
                manufacturer = r.string(),
                model = r.string(),
                deviceVersion = r.string(),
                serialNumber = if (r.remaining > 0) r.string() else "",
            )
        }
    }
}

/** StorageInfo (resposta do GetStorageInfo). */
data class PtpStorageInfo(
    val storageType: Int,
    val filesystemType: Int,
    val accessCapability: Int,
    val maxCapacityBytes: Long,
    val freeSpaceBytes: Long,
    val freeSpaceImages: Long,
    val description: String,
    val volumeLabel: String,
) {
    companion object {
        fun parse(data: ByteArray): PtpStorageInfo {
            val r = PtpReader(data)
            return PtpStorageInfo(
                storageType = r.u16(),
                filesystemType = r.u16(),
                accessCapability = r.u16(),
                maxCapacityBytes = r.i64(),
                freeSpaceBytes = r.i64(),
                freeSpaceImages = r.u32(),
                description = if (r.remaining > 0) r.string() else "",
                volumeLabel = if (r.remaining > 0) r.string() else "",
            )
        }
    }
}
