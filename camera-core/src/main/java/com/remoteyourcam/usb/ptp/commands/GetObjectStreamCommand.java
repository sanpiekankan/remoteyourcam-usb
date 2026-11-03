package com.remoteyourcam.usb.ptp.commands;

import com.remoteyourcam.usb.ptp.Camera;
import com.remoteyourcam.usb.ptp.PtpCamera;
import com.remoteyourcam.usb.ptp.PtpConstants;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.function.BooleanSupplier;

/** Keeps draining data after cancellation / sink failure so the PTP session stays aligned. */
public final class GetObjectStreamCommand extends Command implements StreamDataCommand {
    private final int handle;
    private final long expectedBytes;
    private final OutputStream output;
    private final Camera.TransferProgressListener progress;
    private final BooleanSupplier cancelled;
    private long received;
    private long total;
    private boolean dataReceived;
    private Exception error;

    public GetObjectStreamCommand(PtpCamera camera, int handle, long expectedBytes, OutputStream output,
                                  Camera.TransferProgressListener progress, BooleanSupplier cancelled) {
        super(camera);
        this.handle = handle;
        this.expectedBytes = expectedBytes;
        this.output = output;
        this.progress = progress;
        this.cancelled = cancelled;
    }

    @Override public void exec(PtpCamera.IO io) { throw new UnsupportedOperationException(); }
    @Override public void encodeCommand(ByteBuffer b) {
        encodeCommand(b, PtpConstants.Operation.GetObject, handle);
    }

    @Override public void beginData(long payloadBytes) {
        if (dataReceived) error = new IOException("重复的 PTP 数据容器");
        dataReceived = true;
        total = payloadBytes;
        if (expectedBytes != payloadBytes) error = new IOException("文件长度与相机元信息不一致");
    }

    @Override public void receiveData(byte[] bytes, int offset, int count) {
        received += count;
        if (error == null && cancelled.getAsBoolean()) error = new IOException("读取已取消");
        try {
            if (error == null) output.write(bytes, offset, count);
            if (progress != null) progress.onTransferProgress(handle, received, total);
        } catch (Exception e) {
            error = e;
        }
    }

    @Override public void endData() {
        if (received != total) error = new IOException("PTP 文件接收不完整");
    }

    public long getTransferredBytes() { return received; }

    public Exception getError() {
        if (error != null) return error;
        if (cancelled.getAsBoolean()) return new IOException("读取已取消");
        if (!dataReceived || !hasResponseReceived() || getResponseCode() != PtpConstants.Response.Ok)
            return new IOException("相机未返回完整文件，PTP 响应：" + getResponseCode());
        return null;
    }
}
