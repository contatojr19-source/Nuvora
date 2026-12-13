package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NuvoraSetupCoreTest {
    private fun volume(
        uuid: String = "1234-ABCD",
        label: String = "USB drive",
        freeBytes: Long = 100L * 1024L * 1024L * 1024L,
        totalBytes: Long = 240L * 1024L * 1024L * 1024L,
        writable: Boolean = true,
        filesystem: String? = "exfat",
        kind: String = "usb",
    ) = NuvoraSetupCore.VolumeInfo(uuid, label, freeBytes, totalBytes, writable, filesystem, kind)

    // Validação do payload de setup.

    @Test fun validPayloadHasNoErrors() {
        assertTrue(
            NuvoraSetupCore.validateSetupPayload(
                "Zé",
                "ze@exemplo.com",
                "senha-forte-123",
                "senha-forte-123",
            ).isEmpty(),
        )
    }

    @Test fun validPayloadAcceptsTwelveCharPassword() {
        assertTrue(
            NuvoraSetupCore.validateSetupPayload("Zé", "ze@exemplo.com", "123456789012", "123456789012").isEmpty(),
        )
    }

    @Test fun emptyNameIsInvalid() {
        assertEquals(listOf("Enter a name"), NuvoraSetupCore.validateSetupPayload("", "ze@exemplo.com", "senha-forte-123", "senha-forte-123"))
    }

    @Test fun blankNameIsInvalid() {
        assertEquals(1, NuvoraSetupCore.validateSetupPayload("   ", "ze@exemplo.com", "senha-forte-123", "senha-forte-123").size)
    }

    @Test fun nameOver64CharsIsInvalid() {
        val errors = NuvoraSetupCore.validateSetupPayload("a".repeat(65), "ze@exemplo.com", "senha-forte-123", "senha-forte-123")
        assertEquals(listOf("O nome deve ter no máximo 64 caracteres"), errors)
    }

    @Test fun nameWithControlCharacterIsInvalid() {
        val errors = NuvoraSetupCore.validateSetupPayload("Zé\u0001", "ze@exemplo.com", "senha-forte-123", "senha-forte-123")
        assertEquals(listOf("O nome contém caracteres de controle inválidos"), errors)
    }

    @Test fun invalidEmailsAreRejected() {
        for (bad in listOf("", "ze", "ze@", "@exemplo.com", "ze@exemplo", "ze@@exemplo.com", "z e@exemplo.com", "ze@exemplo..com")) {
            val errors = NuvoraSetupCore.validateSetupPayload("Zé", bad, "senha-forte-123", "senha-forte-123")
            assertEquals("email '$bad' deveria ser inválido", 1, errors.size)
            assertTrue(errors.single().contains("email", ignoreCase = true))
        }
    }

    @Test fun emailIsTrimmedAndCasePreserved() {
        assertTrue(
            NuvoraSetupCore.validateSetupPayload("Zé", "  Ze@Exemplo.COM  ", "senha-forte-123", "senha-forte-123").isEmpty(),
        )
    }

    @Test fun shortPasswordIsInvalid() {
        val errors = NuvoraSetupCore.validateSetupPayload("Zé", "ze@exemplo.com", "curta-12345", "curta-12345")
        assertEquals(listOf("Use a password of at least 12 characters"), errors)
    }

    @Test fun longPasswordIsInvalid() {
        val password = "a".repeat(129)
        val errors = NuvoraSetupCore.validateSetupPayload("Zé", "ze@exemplo.com", password, password)
        assertEquals(listOf("Password must be 128 characters or fewer"), errors)
    }

    @Test fun passwordWithControlCharacterIsInvalid() {
        val errors = NuvoraSetupCore.validateSetupPayload("Zé", "ze@exemplo.com", "senha-forte\u007f123", "senha-forte\u007f123")
        assertEquals(listOf("Password contains invalid control characters"), errors)
    }

    @Test fun mismatchedConfirmationIsInvalid() {
        val errors = NuvoraSetupCore.validateSetupPayload("Zé", "ze@exemplo.com", "senha-forte-123", "senha-forte-124")
        assertEquals(listOf("Passwords do not match"), errors)
    }

    @Test fun missingConfirmationIsInvalid() {
        val errors = NuvoraSetupCore.validateSetupPayload("Zé", "ze@exemplo.com", "senha-forte-123", null)
        assertEquals(listOf("Passwords do not match"), errors)
    }

    @Test fun multipleErrorsAreAllReported() {
        val errors = NuvoraSetupCore.validateSetupPayload("", "invalido", "curta", "outra")
        assertEquals(4, errors.size)
    }

    @Test fun customValidatorsCanReplaceTheDefaults() {
        val errors = NuvoraSetupCore.validateSetupPayload(
            "Zé",
            "ze@exemplo.com",
            "senha-forte-123",
            "senha-forte-123",
            emailValidator = { "E-mail bloqueado pelo validador externo" },
        )
        assertEquals(listOf("E-mail bloqueado pelo validador externo"), errors)
    }

    // Seleção do HD.

    @Test fun blankHdUuidIsInvalid() {
        assertEquals("Selecione uma unidade", NuvoraSetupCore.validateHdSelection("  ", listOf(volume())))
    }

    @Test fun unknownHdUuidIsInvalid() {
        assertEquals("A unidade selecionada não foi encontrada", NuvoraSetupCore.validateHdSelection("9999-ZZZZ", listOf(volume())))
    }

    @Test fun readOnlyHdIsInvalid() {
        assertEquals(
            "A unidade selecionada não é gravável",
            NuvoraSetupCore.validateHdSelection("1234-ABCD", listOf(volume(writable = false))),
        )
    }

    @Test fun hdWithLessThanOneGbFreeIsInvalid() {
        val lowFree = volume(freeBytes = NuvoraSetupCore.MIN_HD_FREE_BYTES - 1)
        assertEquals("A unidade selecionada precisa de pelo menos 1 GB livre", NuvoraSetupCore.validateHdSelection("1234-ABCD", listOf(lowFree)))
    }

    @Test fun hdWithExactlyOneGbFreeIsValid() {
        val exact = volume(freeBytes = NuvoraSetupCore.MIN_HD_FREE_BYTES)
        assertNull(NuvoraSetupCore.validateHdSelection("1234-ABCD", listOf(exact)))
    }

    @Test fun validHdSelectionPasses() {
        assertNull(NuvoraSetupCore.validateHdSelection("1234-abcd", listOf(volume())))
    }

    // Diagnóstico.

    @Test fun diagnoseWithoutVolumesReportsIssue() {
        val result = NuvoraSetupCore.diagnose("MXQ 5G", "arm64-v8a", 2048, emptyList())
        assertEquals("MXQ 5G", result.model)
        assertEquals("arm64-v8a", result.abi)
        assertEquals(2048, result.ramMb)
        assertTrue(result.volumes.isEmpty())
        assertTrue(result.issues.isNotEmpty())
    }

    @Test fun diagnoseWithHealthyVolumeHasNoIssues() {
        val result = NuvoraSetupCore.diagnose("MXQ 5G", "arm64-v8a", 2048, listOf(volume()))
        assertTrue(result.issues.isEmpty())
    }

    @Test fun diagnoseFlagsReadOnlyAndLowFreeVolumes() {
        val result = NuvoraSetupCore.diagnose(
            "MXQ 5G",
            "arm64-v8a",
            2048,
            listOf(volume(writable = false), volume(uuid = "5678-EFGH", freeBytes = 512L * 1024L * 1024L)),
        )
        assertTrue(result.issues.any { "não é gravável" in it })
        assertTrue(result.issues.any { "1 GB livre" in it })
    }

    @Test fun diagnoseWarnsAboutFat32() {
        val result = NuvoraSetupCore.diagnose("MXQ 5G", "arm64-v8a", 2048, listOf(volume(filesystem = "vfat")))
        assertEquals(1, result.issues.size)
        assertTrue("FAT32" in result.issues.single())
        assertEquals(NuvoraSetupCore.FAT32_MAX_FILE_BYTES, NuvoraSetupCore.fileSizeLimitFor("vfat"))
        assertNull(NuvoraSetupCore.fileSizeLimitFor("exfat"))
        assertNull(NuvoraSetupCore.fileSizeLimitFor(null))
    }

    @Test fun diagnoseOrdersUsbSdThenInternal() {
        val result = NuvoraSetupCore.diagnose(
            "Redmi 7A", "armeabi-v7a", 1856,
            listOf(
                volume(uuid = "interno", label = "Armazenamento interno", kind = "interno"),
                volume(uuid = "AAAA-1111", label = "Cartão SD", kind = "sd"),
                volume(uuid = "1234-ABCD", label = "SanDisk USB", kind = "usb"),
            ),
        )
        assertEquals(listOf("usb", "sd", "interno"), result.volumes.map { it.kind })
        assertTrue(result.issues.isEmpty())
    }

    @Test fun diagnoseWithOnlyInternalStorageIsReady() {
        // Aparelho sem HD (ex.: celular servidor): o interno basta p/ o setup.
        val result = NuvoraSetupCore.diagnose(
            "Redmi 7A", "armeabi-v7a", 1856,
            listOf(volume(uuid = "interno", label = "Armazenamento interno", kind = "interno")),
        )
        assertTrue(result.issues.isEmpty())
        assertNull(NuvoraSetupCore.validateHdSelection("interno", result.volumes))
    }

    // Rede local.

    @Test fun loopbackIsPrivateLan() {
        assertTrue(NuvoraSetupCore.isPrivateLanAddress("127.0.0.1"))
        assertTrue(NuvoraSetupCore.isPrivateLanAddress("127.0.0.2"))
        assertTrue(NuvoraSetupCore.isPrivateLanAddress("::1"))
        assertTrue(NuvoraSetupCore.isPrivateLanAddress("0:0:0:0:0:0:0:1"))
    }

    @Test fun privateRangesArePrivateLan() {
        for (ip in listOf("10.0.0.5", "10.255.255.255", "172.16.0.1", "172.31.255.255", "192.168.0.1", "192.168.1.100")) {
            assertTrue("IP $ip deveria ser rede local", NuvoraSetupCore.isPrivateLanAddress(ip))
        }
    }

    @Test fun publicAndCgnatAddressesAreNotPrivateLan() {
        for (ip in listOf("8.8.8.8", "1.1.1.1", "172.15.0.1", "172.32.0.1", "100.64.0.1", "2001:db8::1", "fe80::1")) {
            assertFalse("IP $ip não deveria ser rede local", NuvoraSetupCore.isPrivateLanAddress(ip))
        }
    }

    @Test fun malformedAddressesAreNotPrivateLan() {
        for (ip in listOf("", "localhost", "192.168.1", "192.168.1.1.1", "999.1.1.1", "192.168.01.1", "10.0.0.256", "192.168.1.1:8800")) {
            assertFalse("IP '$ip' não deveria ser rede local", NuvoraSetupCore.isPrivateLanAddress(ip))
        }
    }

    @Test fun surroundingWhitespaceIsIgnored() {
        assertTrue(NuvoraSetupCore.isPrivateLanAddress("  192.168.0.1  "))
    }
}
