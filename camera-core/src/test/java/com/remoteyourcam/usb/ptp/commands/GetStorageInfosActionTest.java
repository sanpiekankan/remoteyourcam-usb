package com.remoteyourcam.usb.ptp.commands;

import com.remoteyourcam.usb.ptp.Camera;
import com.remoteyourcam.usb.ptp.PtpConstants;
import org.junit.Test;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public class GetStorageInfosActionTest {
    private static final class Listener implements Camera.StorageInfoListener {
        final List<Integer> ids = new ArrayList<>();
        final List<String> labels = new ArrayList<>();
        final List<String> errors = new ArrayList<>();
        final List<Integer> failedIds = new ArrayList<>();
        int completed;
        @Override public void onStorageFound(int id, String label) { ids.add(id); labels.add(label); }
        @Override public void onAllStoragesFound() { completed++; }
        @Override public void onImageHandlesRetrieved(int[] handles) { }
        @Override public void onStorageError(String error) { errors.add(error); }
        @Override public void onStorageError(int id, String error) { failedIds.add(id); errors.add(error); }
    }

    private ByteBuffer packet(int type, int code) {
        ByteBuffer packet = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN);
        packet.putInt(0).putShort((short) type).putShort((short) code).putInt(1);
        return packet;
    }

    private void deliver(Command command, ByteBuffer packet) {
        packet.putInt(0, packet.position());
        packet.flip();
        command.receivedRead(packet);
    }

    private void respond(Command command, int response) {
        deliver(command, packet(PtpConstants.Type.Response, response));
    }

    private void ids(Command command, int... ids) {
        ByteBuffer packet = packet(PtpConstants.Type.Data, PtpConstants.Operation.GetStorageIDs);
        packet.putInt(ids.length);
        for (int id : ids) packet.putInt(id);
        deliver(command, packet);
    }

    private void string(ByteBuffer packet, String value) {
        packet.put((byte) (value.length() + 1));
        for (char c : value.toCharArray()) packet.putChar(c);
        packet.putChar('\0');
    }

    private void info(Command command, String description, String volume) {
        ByteBuffer packet = packet(PtpConstants.Type.Data, PtpConstants.Operation.GetStorageInfo);
        packet.putShort((short) 4).putShort((short) 2).putShort((short) 0);
        packet.putLong(1000).putLong(500).putInt(10);
        string(packet, description);
        string(packet, volume);
        deliver(command, packet);
    }

    @Test public void discoversBothCardsAndSkipsEmptyPhysicalSlot() {
        Listener listener = new Listener();
        AtomicInteger infoCommands = new AtomicInteger();
        new GetStorageInfosAction(null, listener).exec(command -> {
            if (command instanceof GetStorageIdsCommand) ids(command, 0x10001, 0x20000, 0x30001);
            else {
                int index = infoCommands.getAndIncrement();
                info(command, index == 0 ? "SD" : "CF", "CAMERA");
            }
            respond(command, PtpConstants.Response.Ok);
        });
        assertEquals(List.of(0x10001, 0x30001), listener.ids);
        assertEquals(2, infoCommands.get());
        assertTrue(listener.labels.get(0).contains("SD"));
        assertTrue(listener.labels.get(1).contains("CF"));
        assertTrue(listener.labels.get(0).contains("CAMERA"));
        assertEquals(1, listener.completed);
        assertTrue(listener.errors.isEmpty());
    }

    @Test public void distinguishesNoCardsFromEnumerationFailure() {
        Listener empty = new Listener();
        new GetStorageInfosAction(null, empty).exec(command -> {
            ids(command);
            respond(command, PtpConstants.Response.Ok);
        });
        assertTrue(empty.ids.isEmpty());
        assertTrue(empty.errors.isEmpty());
        assertEquals(1, empty.completed);
        Listener failed = new Listener();
        new GetStorageInfosAction(null, failed).exec(command -> respond(command, PtpConstants.Response.GeneralError));
        assertEquals(1, failed.errors.size());
        assertEquals(1, failed.completed);
    }

    @Test public void reportsUnavailableCardAndContinuesToNextCard() {
        Listener listener = new Listener();
        AtomicInteger infoCommands = new AtomicInteger();
        new GetStorageInfosAction(null, listener).exec(command -> {
            if (command instanceof GetStorageIdsCommand) {
                ids(command, 0x10001, 0x20001);
                respond(command, PtpConstants.Response.Ok);
            } else if (infoCommands.getAndIncrement() == 0) {
                respond(command, PtpConstants.Response.StoreNotAvailable);
            } else {
                info(command, "CF", "CAMERA");
                respond(command, PtpConstants.Response.Ok);
            }
        });
        assertEquals(List.of(0x20001), listener.ids);
        assertEquals(List.of(0x10001), listener.failedIds);
        assertEquals(1, listener.errors.size());
        assertEquals(1, listener.completed);
    }

    @Test public void reportsHandleReadFailure() {
        Listener listener = new Listener();
        new GetObjectHandlesCommand(null, listener, 0x10001)
                .exec(command -> respond(command, PtpConstants.Response.GeneralError));
        assertEquals(1, listener.errors.size());
    }
}
