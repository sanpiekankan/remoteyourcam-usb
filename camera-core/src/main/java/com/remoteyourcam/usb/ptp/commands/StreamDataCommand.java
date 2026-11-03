package com.remoteyourcam.usb.ptp.commands;

/** A data sink consumed by the USB worker without allocating a complete container. */
public interface StreamDataCommand {
    void beginData(long payloadBytes);
    void receiveData(byte[] bytes, int offset, int count);
    void endData();
}
