package com.remoteyourcam.usb.ptp.commands;

import com.remoteyourcam.usb.ptp.PtpConstants;
import org.junit.Test;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.Assert.*;

public class GetObjectPrefixCommandTest {
    @Test public void acceptsOnlyBytesFromTheRequestedPrefix() {
        new GetObjectPrefixCommand(null, 1, 128 * 1024, (prefix, error) -> {
            assertNull(error);
            assertArrayEquals(new byte[]{1, 2, 3}, prefix);
        }).exec(command -> {
            StreamDataCommand data = (StreamDataCommand) command;
            assertEquals(128 * 1024, data.maxPayloadBytes());
            data.beginData(3);
            data.receiveData(new byte[]{9, 1, 2}, 1, 2);
            data.receiveData(new byte[]{3}, 0, 1);
            data.endData();
            response(command, PtpConstants.Response.Ok, 3);
        });
    }

    @Test public void rejectsOversizeTruncatedAndMismatchedData() {
        for (int[] spec : new int[][]{{5, 5, 5}, {4, 3, 4}, {4, 4, 3}}) {
            new GetObjectPrefixCommand(null, 1, 4, (prefix, error) -> {
                assertNull(prefix);
                assertNotNull(error);
            }).exec(command -> {
                StreamDataCommand data = (StreamDataCommand) command;
                data.beginData(spec[0]);
                data.receiveData(new byte[spec[1]], 0, spec[1]);
                data.endData();
                response(command, PtpConstants.Response.Ok, spec[2]);
            });
        }
    }

    @Test public void reportsUnsupportedPartialReadWithoutData() {
        new GetObjectPrefixCommand(null, 1, 16, (prefix, error) -> {
            assertNull(prefix);
            assertNotNull(error);
        }).exec(command -> response(command, PtpConstants.Response.OperationNotSupported, null));
    }

    private void response(Command command, int code, Integer count) {
        int size = count == null ? 12 : 16;
        ByteBuffer packet = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        packet.putInt(size).putShort((short) PtpConstants.Type.Response).putShort((short) code).putInt(1);
        if (count != null) packet.putInt(count);
        packet.flip();
        command.receivedRead(packet);
    }
}
