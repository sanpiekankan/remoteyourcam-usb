package com.remoteyourcam.usb.ptp.commands;

import com.remoteyourcam.usb.ptp.PtpCamera;
import com.remoteyourcam.usb.ptp.PtpConstants;

import java.io.IOException;
import java.nio.ByteBuffer;

public final class GetObjectPrefixCommand extends Command implements StreamDataCommand {
    @FunctionalInterface
    public interface Listener {
        void onComplete(byte[] prefix, IOException error);
    }

    private final int handle;
    private final long offset;
    private final int limit;
    private final Listener listener;
    private byte[] prefix;
    private int received;
    private boolean started;
    private boolean complete;
    private Long reportedSize;

    public GetObjectPrefixCommand(PtpCamera camera, int handle, int limit, Listener listener) {
        this(camera, handle, 0, limit, listener);
    }

    public GetObjectPrefixCommand(PtpCamera camera, int handle, long offset, int limit, Listener listener) {
        super(camera);
        if (limit <= 0 || limit > 128 * 1024) throw new IllegalArgumentException("Invalid object prefix limit");
        if (offset < 0 || offset > 0xffffffffL || offset + limit > 0x100000000L)
            throw new IllegalArgumentException("Invalid PTP object range");
        this.handle = handle;
        this.offset = offset;
        this.limit = limit;
        this.listener = listener;
    }

    @Override public void exec(PtpCamera.IO io) {
        io.handleCommand(this);
        if (!hasResponseReceived() || getResponseCode() != PtpConstants.Response.Ok) {
            listener.onComplete(null, new IOException("GetPartialObject: 0x" + Integer.toHexString(getResponseCode())));
        } else if (!complete || prefix == null || (reportedSize != null && reportedSize != received)) {
            listener.onComplete(null, new IOException("Invalid GetPartialObject payload"));
        } else {
            listener.onComplete(prefix, null);
        }
    }

    @Override public void encodeCommand(ByteBuffer buffer) {
        encodeCommand(buffer, PtpConstants.Operation.GetPartialObject, handle, (int) offset, limit);
    }

    @Override public long maxPayloadBytes() { return limit; }

    @Override public void beginData(long size) {
        prefix = !started && size > 0 && size <= limit ? new byte[(int) size] : null;
        started = true;
        complete = false;
        received = 0;
    }

    @Override public void receiveData(byte[] data, int offset, int count) {
        if (prefix == null) return;
        if (count > prefix.length - received) {
            prefix = null;
            return;
        }
        System.arraycopy(data, offset, prefix, received, count);
        received += count;
    }

    @Override public void endData() {
        complete = prefix != null && received == prefix.length;
    }

    @Override protected void decodeResponse(ByteBuffer buffer, int length) {
        if (buffer.remaining() >= Integer.BYTES && length >= 16)
            reportedSize = Integer.toUnsignedLong(buffer.getInt());
    }
}
