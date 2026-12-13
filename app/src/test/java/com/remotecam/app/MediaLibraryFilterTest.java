package com.remotecam.app;

import org.junit.Test;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static com.remotecam.app.CameraMediaEntryTest.entry;
import static com.remotecam.app.MediaLibraryFilter.Sort.*;
import static com.remotecam.app.MediaLibraryFilter.Star.FOUR;
import static com.remotecam.app.MediaLibraryFilter.Star.ONE;
import static com.remotecam.app.MediaLibraryFilter.Star.UNKNOWN;
import static com.remotecam.app.MediaLibraryFilter.Type.*;
import static org.junit.Assert.*;

public class MediaLibraryFilterTest {
    private CameraMediaEntry media(int id, String file, String date, Integer stars) {
        CameraMediaEntry entry = entry(id, 1, file, date, file.endsWith(".cr3"), 1);
        entry.photoRating = stars;
        return entry;
    }

    @Test public void combinesDateAndTypeWithoutSplittingJpegRawPair() {
        CameraMediaEntry jpeg = media(1, "shot.jpg", "20261208T160000", null);
        CameraMediaEntry raw = media(2, "shot.cr3", "20261208T160000", 4);
        List<CameraAlbumItem> items = CameraAlbumItem.mergePairs(List.of(jpeg, raw,
                media(3, "new.mov", "20261208T083000", null),
                media(4, "other.jpg", "20261209T080000", 4),
                media(5, "old.jpg", "", null)));
        MediaLibraryFilter photos = new MediaLibraryFilter(PHOTO, Set.of(LocalDate.of(2026, 12, 8)), false, FOUR, NEWEST);
        assertEquals(1, photos.apply(items).size());
        assertEquals(List.of(jpeg, raw), photos.apply(items).get(0).assets);
        jpeg.photoRating = 0;
        assertTrue(photos.apply(items).isEmpty());
        MediaLibraryFilter undated = new MediaLibraryFilter(PHOTO, Set.of(), true, UNKNOWN, NEWEST);
        assertEquals("OLD", undated.apply(items).get(0).title());
    }

    @Test public void sortsTimeAndStarsBothWaysWithUnknownLast() {
        List<CameraAlbumItem> items = CameraAlbumItem.mergePairs(List.of(
                media(1, "five-old.jpg", "20261101T080000", 5),
                media(2, "zero.jpg", "20261102T080000", 0),
                media(3, "five-new.jpg", "20261103T080000", 5),
                media(4, "unknown.jpg", "20261104T080000", PhotoRating.UNKNOWN),
                media(5, "missing-date.jpg", "", null)));
        assertEquals(List.of("FIVE-OLD", "ZERO", "FIVE-NEW", "UNKNOWN", "MISSING-DATE"),
                titles(new MediaLibraryFilter(ALL, Set.of(), false, MediaLibraryFilter.Star.ALL, OLDEST), items));
        assertEquals(List.of("UNKNOWN", "FIVE-NEW", "ZERO", "FIVE-OLD", "MISSING-DATE"),
                titles(MediaLibraryFilter.DEFAULT, items));
        assertEquals(List.of("FIVE-NEW", "FIVE-OLD", "ZERO", "UNKNOWN", "MISSING-DATE"),
                titles(new MediaLibraryFilter(ALL, Set.of(), false, MediaLibraryFilter.Star.ALL, STARS_DESC), items));
        assertEquals(List.of("ZERO", "FIVE-NEW", "FIVE-OLD", "UNKNOWN", "MISSING-DATE"),
                titles(new MediaLibraryFilter(ALL, Set.of(), false, MediaLibraryFilter.Star.ALL, STARS_ASC), items));
    }

    @Test public void readsRatingsOnlyInScopeAndFallsBackToRawAfterUnknownJpeg() {
        String date = "20261208T090000";
        CameraMediaEntry jpeg = media(1, "shot.jpg", date, null);
        CameraMediaEntry raw = media(2, "shot.cr3", date, null);
        List<CameraAlbumItem> items = CameraAlbumItem.mergePairs(List.of(jpeg, raw,
                media(3, "old.jpg", "20261207T090000", null), media(4, "clip.mov", date, null)));
        assertTrue(MediaLibraryFilter.DEFAULT.nextRatingBatch(items, 4).isEmpty());
        MediaLibraryFilter filter = new MediaLibraryFilter(PHOTO, Set.of(LocalDate.of(2026, 12, 8)), false, ONE, NEWEST);
        assertEquals(List.of(jpeg), filter.nextRatingBatch(items, 4));
        jpeg.photoRating = PhotoRating.UNKNOWN;
        assertEquals(List.of(raw), filter.nextRatingBatch(items, 4));
        raw.photoRating = 1;
        assertTrue(filter.nextRatingBatch(items, 4).isEmpty());
        assertEquals(List.of("SHOT"), titles(filter, items));
        assertFalse(filter.availableDates(Set.of(LocalDate.of(2026, 12, 7)), false).hasDate());
    }

    private List<String> titles(MediaLibraryFilter filter, List<CameraAlbumItem> items) {
        return filter.apply(items).stream().map(CameraAlbumItem::title).collect(java.util.stream.Collectors.toList());
    }

    @Test public void showsThumbnailRatingImmediatelyAndUsesOriginalWhenAvailable() {
        String date = "20261208T090000";
        CameraMediaEntry jpeg = media(1, "shot.jpg", date, null);
        jpeg.previewRating = 5;
        CameraAlbumItem item = CameraAlbumItem.mergePairs(List.of(jpeg)).get(0);
        MediaLibraryFilter five = new MediaLibraryFilter(PHOTO, Set.of(), false,
                MediaLibraryFilter.Star.FIVE, NEWEST);
        assertEquals(List.of(item), five.apply(List.of(item)));
        // previewRating is definitive; no further original reads are needed.
        assertTrue(five.nextRatingBatch(List.of(item), 4).isEmpty());
        jpeg.photoRating = 0;
        assertEquals(0, item.photoRating());
        assertTrue(five.apply(List.of(item)).isEmpty());
        assertTrue(five.nextRatingBatch(List.of(item), 4).isEmpty());
        jpeg.photoRating = PhotoRating.UNKNOWN;
        assertEquals(5, item.photoRating());
    }
}
