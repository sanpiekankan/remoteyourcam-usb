package com.remoteyourcam.usb.ptp.commands;

/** A data sink consumed by the USB worker without allocating a complete container. */
public interface StreamDataCommand {
    default long maxPayloadBytes() { return Long.MAX_VALUE; }
    void beginData(long payloadBytes);
    void receiveData(byte[] bytes, int offset, int count);
    void endData();
}
