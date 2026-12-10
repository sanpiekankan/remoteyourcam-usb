package com.remotecam.app;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

final class MediaLibraryStorage {
    private final Map<Integer, String> storages = new LinkedHashMap<>();
    private Integer selectedId;
    private boolean discovered;

    boolean needsInitialDiscovery() { return !discovered; }

    void reset() {
        storages.clear();
        selectedId = null;
        discovered = false;
    }

    Map<Integer, String> available() {
        return Collections.unmodifiableMap(storages);
    }

    Integer selectedId() { return selectedId; }

    boolean update(Map<Integer, String> discovered) {
        this.discovered = true;
        storages.clear();
        storages.putAll(discovered);
        if (selectedId != null && !storages.containsKey(selectedId)) {
            selectedId = null;
            return true;
        }
        return false;
    }

    boolean select(Integer id) {
        if (id != null && !storages.containsKey(id))
            throw new IllegalArgumentException("Unknown camera storage: " + id);
        if (Objects.equals(selectedId, id)) return false;
        selectedId = id;
        return true;
    }

    String label(Integer id) {
        if (id == null) return "全部存储卡";
        String label = storages.get(id);
        return (label == null || label.isEmpty() ? "存储卡" : label) + " · 0x" + Integer.toHexString(id);
    }

    boolean includes(CameraMediaEntry entry) {
        return selectedId == null || selectedId == entry.storageId;
    }

    List<CameraMediaEntry> filter(List<CameraMediaEntry> entries) {
        List<CameraMediaEntry> visible = new ArrayList<>();
        for (CameraMediaEntry entry : entries) if (includes(entry)) visible.add(entry);
        return visible;
    }
}
