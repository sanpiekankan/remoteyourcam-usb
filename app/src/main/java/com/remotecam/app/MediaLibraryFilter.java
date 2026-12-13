package com.remotecam.app;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

record MediaLibraryFilter(Type type, Set<LocalDate> days, boolean unknownDay, Star stars, Sort sort) {
    static final MediaLibraryFilter DEFAULT = new MediaLibraryFilter(Type.ALL, Set.of(), false, Star.ALL, Sort.NEWEST);
    enum Type { ALL, PHOTO, VIDEO }
    enum Sort { NEWEST, OLDEST, STARS_DESC, STARS_ASC }
    enum Star {
        ALL(null), FIVE(5), FOUR(4), THREE(3), TWO(2), ONE(1), UNRATED(0),
        REJECTED(PhotoRating.REJECTED), UNKNOWN(PhotoRating.UNKNOWN);
        final Integer rating;
        Star(Integer rating) { this.rating = rating; }
    }

    MediaLibraryFilter {
        days = java.util.Collections.unmodifiableSet(new HashSet<>(days));
    }

    boolean hasDate() { return !days.isEmpty() || unknownDay; }

    boolean usesRating() { return (stars != Star.ALL || sort == Sort.STARS_ASC || sort == Sort.STARS_DESC)
            && type != Type.VIDEO; }

    int conditions() {
        return (type == Type.ALL ? 0 : 1) + (hasDate() ? 1 : 0)
                + (stars == Star.ALL ? 0 : 1) + (sort == Sort.NEWEST ? 0 : 1);
    }

    MediaLibraryFilter availableDates(Set<LocalDate> available, boolean hasUnknown) {
        Set<LocalDate> matching = new HashSet<>(days);
        matching.retainAll(available);
        return new MediaLibraryFilter(type, matching, unknownDay && hasUnknown, stars, sort);
    }

    private boolean matchesTypeAndDate(CameraAlbumItem item) {
        boolean video = item.isVideo();
        return (type == Type.ALL || (type == Type.VIDEO) == video)
                && (!hasDate() || (item.day == null ? unknownDay : days.contains(item.day)));
    }

    List<CameraAlbumItem> apply(List<CameraAlbumItem> items) {
        List<CameraAlbumItem> result = new ArrayList<>();
        IdentityHashMap<CameraAlbumItem, Integer> ratings = new IdentityHashMap<>();
        boolean sortByStars = sort == Sort.STARS_ASC || sort == Sort.STARS_DESC;
        for (CameraAlbumItem item : items) {
            if (!matchesTypeAndDate(item)) continue;
            int rating = sortByStars || stars != Star.ALL ? item.photoRating() : PhotoRating.UNKNOWN;
            if (stars != Star.ALL && (item.isVideo() || rating != stars.rating)) continue;
            result.add(item);
            if (sortByStars && rating != PhotoRating.UNKNOWN) ratings.put(item, rating);
        }
        Comparator<LocalDateTime> timeOrder = sort == Sort.OLDEST ? Comparator.naturalOrder() : Comparator.reverseOrder();
        Comparator<CameraAlbumItem> byTime = Comparator.comparing(item -> item.shotTime, Comparator.nullsLast(timeOrder));
        if (sortByStars) {
            Comparator<Integer> order = sort == Sort.STARS_ASC ? Comparator.naturalOrder() : Comparator.reverseOrder();
            byTime = Comparator.comparing((CameraAlbumItem item) -> ratings.get(item),
                    Comparator.nullsLast(order)).thenComparing(byTime);
        }
        result.sort(byTime.thenComparing(item -> item.id));
        return result;
    }

    List<CameraMediaEntry> nextRatingBatch(List<CameraAlbumItem> items, int limit) {
        List<CameraMediaEntry> batch = new ArrayList<>();
        if (!usesRating()) return batch;
        for (CameraAlbumItem item : items) {
            if (item.isVideo() || !matchesTypeAndDate(item)) continue;
            // When the group already has a definitive rating (from thumbnail or a previous
            // sibling read) there is no need to request the original data again.
            int known = item.photoRating();
            if (known != PhotoRating.UNKNOWN) continue;
            for (CameraMediaEntry asset : item.assets) {
                if (asset.needsOriginalRating()) {
                    batch.add(asset);
                    break;
                }
                if (asset.displayedRating() != PhotoRating.UNKNOWN) break;
            }
            if (batch.size() == limit) break;
        }
        return batch;
    }
}
