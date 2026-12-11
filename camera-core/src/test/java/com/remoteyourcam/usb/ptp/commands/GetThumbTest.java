package com.remoteyourcam.usb.ptp.commands;

import com.remoteyourcam.usb.ptp.PtpConstants;
import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.Assert.*;

public class GetThumbTest {
    @Test public void thumbnailCallbackReceivesOnlyTheActualPayloadWithoutThePtpHeader() {
        byte[] jpeg = {(byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xd9};
        new GetThumb(null, 7, (bitmap, metadata) -> assertArrayEquals(jpeg, metadata)).exec(command -> {
            command.receivedRead(packet(PtpConstants.Type.Data, PtpConstants.Operation.GetThumb, jpeg));
            command.receivedRead(packet(PtpConstants.Type.Response, PtpConstants.Response.Ok, new byte[0]));
        });
    }

    @Test public void doesNotPublishThumbnailMetadataOnFailedResponse() {
        new GetThumb(null, 7, (bitmap, metadata) -> {
            assertNull(bitmap);
            assertNull(metadata);
        }).exec(command -> {
            command.receivedRead(packet(PtpConstants.Type.Data, PtpConstants.Operation.GetThumb, new byte[]{1, 2}));
            command.receivedRead(packet(PtpConstants.Type.Response, PtpConstants.Response.GeneralError, new byte[0]));
        });
    }

    private ByteBuffer packet(int type, int code, byte[] payload) {
        int length = 12 + payload.length;
        ByteBuffer packet = ByteBuffer.allocate(length + 16).order(ByteOrder.LITTLE_ENDIAN);
        packet.putInt(length).putShort((short) type).putShort((short) code).putInt(1).put(payload);
        packet.flip();
        return packet;
    }
}
