package com.remoteyourcam.usb.ptp.commands;

import com.remoteyourcam.usb.ptp.PtpConstants;
import org.junit.Test;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.Assert.*;

public class GetObjectStreamCommandTest {
    private void respond(GetObjectStreamCommand command, int response) {
        ByteBuffer packet = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
        packet.putInt(12).putShort((short) PtpConstants.Type.Response).putShort((short) response).putInt(1);
        packet.flip();
        command.receivedRead(packet);
    }

    @Test public void writesExactPayloadAndRequiresSuccessfulResponse() {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        AtomicLong progress = new AtomicLong();
        GetObjectStreamCommand command = new GetObjectStreamCommand(null, 1, 4, output,
                (handle, bytes, total) -> progress.set(bytes), () -> false);
        command.beginData(4);
        command.receiveData(new byte[]{9, 1, 2, 3, 4, 9}, 1, 4);
        command.endData();
        assertNotNull(command.getError());
        respond(command, PtpConstants.Response.Ok);
        assertNull(command.getError());
        assertArrayEquals(new byte[]{1, 2, 3, 4}, output.toByteArray());
        assertEquals(4, progress.get());
    }

    @Test public void cancellationStopsWritingButKeepsDrainProgress() {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        AtomicBoolean cancel = new AtomicBoolean();
        AtomicLong progress = new AtomicLong();
        GetObjectStreamCommand command = new GetObjectStreamCommand(null, 1, 4, output,
                (handle, bytes, total) -> progress.set(bytes), cancel::get);
        command.beginData(4);
        command.receiveData(new byte[]{1, 2}, 0, 2);
        cancel.set(true);
        command.receiveData(new byte[]{3, 4}, 0, 2);
        command.endData();
        respond(command, PtpConstants.Response.Ok);
        assertNotNull(command.getError());
        assertArrayEquals(new byte[]{1, 2}, output.toByteArray());
        assertEquals(4, command.getTransferredBytes());
        assertEquals(4, progress.get());
    }

    @Test public void outputFailureIsReportedAfterDrainWithoutMoreWrites() {
        AtomicLong writes = new AtomicLong();
        AtomicLong progress = new AtomicLong();
        OutputStream failing = new OutputStream() {
            @Override public void write(int value) throws IOException {
                writes.incrementAndGet();
                throw new IOException("Disk full");
            }
        };
        GetObjectStreamCommand command = new GetObjectStreamCommand(null, 1, 4, failing,
                (handle, bytes, total) -> progress.set(bytes), () -> false);
        command.beginData(4);
        command.receiveData(new byte[]{1, 2}, 0, 2);
        command.receiveData(new byte[]{3, 4}, 0, 2);
        command.endData();
        respond(command, PtpConstants.Response.Ok);
        assertEquals("Disk full", command.getError().getMessage());
        assertEquals(1, writes.get());
        assertEquals(4, progress.get());
    }

    @Test public void detectsMismatchTruncationDuplicateAndErrorResponse() {
        GetObjectStreamCommand mismatch = new GetObjectStreamCommand(null, 1, 5,
                new ByteArrayOutputStream(), null, () -> false);
        mismatch.beginData(4);
        mismatch.receiveData(new byte[4], 0, 4);
        mismatch.endData();
        respond(mismatch, PtpConstants.Response.Ok);
        assertNotNull(mismatch.getError());

        GetObjectStreamCommand truncated = new GetObjectStreamCommand(null, 1, 5,
                new ByteArrayOutputStream(), null, () -> false);
        truncated.beginData(5);
        truncated.receiveData(new byte[4], 0, 4);
        truncated.endData();
        respond(truncated, PtpConstants.Response.Ok);
        assertNotNull(truncated.getError());

        GetObjectStreamCommand duplicate = new GetObjectStreamCommand(null, 1, 4,
                new ByteArrayOutputStream(), null, () -> false);
        duplicate.beginData(4);
        duplicate.beginData(4);
        assertNotNull(duplicate.getError());

        GetObjectStreamCommand rejected = new GetObjectStreamCommand(null, 1, 0,
                new ByteArrayOutputStream(), null, () -> false);
        respond(rejected, PtpConstants.Response.GeneralError);
        assertNotNull(rejected.getError());
    }

    @Test public void streamsThreeGigabytesWithOneSmallBuffer() {
        AtomicLong written = new AtomicLong();
        OutputStream counter = new OutputStream() {
            @Override public void write(int value) { written.incrementAndGet(); }
            @Override public void write(byte[] data, int offset, int count) { written.addAndGet(count); }
        };
        long size = 3L * 1024 * 1024 * 1024;
        GetObjectStreamCommand command = new GetObjectStreamCommand(null, 1, size, counter, null, () -> false);
        command.beginData(size);
        byte[] buffer = new byte[64 * 1024];
        for (long offset = 0; offset < size; offset += buffer.length) command.receiveData(buffer, 0, buffer.length);
        command.endData();
        respond(command, PtpConstants.Response.Ok);
        assertNull(command.getError());
        assertEquals(size, written.get());
        assertEquals(size, command.getTransferredBytes());
    }
}
