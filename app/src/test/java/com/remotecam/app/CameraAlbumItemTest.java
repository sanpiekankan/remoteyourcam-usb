package com.remotecam.app;

import org.junit.Test;
import java.util.List;
import static org.junit.Assert.*;
import static com.remotecam.app.CameraMediaEntryTest.entry;

public class CameraAlbumItemTest {
    @Test public void sameStemVideoDoesNotJoinJpegRawPair() {
        String date = "20261103T100000";
        List<CameraAlbumItem> items = CameraAlbumItem.mergePairs(List.of(
                entry(1, 1, "SHOT.jpg", date, false, 10),
                entry(2, 1, "SHOT.cr3", date, true, 20),
                entry(3, 1, "SHOT.mov", date, false, 30)));
        assertEquals(2, items.size());
        CameraAlbumItem video = items.stream().filter(CameraAlbumItem::isVideo).findFirst().orElseThrow();
        CameraAlbumItem photo = items.stream().filter(item -> !item.isVideo()).findFirst().orElseThrow();
        assertEquals("video:1:3", video.id);
        assertEquals(1, video.assets.size());
        assertFalse(video.hasJpeg());
        assertNull(video.jpegAsset());
        assertEquals(2, photo.assets.size());
        assertTrue(photo.hasJpeg());
        assertTrue(photo.hasRaw());
        assertEquals("JPEG + RAW", photo.badge());
    }

    @Test public void videosRemainSeparateWithoutDatesAndAcrossCards() {
        List<CameraAlbumItem> items = CameraAlbumItem.mergePairs(List.of(
                entry(1, 1, "CLIP.mp4", "", false, 1),
                entry(2, 1, "CLIP.mov", "", false, 1),
                entry(1, 2, "CLIP.mp4", "", false, 1)));
        assertEquals(3, items.size());
        assertEquals(3, items.stream().map(item -> item.id).distinct().count());
        assertTrue(items.stream().allMatch(CameraAlbumItem::isVideo));
    }

    @Test public void mixedMediaSortsNewestFirstAndTotalsUseLong() {
        List<CameraAlbumItem> items = CameraAlbumItem.mergePairs(List.of(
                entry(1, 1, "old.jpg", "20261102T100000", false, 3_000_000_000L),
                entry(2, 1, "new.mp4", "20261103T100000", false, 3_000_000_000L)));
        assertTrue(items.get(0).isVideo());
        assertEquals(3_000_000_000L, items.get(0).totalBytes());
        assertEquals(3_000_000_000L, items.get(1).totalBytes());
    }
}
