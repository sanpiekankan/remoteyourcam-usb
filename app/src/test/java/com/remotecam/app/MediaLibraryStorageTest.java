package com.remotecam.app;

import org.junit.Test;
import java.util.List;
import java.util.Map;
import static com.remotecam.app.CameraMediaEntryTest.entry;
import static org.junit.Assert.*;

public class MediaLibraryStorageTest {
    @Test public void liveMediaDoesNotCountAsCardDiscoveryButEmptyEnumerationDoes() {
        MediaLibraryStorage storage = new MediaLibraryStorage();
        CameraMediaEntry earlyCapture = entry(1, 0x10001, "capture.jpg", "", false, 1);
        assertEquals(List.of(earlyCapture), storage.filter(List.of(earlyCapture)));
        assertTrue(storage.needsInitialDiscovery());
        storage.update(Map.of());
        assertFalse(storage.needsInitialDiscovery());
        storage.reset();
        assertTrue(storage.needsInitialDiscovery());
    }

    @Test public void switchingFiltersPhotosRawPairsAndVideosWithoutLosingOtherCards() {
        MediaLibraryStorage storage = new MediaLibraryStorage();
        storage.update(Map.of(0x10001, "SD", 0x20001, "CF"));
        List<CameraMediaEntry> entries = List.of(
                entry(1, 0x10001, "SHOT.jpg", "20261210T100000", false, 10),
                entry(2, 0x10001, "SHOT.cr3", "20261210T100000", true, 20),
                entry(3, 0x20001, "SHOT.jpg", "20261210T100000", false, 30),
                entry(4, 0x20001, "CLIP.mov", "20261210T100000", false, 40));
        assertEquals(4, storage.filter(entries).size());
        assertTrue(storage.select(0x10001));
        List<CameraAlbumItem> sd = CameraAlbumItem.mergePairs(storage.filter(entries));
        assertEquals(1, sd.size());
        assertEquals(2, sd.get(0).assets.size());
        storage.select(0x20001);
        List<CameraAlbumItem> cf = CameraAlbumItem.mergePairs(storage.filter(entries));
        assertEquals(2, cf.size());
        assertTrue(cf.stream().anyMatch(CameraAlbumItem::isVideo));
        storage.select(null);
        assertEquals(4, storage.filter(entries).size());
        assertEquals(3, CameraAlbumItem.mergePairs(storage.filter(entries)).size());
    }

    @Test public void emptyCardRemainsSelectableAndLiveEntriesRespectSelectedStorage() {
        MediaLibraryStorage storage = new MediaLibraryStorage();
        storage.update(Map.of(0x10001, "SD", 0x80020001, "CF"));
        storage.select(0x80020001);
        CameraMediaEntry sd = entry(1, 0x10001, "new.jpg", "", false, 1);
        CameraMediaEntry cf = entry(2, 0x80020001, "new.mov", "", false, 1);
        assertTrue(storage.filter(List.of(sd)).isEmpty());
        assertFalse(storage.includes(sd));
        assertTrue(storage.includes(cf));
        assertEquals(List.of(cf), storage.filter(List.of(sd, cf)));
    }

    @Test public void discoveryKeepsSelectionByIdAndFallsBackOnlyWhenCardDisappears() {
        MediaLibraryStorage storage = new MediaLibraryStorage();
        storage.update(Map.of(0x10001, "CARD", 0x20001, "CARD"));
        assertNotEquals(storage.label(0x10001), storage.label(0x20001));
        storage.select(0x20001);
        assertFalse(storage.update(Map.of(0x20001, "Renamed", 0x10001, "CARD")));
        assertEquals(Integer.valueOf(0x20001), storage.selectedId());
        assertTrue(storage.update(Map.of(0x10001, "CARD")));
        assertNull(storage.selectedId());
        storage.update(Map.of());
        assertTrue(storage.available().isEmpty());
    }

    @Test(expected = IllegalArgumentException.class)
    public void unavailableCardCannotBeSelected() {
        new MediaLibraryStorage().select(0x20001);
    }
}
