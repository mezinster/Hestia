package kapoue.hestia.data.backup

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BackupValidationTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun device(
        name: String = "Plug",
        ip: String = "192.168.1.96",
        switchId: Int = 0,
        type: String = "PLUG",
        driver: String = "SHELLY_GEN2",
        ip2: String? = null,
    ) = DeviceBackup(name = name, ipAddress = ip, switchId = switchId, type = type, driver = driver, ip2Address = ip2)

    private fun bad(field: String, d: DeviceBackup) =
        assertEquals(BackupProblem.BadDevice(0, field), validateBackup(listOf(d)))

    @Test fun `a valid list passes`() =
        assertNull(validateBackup(listOf(device(), device(switchId = 1), device(ip = "192.168.1.97", ip2 = "10.0.0.5"))))

    @Test fun `an empty list is a valid backup`() = assertNull(validateBackup(emptyList()))

    @Test fun `a missing device list is refused`() = assertEquals(BackupProblem.MissingDevices, validateBackup(null))

    @Test fun `a file without the devices field decodes to a missing list`() {
        val file = json.decodeFromString(
            BackupFile.serializer(),
            """{"format":"hestia-backup","formatVersion":1,"appVersion":"x","exportedAt":"y"}""",
        )
        assertEquals(BackupProblem.MissingDevices, validateBackup(file.devices))
    }

    @Test fun `a blank name is refused`() = bad("name", device(name = " "))

    @Test fun `addresses that are not plain IPv4 are refused`() {
        for (ip in listOf("", "192.168.1", "192.168.1.256", "192.168.1.96:8080", "user:pw@192.168.1.96", "192.168.1.96/rpc", " 192.168.1.96", "plug.local")) {
            assertEquals(ip, BackupProblem.BadDevice(0, "ipAddress"), validateBackup(listOf(device(ip = ip))))
        }
    }

    @Test fun `a second address must be plain IPv4 when present`() {
        bad("ip2Address", device(ip2 = "10.0.0.5:80"))
        assertNull(validateBackup(listOf(device(ip2 = ""))))
    }

    @Test fun `a negative channel is refused`() = bad("switchId", device(switchId = -1))

    @Test fun `an unknown type is refused instead of becoming a plug`() = bad("type", device(type = "TOASTER"))

    @Test fun `an unknown driver is refused`() = bad("driver", device(driver = "OTHER"))

    @Test fun `the same address and channel twice is refused`() =
        assertEquals(BackupProblem.Duplicate(1), validateBackup(listOf(device(), device(name = "Again"))))

    @Test fun `the first problem carries the index of its device`() =
        assertEquals(BackupProblem.BadDevice(1, "ipAddress"), validateBackup(listOf(device(), device(ip = "nope"))))
}
