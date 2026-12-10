/**
 * Copyright 2013 Nils Assbeck, Guersel Ayaz and Michael Zoech
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.remoteyourcam.usb.ptp.commands;

import com.remoteyourcam.usb.ptp.Camera;
import com.remoteyourcam.usb.ptp.Camera.StorageInfoListener;
import com.remoteyourcam.usb.ptp.PtpAction;
import com.remoteyourcam.usb.ptp.PtpCamera;
import com.remoteyourcam.usb.ptp.PtpCamera.IO;
import com.remoteyourcam.usb.ptp.PtpConstants.Response;

public class GetStorageInfosAction implements PtpAction {

    private final PtpCamera camera;
    private final StorageInfoListener listener;

    public GetStorageInfosAction(PtpCamera camera, Camera.StorageInfoListener listener) {
        this.camera = camera;
        this.listener = listener;
    }

    @Override
    public void exec(IO io) {
        GetStorageIdsCommand getStorageIds = new GetStorageIdsCommand(camera);
        io.handleCommand(getStorageIds);

        if (getStorageIds.getResponseCode() != Response.Ok) {
            listener.onStorageError("GetStorageIDs failed: 0x" + Integer.toHexString(getStorageIds.getResponseCode()));
            listener.onAllStoragesFound();
            return;
        }

        int ids[] = getStorageIds.getStorageIds();
        for (int i = 0; i < ids.length; ++i) {
            int storageId = ids[i];
            // A zero logical-storage number denotes an empty slot, not a readable card.
            if ((storageId & 0xffff) == 0) continue;
            GetStorageInfoCommand c = new GetStorageInfoCommand(camera, storageId);
            io.handleCommand(c);

            if (c.getResponseCode() != Response.Ok) {
                listener.onStorageError(storageId, "GetStorageInfo 0x" + Integer.toHexString(storageId)
                        + " failed: 0x" + Integer.toHexString(c.getResponseCode()));
                continue;
            }

            String description = c.getStorageInfo().storageDescription;
            String volume = c.getStorageInfo().volumeLabel;
            String label = description == null ? "" : description;
            if (volume != null && !volume.isEmpty() && !volume.equals(label))
                label = label.isEmpty() ? volume : label + " · " + volume;
            if (label.isEmpty()) label = "Storage " + (i + 1);
            listener.onStorageFound(storageId, label);
        }

        listener.onAllStoragesFound();
    }

    @Override
    public void reset() {
    }
}
