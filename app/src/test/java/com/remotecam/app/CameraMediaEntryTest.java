package com.remotecam.app;

import com.remoteyourcam.usb.ptp.PtpConstants;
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
}
