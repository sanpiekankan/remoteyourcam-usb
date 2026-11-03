package com.remoteyourcam.usb.ptp.commands;

import com.remoteyourcam.usb.ptp.Camera;
import com.remoteyourcam.usb.ptp.PtpConstants;
import com.remoteyourcam.usb.ptp.model.ObjectInfo;
import org.junit.Test;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

public class RetrieveObjectStreamActionTest {
    private ByteBuffer infoPacket(long size) {
        ByteBuffer packet = ByteBuffer.allocate(68).order(ByteOrder.LITTLE_ENDIAN);
        packet.putInt(68).putShort((short) PtpConstants.Type.Data)
                .putShort((short) PtpConstants.Operation.GetObjectInfo).putInt(1);
        packet.putInt(12, 1);
        packet.putShort(16, (short) PtpConstants.ObjectFormat.EosMOV);
        packet.putInt(20, (int) size);
        packet.putShort(24, (short) PtpConstants.ObjectFormat.EXIF_JPEG);
        packet.position(0);
        return packet;
    }

    private void respond(Command command) {
        ByteBuffer packet = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
        packet.putInt(12).putShort((short) PtpConstants.Type.Response)
                .putShort((short) PtpConstants.Response.Ok).putInt(1);
        packet.flip();
        command.receivedRead(packet);
    }

    @Test public void decodesUnsignedVendorFormatAndObjectSize() {
        GetObjectInfoCommand command = new GetObjectInfoCommand(null, 1);
        command.receivedRead(infoPacket(3_221_225_472L));
        ObjectInfo info = command.getObjectInfo();
        assertEquals(PtpConstants.ObjectFormat.EosMOV, info.objectFormat);
        assertEquals(PtpConstants.ObjectFormat.EXIF_JPEG, info.thumbFormat);
        assertEquals(3_221_225_472L, Integer.toUnsignedLong(info.objectCompressedSize));
    }

    @Test public void completesOnceWithExactBytesWithoutClosingCallerStream() {
        AtomicInteger callbacks = new AtomicInteger();
        AtomicInteger closes = new AtomicInteger();
        ByteArrayOutputStream output = new ByteArrayOutputStream() {
            @Override public void close() throws IOException { closes.incrementAndGet(); super.close(); }
        };
        Camera.RetrieveObjectStreamListener listener = (handle, info, count, error) -> {
            callbacks.incrementAndGet();
            assertEquals(1, handle);
            assertEquals(3, count);
            assertNotNull(info);
            assertNull(error);
        };
        RetrieveObjectStreamAction action = new RetrieveObjectStreamAction(null, listener, 1, output, null, () -> false);
        action.exec(command -> {
            if (command instanceof GetObjectInfoCommand) command.receivedRead(infoPacket(3));
            else {
                StreamDataCommand sink = (StreamDataCommand) command;
                sink.beginData(3);
                sink.receiveData(new byte[]{1, 2, 3}, 0, 3);
                sink.endData();
            }
            respond(command);
        });
        assertEquals(1, callbacks.get());
        assertEquals(0, closes.get());
        assertArrayEquals(new byte[]{1, 2, 3}, output.toByteArray());
    }

    @Test public void rejectsUnknownOrOversizedLengthBeforeGetObject() {
        for (long size : new long[]{0xFFFFFFFFL, 0xFFFFFFFFL - 12}) {
            AtomicReference<Exception> error = new AtomicReference<>();
            AtomicInteger commands = new AtomicInteger();
            RetrieveObjectStreamAction action = new RetrieveObjectStreamAction(null,
                    (handle, info, count, failure) -> error.set(failure), 1,
                    new ByteArrayOutputStream(), null, () -> false);
            action.exec(command -> {
                commands.incrementAndGet();
                assertTrue(command instanceof GetObjectInfoCommand);
                command.receivedRead(infoPacket(size));
                respond(command);
            });
            assertEquals(1, commands.get());
            assertNotNull(error.get());
        }
    }

    @Test public void cancellationBeforeStartDoesNotIssueUsbCommand() {
        AtomicInteger callbacks = new AtomicInteger();
        RetrieveObjectStreamAction action = new RetrieveObjectStreamAction(null,
                (handle, info, count, error) -> {
                    callbacks.incrementAndGet();
                    assertNotNull(error);
                }, 1, new ByteArrayOutputStream(), null, () -> true);
        action.exec(command -> fail("Cancelled action must not send a command"));
        assertEquals(1, callbacks.get());
    }
}
