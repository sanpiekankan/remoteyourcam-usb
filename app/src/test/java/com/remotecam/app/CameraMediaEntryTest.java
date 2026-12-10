package com.remotecam.app;

import com.remoteyourcam.usb.ptp.PtpConstants;
import com.remoteyourcam.usb.ptp.model.ObjectInfo;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;

public class CameraMediaEntryTest {
    static CameraMediaEntry entry(int handle, int storage, String filename, String date, boolean raw, long size) {
        String extension = filename.contains(".") ? filename.substring(filename.lastIndexOf('.') + 1).toLowerCase(java.util.Locale.ROOT) : "";
        return new CameraMediaEntry(handle, storage, PtpConstants.ObjectFormat.UnknownNonImageObject,
                "Card", filename, date, "", size, 1920, 1080, raw, extension, null);
    }

    @Test public void recognizesCommonVideoExtensionsCaseInsensitively() {
        for (String ext : new String[]{"MP4", "mov", "AVI", "mpeg", "mpg", "asf", "wmv",
                "m4v", "3gp", "mkv", "mts", "m2ts"}) {
            assertTrue(ext, CameraMediaEntry.isVideoFormat(0x3000, ext));
        }
        assertFalse(CameraMediaEntry.isVideoFormat(0x3000, "wav"));
        assertFalse(CameraMediaEntry.isVideoFormat(0x3000, "jpg"));
        assertFalse(CameraMediaEntry.isVideoFormat(0x3000, null));
    }

    @Test public void recognizesPtpCodesWithoutFilenameExtension() {
        for (int format : new int[]{PtpConstants.ObjectFormat.EosMOV, PtpConstants.ObjectFormat.AVI,
                PtpConstants.ObjectFormat.MPEG, PtpConstants.ObjectFormat.ASF}) {
            assertTrue(CameraMediaEntry.isVideoFormat(format, ""));
        }
    }

    @Test public void videoIsNotImagePreviewAndHasVideoBadge() {
        CameraMediaEntry entry = entry(1, 1, "clip.MP4", "", false, 200L);
        assertTrue(entry.video);
        assertFalse(entry.canDecodeLargePreview());
        assertEquals("视频 · MP4", entry.badge());
    }

    @Test public void unsignedObjectSizeCanExceedTwoGigabytes() {
        long size = Integer.toUnsignedLong(0xC0000000);
        CameraMediaEntry entry = entry(1, 1, "clip.mp4", "", false, size);
        assertEquals(3_221_225_472L, entry.sizeBytes);
        assertTrue(entry.subtitle().contains("GB"));
    }

    @Test public void liveMediaUsesObjectStorageInsteadOfFirstCard() {
        ObjectInfo info = new ObjectInfo();
        info.storageId = 0x20001;
        info.filename = "clip.mov";
        CameraMediaEntry media = CameraController.createMediaEntry(9, 0x10001, "SD", info,
                Map.of(0x10001, "SD", 0x20001, "CF"));
        assertEquals(0x20001, media.storageId);
        assertEquals("CF", media.storageLabel);
        assertTrue(media.video);
        CameraMediaEntry unknownCard = CameraController.createMediaEntry(9, 0x10001, "SD", info, Map.of());
        assertEquals(0x20001, unknownCard.storageId);
        assertFalse(unknownCard.storageLabel.contains("SD"));
    }

    @Test public void missingObjectStorageFallsBackToEnumeratedCard() {
        ObjectInfo info = new ObjectInfo();
        info.filename = "photo.jpg";
        for (int unknown : new int[]{0, 0xffffffff}) {
            info.storageId = unknown;
            CameraMediaEntry media = CameraController.createMediaEntry(9, 0x20001, "CF", info, Map.of());
            assertEquals(0x20001, media.storageId);
            assertEquals("CF", media.storageLabel);
        }
    }

    @Test public void enumerationRepairsAnEarlierLiveEntryWithUnknownStorage() {
        CameraMediaEntry capture = entry(17, CameraMediaEntry.UNKNOWN_STORAGE_ID, "capture.jpg", "", false, 123);
        CameraController.HandleRef ref = new CameraController.HandleRef(17, 0x20001, "CF");
        CameraMediaEntry repaired = ref.reconcile(capture);
        assertEquals(capture.handle, repaired.handle);
        assertEquals(capture.filename, repaired.filename);
        assertEquals(capture.sizeBytes, repaired.sizeBytes);
        assertEquals(0x20001, repaired.storageId);
        assertEquals("CF", repaired.storageLabel);
        MediaLibraryStorage storage = new MediaLibraryStorage();
        storage.update(Map.of(0x20001, "CF"));
        storage.select(0x20001);
        assertEquals(List.of(repaired), storage.filter(List.of(capture, repaired)));
    }

    @Test public void livePollingSkipsCachedEntriesAndSharesBudgetAcrossCards() {
        int sd = 0x10001, cf = 0x20001;
        List<CameraController.HandleRef> refs = new ArrayList<>();
        Map<Integer, CameraMediaEntry> known = new HashMap<>();
        for (int id = 150; id >= 1; id--) {
            refs.add(new CameraController.HandleRef(id, sd, "SD"));
            if (id > 80) known.put(id, entry(id, sd, id + ".jpg", "", false, 1));
        }
        CameraController.HandleRef cfVideo = new CameraController.HandleRef(155, cf, "CF");
        CameraController.HandleRef unresolved = new CameraController.HandleRef(154, cf, "CF");
        refs.add(cfVideo);
        refs.add(unresolved);
        known.put(154, entry(154, CameraMediaEntry.UNKNOWN_STORAGE_ID, "capture.jpg", "", false, 1));

        List<CameraController.HandleRef> candidates = CameraController.liveCandidates(refs, known, 64);
        assertEquals(64, candidates.size());
        assertEquals(List.of(refs.get(70), cfVideo, refs.get(71), unresolved),
                candidates.subList(0, 4));
    }
}
