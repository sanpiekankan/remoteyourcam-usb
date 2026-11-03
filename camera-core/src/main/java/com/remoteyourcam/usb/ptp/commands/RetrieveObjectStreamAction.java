package com.remoteyourcam.usb.ptp.commands;

import com.remoteyourcam.usb.ptp.Camera;
import com.remoteyourcam.usb.ptp.PtpAction;
import com.remoteyourcam.usb.ptp.PtpCamera;
import com.remoteyourcam.usb.ptp.PtpConstants;
import com.remoteyourcam.usb.ptp.model.ObjectInfo;

import java.io.IOException;
import java.io.OutputStream;
import java.util.function.BooleanSupplier;

public final class RetrieveObjectStreamAction implements PtpAction {
    private final PtpCamera camera;
    private final Camera.RetrieveObjectStreamListener listener;
    private final int handle;
    private final OutputStream output;
    private final Camera.TransferProgressListener progress;
    private final BooleanSupplier cancelled;

    public RetrieveObjectStreamAction(PtpCamera camera, Camera.RetrieveObjectStreamListener listener,
                                      int handle, OutputStream output,
                                      Camera.TransferProgressListener progress, BooleanSupplier cancelled) {
        this.camera = camera;
        this.listener = listener;
        this.handle = handle;
        this.output = output;
        this.progress = progress;
        this.cancelled = cancelled;
    }

    @Override public void exec(PtpCamera.IO io) {
        ObjectInfo info = null;
        long bytes = 0;
        Exception error = null;
        try {
            if (cancelled.getAsBoolean()) throw new IOException("读取已取消");
            GetObjectInfoCommand getInfo = new GetObjectInfoCommand(camera, handle);
            io.handleCommand(getInfo);
            info = getInfo.getObjectInfo();
            if (getInfo.getResponseCode() != PtpConstants.Response.Ok || info == null)
                throw new IOException("无法读取媒体信息");
            long size = Integer.toUnsignedLong(info.objectCompressedSize);
            if (size >= 0xFFFFFFFFL - 12L)
                throw new IOException("文件超出标准 PTP GetObject 长度范围");
            GetObjectStreamCommand command = new GetObjectStreamCommand(camera, handle, size,
                    output, progress, cancelled);
            io.handleCommand(command);
            bytes = command.getTransferredBytes();
            error = command.getError();
            if (error == null) output.flush();
        } catch (Exception e) {
            error = e;
        } finally {
            listener.onObjectStreamRetrieved(handle, info, bytes, error);
        }
    }

    @Override public void reset() { }
}
