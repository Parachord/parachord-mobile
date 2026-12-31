package com.parachord.shared.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StorageLocationRulesTest {

    @Test
    fun `fromKey parses known keys and defaults unknown to INTERNAL`() {
        assertEquals(StorageLocation.INTERNAL, StorageLocation.fromKey("internal"))
        assertEquals(StorageLocation.SD_CARD, StorageLocation.fromKey("sd_card"))
        assertEquals(StorageLocation.INTERNAL, StorageLocation.fromKey(null))
        assertEquals(StorageLocation.INTERNAL, StorageLocation.fromKey(""))
        assertEquals(StorageLocation.INTERNAL, StorageLocation.fromKey("usb_drive"))
    }

    @Test
    fun `evaluateSwitch returns AlreadySelected when target matches current`() {
        val decision = StorageLocationRules.evaluateSwitch(
            current = StorageLocation.INTERNAL,
            target = StorageLocation.INTERNAL,
            targetStatus = StorageVolumeStatus(StorageLocation.INTERNAL, available = true, freeBytes = 10_000_000_000L),
            sourceAvailable = true,
            offlineBytesToMove = 100_000_000L,
            offlineFilesToMove = 5,
            streamCacheBytes = 50_000_000L,
        )
        assertEquals(StorageSwitchDecision.AlreadySelected, decision)
    }

    @Test
    fun `evaluateSwitch returns TargetUnavailable when target is not mounted`() {
        val decision = StorageLocationRules.evaluateSwitch(
            current = StorageLocation.INTERNAL,
            target = StorageLocation.SD_CARD,
            targetStatus = StorageVolumeStatus(StorageLocation.SD_CARD, available = false, freeBytes = 0L),
            sourceAvailable = true,
            offlineBytesToMove = 0L,
            offlineFilesToMove = 0,
            streamCacheBytes = 0L,
        )
        assertEquals(StorageSwitchDecision.TargetUnavailable, decision)
    }

    @Test
    fun `evaluateSwitch enforces safety margin above offline download bytes`() {
        val downloads = 100L * 1024L * 1024L
        val justShort = downloads + StorageLocationRules.SAFETY_MARGIN_BYTES - 1L
        val decision = StorageLocationRules.evaluateSwitch(
            current = StorageLocation.INTERNAL,
            target = StorageLocation.SD_CARD,
            targetStatus = StorageVolumeStatus(StorageLocation.SD_CARD, available = true, freeBytes = justShort),
            sourceAvailable = true,
            offlineBytesToMove = downloads,
            offlineFilesToMove = 12,
            streamCacheBytes = 0L,
        )
        val insufficient = assertIs<StorageSwitchDecision.InsufficientSpace>(decision)
        assertEquals(downloads + StorageLocationRules.SAFETY_MARGIN_BYTES, insufficient.requiredBytes)
        assertEquals(justShort, insufficient.availableBytes)
    }

    @Test
    fun `evaluateSwitch returns Ready when target has enough space`() {
        val downloads = 100L * 1024L * 1024L
        val exactEnough = downloads + StorageLocationRules.SAFETY_MARGIN_BYTES
        val decision = StorageLocationRules.evaluateSwitch(
            current = StorageLocation.INTERNAL,
            target = StorageLocation.SD_CARD,
            targetStatus = StorageVolumeStatus(StorageLocation.SD_CARD, available = true, freeBytes = exactEnough),
            sourceAvailable = true,
            offlineBytesToMove = downloads,
            offlineFilesToMove = 12,
            streamCacheBytes = 25L * 1024L * 1024L,
        )
        val ready = assertIs<StorageSwitchDecision.Ready>(decision)
        assertEquals(downloads, ready.bytesToMove)
        assertEquals(12, ready.filesToMove)
        assertTrue(ready.willClearStreamCache)
        assertTrue(ready.sourceAvailable)
    }

    @Test
    fun `evaluateSwitch allows switching back to internal when SD card is unmounted`() {
        val decision = StorageLocationRules.evaluateSwitch(
            current = StorageLocation.SD_CARD,
            target = StorageLocation.INTERNAL,
            targetStatus = StorageVolumeStatus(StorageLocation.INTERNAL, available = true, freeBytes = 10L * 1024L * 1024L),
            sourceAvailable = false,
            offlineBytesToMove = 500L * 1024L * 1024L,
            offlineFilesToMove = 30,
            streamCacheBytes = 0L,
        )
        val ready = assertIs<StorageSwitchDecision.Ready>(decision)
        assertEquals(0L, ready.bytesToMove)
        assertEquals(0, ready.filesToMove)
        assertFalse(ready.sourceAvailable)
    }

    @Test
    fun `isSelectedUnavailable detects ejected SD card`() {
        val internal = StorageVolumeStatus(StorageLocation.INTERNAL, available = true, freeBytes = 5_000_000_000L)
        val missingSd = StorageVolumeStatus(StorageLocation.SD_CARD, available = false)
        val mountedSd = StorageVolumeStatus(StorageLocation.SD_CARD, available = true, freeBytes = 32_000_000_000L)

        assertFalse(StorageLocationRules.isSelectedUnavailable(StorageLocation.INTERNAL, internal, missingSd))
        assertTrue(StorageLocationRules.isSelectedUnavailable(StorageLocation.SD_CARD, internal, missingSd))
        assertFalse(StorageLocationRules.isSelectedUnavailable(StorageLocation.SD_CARD, internal, mountedSd))
    }

    @Test
    fun `copy helpers format subtitles confirmation and progress`() {
        val missingSd = StorageVolumeStatus(StorageLocation.SD_CARD, available = false)
        assertEquals(StorageLocationCopy.SD_CARD_NOT_DETECTED, StorageLocationCopy.volumeSubtitle(missingSd))

        val readyWithDownloads = StorageSwitchDecision.Ready(
            bytesToMove = 50L * 1024L * 1024L,
            filesToMove = 4,
            willClearStreamCache = true,
            sourceAvailable = true,
        )
        assertTrue(StorageLocationCopy.confirmTitle(StorageLocation.SD_CARD, true).contains("Move storage"))
        assertTrue(StorageLocationCopy.confirmTitle(StorageLocation.SD_CARD, false).contains("Switch storage"))
        val bodyWithCache = StorageLocationCopy.confirmBody(StorageLocation.SD_CARD, readyWithDownloads)
        assertTrue(bodyWithCache.contains("50 MB"))
        assertTrue(bodyWithCache.contains("stream cache"))

        val readyWithoutCache = readyWithDownloads.copy(willClearStreamCache = false)
        val bodyWithoutCache = StorageLocationCopy.confirmBody(StorageLocation.SD_CARD, readyWithoutCache)
        assertTrue(bodyWithoutCache.contains("50 MB"))
        assertFalse(bodyWithoutCache.contains("stream cache"))

        assertEquals(
            StorageLocationCopy.SD_CARD_UNAVAILABLE_NOTICE,
            StorageLocationCopy.unavailableNotice(StorageLocation.SD_CARD),
        )
        assertEquals(
            StorageLocationCopy.INTERNAL_UNAVAILABLE_NOTICE,
            StorageLocationCopy.unavailableNotice(StorageLocation.INTERNAL),
        )

        val readySourceMissing = StorageSwitchDecision.Ready(
            bytesToMove = 0L,
            filesToMove = 0,
            willClearStreamCache = false,
            sourceAvailable = false,
        )
        assertTrue(StorageLocationCopy.confirmBody(StorageLocation.INTERNAL, readySourceMissing).contains("re-downloaded"))

        val migrating = StorageMigrationState.Migrating(
            target = StorageLocation.SD_CARD,
            filesMoved = 2,
            totalFiles = 5,
            bytesMoved = 100L,
            totalBytes = 250L,
        )
        assertEquals("Moving downloads (2 of 5)\u2026", StorageLocationCopy.migratingLabel(migrating))
    }

    @Test
    fun `evaluateSwitch excludes already copied target bytes from free space requirement`() {
        val margin = StorageLocationRules.SAFETY_MARGIN_BYTES
        val totalBytes = 200L * 1024L * 1024L
        val alreadyCopied = 150L * 1024L * 1024L
        val remainingBytes = 50L * 1024L * 1024L

        // Free space covers remaining + margin, even though less than total + margin.
        val resumedReady = StorageLocationRules.evaluateSwitch(
            current = StorageLocation.INTERNAL,
            target = StorageLocation.SD_CARD,
            targetStatus = StorageVolumeStatus(
                StorageLocation.SD_CARD,
                available = true,
                freeBytes = remainingBytes + margin,
            ),
            sourceAvailable = true,
            offlineBytesToMove = totalBytes,
            offlineFilesToMove = 10,
            streamCacheBytes = 0L,
            alreadyOnTargetBytes = alreadyCopied,
        )
        assertIs<StorageSwitchDecision.Ready>(resumedReady)
        assertEquals(totalBytes, resumedReady.bytesToMove)

        // When free space is below remaining + margin, still rejects with remaining required bytes.
        val stillTooSmall = StorageLocationRules.evaluateSwitch(
            current = StorageLocation.INTERNAL,
            target = StorageLocation.SD_CARD,
            targetStatus = StorageVolumeStatus(
                StorageLocation.SD_CARD,
                available = true,
                freeBytes = remainingBytes + margin - 1L,
            ),
            sourceAvailable = true,
            offlineBytesToMove = totalBytes,
            offlineFilesToMove = 10,
            streamCacheBytes = 0L,
            alreadyOnTargetBytes = alreadyCopied,
        )
        assertIs<StorageSwitchDecision.InsufficientSpace>(stillTooSmall)
        assertEquals(remainingBytes + margin, stillTooSmall.requiredBytes)

        // When all bytes are already on target, 0 extra bytes are required.
        assertEquals(0L, StorageLocationRules.remainingRequiredBytes(totalBytes, totalBytes))
        val allCopied = StorageLocationRules.evaluateSwitch(
            current = StorageLocation.INTERNAL,
            target = StorageLocation.SD_CARD,
            targetStatus = StorageVolumeStatus(StorageLocation.SD_CARD, available = true, freeBytes = 0L),
            sourceAvailable = true,
            offlineBytesToMove = totalBytes,
            offlineFilesToMove = 10,
            streamCacheBytes = 0L,
            alreadyOnTargetBytes = totalBytes,
        )
        assertIs<StorageSwitchDecision.Ready>(allCopied)
    }

    @Test
    fun `migrationProgressPermille handles multi GB values without overflow and formats subtitle`() {
        assertNull(StorageLocationRules.migrationProgressPermille(0L, 0L))
        assertEquals(0, StorageLocationRules.migrationProgressPermille(0L, 1_000L))
        assertEquals(500, StorageLocationRules.migrationProgressPermille(3L * 1024L * 1024L * 1024L, 6L * 1024L * 1024L * 1024L))
        assertEquals(1000, StorageLocationRules.migrationProgressPermille(8L * 1024L * 1024L * 1024L, 6L * 1024L * 1024L * 1024L))

        val preparing = StorageMigrationState.Migrating(
            target = StorageLocation.SD_CARD,
            filesMoved = 0,
            totalFiles = 0,
            bytesMoved = 0L,
            totalBytes = 0L,
        )
        assertEquals("Preparing SD card\u2026", StorageLocationCopy.migrationNotificationSubtitle(preparing))

        val copying = StorageMigrationState.Migrating(
            target = StorageLocation.SD_CARD,
            filesMoved = 2,
            totalFiles = 4,
            bytesMoved = 50L * 1024L * 1024L,
            totalBytes = 100L * 1024L * 1024L,
        )
        val subtitle = StorageLocationCopy.migrationNotificationSubtitle(copying)
        assertTrue(subtitle.contains("50 MB"))
        assertTrue(subtitle.contains("100 MB"))
        assertTrue(subtitle.contains("SD card"))
    }
}
